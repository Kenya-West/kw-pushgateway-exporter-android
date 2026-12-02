# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Project purpose

Native Android app that acts as a Prometheus **Pushgateway** exporter for device/OS telemetry. It does **not** expose an HTTP `/metrics` endpoint. Instead, it periodically collects device state via public Android APIs and **pushes** Prometheus text-format metrics to a user-configured Pushgateway URL. Prometheus then scrapes the Pushgateway (designed for `honor_labels: true`).

The canonical specification for scope, metric families, and privacy rules lives in [INITIAL_PROMPT.md](INITIAL_PROMPT.md) — treat it as authoritative when the spec and code diverge.

## Build & run

Single-module Gradle project (`:app`). Built with AGP 8.5.2 / Kotlin 2.0.21 / JVM target 17 / Compose BOM 2024.09.03.

Note: the Gradle wrapper JAR and `gradlew` scripts are **not committed** (only `gradle/wrapper/gradle-wrapper.properties` exists). Use a system Gradle or regenerate the wrapper with `gradle wrapper` before first build.

```powershell
# Windows / pwsh — assume Gradle on PATH or a regenerated wrapper
gradle :app:assembleDebug        # debug APK at app/build/outputs/apk/debug/
gradle :app:assembleRelease      # release (minified via proguard-rules.pro)
gradle :app:installDebug         # install on connected device/emulator
gradle :app:lint                 # Android Lint
gradle :app:compileDebugKotlin   # quickest type-check loop
```

`app/src/test/` exists and holds JVM unit tests for the `reliability/` package (OEM detection, battery-optimization classification, checklist status, settings-navigator fallback data). `app/src/androidTest/` does not exist yet. The collectors, serializer, and URL builder remain designed to be independently unit-testable but don't have tests yet — adding them is in-scope if requested. Run the existing suite with `gradle :app:testDebugUnitTest`.

Min/target/compile SDK: **21 / 34 / 34**. The API 21 floor is a hard contract — see the "API 21 contract" section below.

## Architecture

The app is a pipeline: **Collectors → Serializer → Transport**, driven by either the **Scheduler** (periodic, background), the **foreground reliability service**, or the **UI** (manual push / dry run / preview). All three execution paths share [push/PushRunner.kt](app/src/main/java/com/kenyawest/pushgatewayexporter/push/PushRunner.kt) so operational metrics, counters, heartbeat updates and stale-group cleanup behave identically. State is persisted in SharedPreferences.

```
┌──────────────┐    ┌──────────────────┐    ┌───────────────────┐    ┌───────────────────┐
│  Collectors  │───▶│ CollectorRegistry│───▶│ PrometheusSerializer├──▶│ PushgatewayClient │
│  (13 impls)  │    │ (per-collector   │    │ (text format, LF,  │    │ (OkHttp, PUT/POST/│
│              │    │  try/catch)      │    │  sorted, escaped) │    │  DELETE, retries) │
└──────────────┘    └──────────────────┘    └───────────────────┘    └───────────────────┘
        ▲                     ▲                                                 │
        │                     │                                                 ▼
        │             ┌───────┴────────┐                                 ┌──────────────┐
        │             │ MetricsJobSvc  │◀────────── JobScheduler ────────│ Pushgateway  │
        │             │ (bg thread)    │                                 └──────────────┘
        │             └────────────────┘
        │                     ▲
        │                     │
┌───────┴────────┐    ┌───────┴────────┐    ┌──────────────────┐
│ AppConfig      │◀───│SchedulerManager│    │ BootReceiver     │
│ ConfigRepo     │    │ (JOB_ID=1001)  │    │ (re-schedule)    │
│ InstanceIdent. │    └────────────────┘    └──────────────────┘
└────────────────┘
```

A second, independent subsystem — `reliability/` — sits beside this pipeline to
keep the JobScheduler path actually running across Doze and OEM background
restrictions (foreground-service fallback, OEM-specific settings deep links,
boot recovery, a self-test runner). It's documented separately in
[docs/RELIABILITY.md](docs/RELIABILITY.md); treat that file as authoritative
for anything under `reliability/`.

