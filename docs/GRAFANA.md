# Grafana dashboard

[`grafana/android-exporter-dashboard.json`](../grafana/android-exporter-dashboard.json)
is a ready-to-import fleet dashboard for this exporter. It shows one row per
device wherever a metric is device-scoped, so it works the same whether one
phone or a hundred are pushing through the same Pushgateway.

## Why per-device rows "just work" here

Every push from the app is scoped by a Pushgateway **grouping key**:
`job=<job_name>` + `app_instance=<instance_id>` (see
[CLAUDE.md](../CLAUDE.md), invariant 6). Pushgateway stamps those two labels
onto *every* metric in the group. When Prometheus scrapes the Pushgateway with
`honor_labels: true`, it keeps those pushed labels instead of overwriting them
— so `app_instance` ends up as a normal Prometheus label on every series, and
it is unique per installed device.

**Do not use Prometheus's built-in `instance` label to distinguish devices.**
That label is set by the scrape target — i.e. it's always the Pushgateway's
own `host:port` — and will be identical for every device. `app_instance` is
the label that actually varies per device; every panel in this dashboard
filters/groups/legends on it (and `job`, for setups that use several job
names to separate device fleets).

The label *key* name (`app_instance`) is a **fresh-install default**, not
hardcoded — it's the `instanceLabel` field in the in-app Configuration
screen. If you change it there, update the dashboard's queries (or the
`app_instance` template variable name) to match. The label *value* (the
UUID/string that appears in the dropdown for each device) is the separate
`instanceId` field right below it — see the Importing section below for why
you'd want to customize that one instead.

## Required Prometheus scrape config

```yaml
scrape_configs:
  - job_name: 'pushgateway'
    honor_labels: true          # required — see explanation above
    scrape_interval: 30s
    static_configs:
      - targets: ['pushgateway.example.com:9091']
```

The same stanza is shown in the app's Samples & Reference screen
(`ui/screens/SamplesScreen.kt`).

## Importing the dashboard

1. Grafana → Dashboards → New → Import.
2. Upload `grafana/android-exporter-dashboard.json` or paste its contents.
3. Pick your Prometheus datasource when prompted (the `datasource` template
   variable).
4. Use the `Job` and `Device (app_instance)` dropdowns at the top to scope
   the dashboard to one job, one device, or the whole fleet (both default to
   "All"). By default `app_instance` is a random UUID per install, which
   makes for an unreadable dropdown — open the app's Config screen →
   Identity → **Instance ID** and set it to something recognizable (e.g.
   `kitchen-tablet`) per device. That value becomes the literal
   `app_instance` label, so the dropdown is readable with no dashboard-side
   mapping required.

## What's in it

- **Fleet Overview** — device count, push success ratio, devices silent for
  more than 30 minutes, and a device inventory table built from
  `android_device_info` (manufacturer/model/Android version per
  `app_instance`).
- **Battery** — level % and temperature over time, per device.
- **Memory & Storage** — RAM available vs. total, internal storage
  available/total ratio.
- **Network** — RX/TX rate (derivative of the `TrafficStats` counters),
  Wi-Fi RSSI and link speed.
- **Exporter Health** — collect/push duration, payload size, and
  collector-error count, useful for spotting a device whose exports are
  degrading (e.g. one collector consistently failing).

Metric names, types, and labels referenced by the dashboard are documented in
full in [docs/METRICS.md](METRICS.md).