**Component map** — all under `com.kenyawest.pushgatewayexporter`:

- `PushgatewayExporterApp` — `Application` subclass; lazily constructs and exposes `configRepository`, `schedulerManager`, `reliabilityManager` (+ its `reliabilityLog`/`reliabilityPreferences`/`foregroundServiceController` delegates), `bootRecoveryCoordinator`, `reliabilityTestRunner` and `pushRunner` as singletons; reconciles job scheduling on process start (only auto-restoring a non-persisted job when the user opens the app, so `persistAcrossReboot` stays meaningful) and restarts the foreground service if it was previously enabled. `MainActivity` re-applies scheduling on every user-initiated open.
- [model/](app/src/main/java/com/kenyawest/pushgatewayexporter/model/) — `MetricFamily`, `MetricSample`, `MetricType`, `PushResult`. `MetricFamily` enforces that all samples share the family name prefix.
- [collector/](app/src/main/java/com/kenyawest/pushgatewayexporter/collector/) — `Collector` interface + 13 implementations + `CollectorRegistry`. Each collector is independently enabled by an `AppConfig.enableXxx` flag; a failure in one is caught by the registry and does not block the others.
- [serializer/PrometheusSerializer.kt](app/src/main/java/com/kenyawest/pushgatewayexporter/serializer/PrometheusSerializer.kt) — stateless `object`; sorts families by name for reproducibility, uses LF line endings, escapes HELP and label values, integer-collapses whole-number doubles. Also owns `urlEncodeLabelValue` (shared with the transport).
- [transport/PushgatewayClient.kt](app/src/main/java/com/kenyawest/pushgatewayexporter/transport/PushgatewayClient.kt) — OkHttp 4 client. Builds the grouping-key path `/metrics/job/<job>/<instance_label>/<instance_id>{/<k>/<v>}` (`instance_label` defaults to `app_instance`, see invariant 6). Defaults to **PUT** (full-group replace); POST and DELETE supported. Manual exponential backoff retry for transient failures only (408/425/429/5xx/IO), with a total-wait budget so a retry chain cannot exceed the job's execution window; it disables OkHttp's built-in retry. Optional insecure-TLS mode for testing. Basic auth + custom headers (also sent on DELETE).
- [push/PushRunner.kt](app/src/main/java/com/kenyawest/pushgatewayexporter/push/PushRunner.kt) — the single collect→serialize→push→persist pipeline used by `MetricsJobService`, `ExporterForegroundService` and the manual "Push now" action. Never throws; unexpected failures are persisted as failed `PushResult`s, and stale-group deletion only happens after a successful push.
- [tls/TlsErrorHelper.kt](app/src/main/java/com/kenyawest/pushgatewayexporter/tls/TlsErrorHelper.kt) — detects the specific "missing trust anchor" TLS failure that affects devices below API 25 (their system store predates ISRG Root X1 / Let's Encrypt's root) and can fetch + verify that root cert by SHA-256 fingerprint so the user can install it via `KeyChain.createInstallIntent()`. Narrowly scoped to that one failure mode, not general TLS diagnostics.
- [scheduler/](app/src/main/java/com/kenyawest/pushgatewayexporter/scheduler/) — `MetricsJobService` (`JobService`, runs work on a raw `Thread`, uses a `@Volatile` flag to prevent overlap and always clears it plus calls `jobFinished` in `finally`), `SchedulerManager` (wraps `JobScheduler`, job id `1001`; clamps intervals via `PushIntervalPolicy` and is idempotent so re-applying an unchanged config does not restart the period timer), `BootReceiver` (reschedules on `BOOT_COMPLETED` when `persistAcrossReboot` is on and on `MY_PACKAGE_REPLACED`; also triggers `BootRecoveryCoordinator`).
- [reliability/](app/src/main/java/com/kenyawest/pushgatewayexporter/reliability/) — background-execution reliability subsystem (foreground service, OEM battery-optimization routing, boot recovery, self-test runner, diagnostics report). See [docs/RELIABILITY.md](docs/RELIABILITY.md).
- [config/](app/src/main/java/com/kenyawest/pushgatewayexporter/config/) — `AppConfig` (immutable data class, single source of truth for all user settings, including the grouping-key identity: `instanceLabel` the key name, `instanceId` the value), `PushIntervalPolicy` (pure-Kotlin clamp: API 24+ requires ≥15-minute periodic intervals; every reader/writer of the interval goes through it), and `ConfigRepository` (SharedPreferences-backed; also stores last-push result, running counters, and endpoint profiles). `ConfigRepository` lazily generates and persists a random UUID for `instanceId` on first read if none is set yet, but the value is fully user-editable afterwards from the Config screen; `saveConfig` detects when `instanceId` changes and stashes the prior value so the job can `DELETE` the stale Pushgateway group on the next **successful** push (then clears it). `EndpointProfile` + `EndpointsJson` implement multi-endpoint support: several named Pushgateway targets can be saved, exported/imported as JSON, and one is marked active — activating a profile mirrors its connection fields into the flat `AppConfig` prefs that the push pipeline actually reads.
- [ui/](app/src/main/java/com/kenyawest/pushgatewayexporter/ui/) — Jetpack Compose. `AppNavigation` has 9 routes: `main`, `config`, `endpoints` (manage multi-endpoint profiles), `preview`, `catalog` (metric catalog, mirrored statically in [docs/METRICS.md](docs/METRICS.md)), `samples` (sample payload/request/Prometheus config reference), `reliability`, `reliability_test`, `diagnostics`. `MainViewModel` mirrors `ConfigRepository` state as `MainUiState` and triggers manual pushes; `ReliabilityViewModel` backs the three reliability screens.

### Key architectural invariants

1. **Collectors never throw.** The `Collector.collect()` contract is to return `emptyList()` on any failure. `CollectorRegistry.collectAll()` additionally wraps each call in try/catch as a backstop and returns `(families, errors)`. Partial exports are expected and correct.

2. **Prefer sentinel omission over fake values.** When an Android API returns unsupported/sentinel data (e.g. `BatteryManager` properties on a device that doesn't implement them), omit the metric rather than pushing a misleading `0`.

3. **Serialization must be deterministic.** `PrometheusSerializer.serialize` sorts families by name and preserves declaration order within a family. Do not introduce nondeterminism (e.g. iterating a `HashMap` of samples) without fixing the ordering downstream.

4. **PUT is the default push method** — it fully replaces the grouping key's metric set each cycle, which is what Pushgateway retention behavior requires for a "fresh snapshot" exporter. Only use POST if partial replacement is explicitly desired.

5. **Stale-group lifecycle is mandatory.** Pushgateway retains groups forever until deleted. `ConfigRepository.saveConfig` saves the previous `instanceId` whenever it changes so `PushRunner` can issue a `DELETE` after the next successful push (and clear the stored id once it succeeds or returns 404). Preserve this when editing either component.

6. **Grouping key = `job` + `app_instance=<instance_id>` (+ optional extras).** The first label must be `job`. `app_instance` is `AppConfig.instanceLabel`'s default (the label *key* name) — it's user-configurable (Config screen), but the default must keep matching this doc, the in-app Samples screen, and [docs/GRAFANA.md](docs/GRAFANA.md), since that's the label every dashboard/alert example filters and groups devices by. If you ever change the default, update all three. The label *value* is `AppConfig.instanceId` — defaults to a random UUID generated on first read, but is a plain user-editable string (Config screen), so users can set something human-readable (e.g. `kitchen-tablet`) to make devices distinguishable in dashboards without any special Grafana-side mapping. Never add unbounded-cardinality labels (IPs, timestamps, SSIDs) to the grouping key — put them in the body or gate them behind privacy toggles.

7. **No timestamps in samples.** Pushgateway injects `push_time_seconds` itself; scrape time is the source of truth.

## API 21 contract (hard constraint)

Core functionality must work on **Android 5.0 Lollipop / API level 21** using **public, non-privileged, non-hidden** APIs. Before using any API in the core path, verify its availability at API 21. Specifically:

- Scheduling is **`JobScheduler`**, not WorkManager, not AlarmManager-as-primary. Boot persistence via `setPersisted(true)` + `BootReceiver`.
- Use `Build.SUPPORTED_ABIS`, not the deprecated `Build.CPU_ABI`.
- Do not assume every `BatteryManager.BATTERY_PROPERTY_*` is implemented; several were added later or are OEM-optional.
- Telephony / Wi-Fi / sensor APIs must degrade gracefully when the feature or permission is absent.

Newer APIs may be used only via properly guarded `Build.VERSION.SDK_INT` checks **and** must not be on the critical path.

## Privacy & permissions

Manifest permissions ([AndroidManifest.xml](app/src/main/AndroidManifest.xml)): `INTERNET`, `ACCESS_NETWORK_STATE`, `ACCESS_WIFI_STATE`, `RECEIVE_BOOT_COMPLETED`. `READ_PHONE_STATE` is intentionally commented out — telephony collectors must degrade when it's absent.

The `reliability/` subsystem's optional foreground-service mode additionally needs `FOREGROUND_SERVICE` (+ `FOREGROUND_SERVICE_DATA_SYNC` on API 34+, matching the service's `dataSync` type) and, on API 33+, `POST_NOTIFICATIONS` for the persistent status notification. These are unrelated to metric collection — see [docs/RELIABILITY.md](docs/RELIABILITY.md).

Privacy-sensitive labels (SSID, BSSID, IP addresses, DNS servers, operator numeric codes) are gated on explicit opt-in flags (`AppConfig.enableSensitiveWifiLabels`, `enableSensitiveNetworkLabels`) and default to **off**. Never add a new sensitive label without a corresponding toggle.

Identity must never be *auto-derived* from IMEI, IMSI, subscriber ID, or hardware serial — `ConfigRepository`'s default `instanceId` is a randomly generated UUID. It is a free-text `AppConfig` field the user can overwrite from the Config screen (e.g. with a device nickname); whatever privacy trade-off that implies is the user's own choice, not something the app should second-guess.

`android:usesCleartextTraffic="true"` is set because users may run a Pushgateway on a LAN-only HTTP endpoint. HTTPS with real certificate validation is the default; `insecureTls` is an explicit opt-in for test environments only.

## Adding a new collector

1. Implement `Collector` under `collector/`. The `collect()` method must not throw.
2. Add an `enableXxx: Boolean = true` field to [AppConfig](app/src/main/java/com/kenyawest/pushgatewayexporter/config/AppConfig.kt), a `KEY_ENABLE_XXX` constant and its read/write pair in [ConfigRepository](app/src/main/java/com/kenyawest/pushgatewayexporter/config/ConfigRepository.kt).
3. Register the `(config.enableXxx to YourCollector(...))` pair in [CollectorRegistry.buildCollectors](app/src/main/java/com/kenyawest/pushgatewayexporter/collector/CollectorRegistry.kt).
4. If the collector needs a new permission, justify it in the manifest comment block.
5. If the UI exposes the toggle, wire it in `ConfigScreen` and `ConfigViewModel`.
6. Add the new metric(s) to both `catalogSections` in [MetricCatalogScreen.kt](app/src/main/java/com/kenyawest/pushgatewayexporter/ui/screens/MetricCatalogScreen.kt) (in-app) and [docs/METRICS.md](docs/METRICS.md) (static mirror for readers who aren't running the app, including AI agents working on this repo). The two must stay in sync.

Metric names must follow Prometheus conventions: `_bytes`, `_seconds`, `_celsius`, `_volts`/`_millivolts`, `_amperes`/`_microamperes` base units; counters monotonic; gauges free to move; `_info` metrics carry stable labels with value `1`.

## Further documentation

- [docs/METRICS.md](docs/METRICS.md) — full metric catalog (name/type/labels/description), mirrors the in-app Catalog screen.
- [docs/GRAFANA.md](docs/GRAFANA.md) — how to import [grafana/android-exporter-dashboard.json](grafana/android-exporter-dashboard.json), and why per-device panels must key off `app_instance` rather than Prometheus's own `instance` label.
- [docs/RELIABILITY.md](docs/RELIABILITY.md) — the `reliability/` background-execution subsystem: why it exists, what's verifiable vs. best-effort per OEM, and how to add new OEM routes.
