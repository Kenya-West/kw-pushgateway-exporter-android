# Metric catalog

This is a static mirror of the catalog maintained in-app at
`ui/screens/MetricCatalogScreen.kt` (Catalog screen, reachable from the main
navigation). Keep the two in sync when adding or changing a collector — see
"Adding a new collector" in [CLAUDE.md](../CLAUDE.md).

Every metric listed below, when pushed, additionally carries the Pushgateway
grouping-key labels `job` and `app_instance` (a per-device instance ID —
defaults to a random UUID, user-editable in the Config screen) once scraped
by Prometheus with `honor_labels: true` — those two aren't listed per-metric
below since they apply uniformly. See [GRAFANA.md](GRAFANA.md) for how that
works and why `app_instance` (not Prometheus's own `instance` label) is the
one to filter/group on per device.

Collectors are independently toggleable (`AppConfig.enableXxx`) and never
throw — a failing collector is simply omitted from that push cycle.

## 1. Exporter self-metrics (`ExporterSelfCollector`, `MetricsJobService`)

| Metric | Type | Labels | Description |
|---|---|---|---|
| `android_exporter_info` | gauge | version_name, version_code, package_name, sdk_int, target_sdk, build_type | Exporter app metadata |
| `android_exporter_first_install_time_seconds` | gauge | — | First install time as unix timestamp |
| `android_exporter_last_update_time_seconds` | gauge | — | Last update time as unix timestamp |
| `android_exporter_last_collect_success_unixtime` | gauge | — | Timestamp of last successful collection |
| `android_exporter_last_push_success_unixtime` | gauge | — | Timestamp of last successful push |
| `android_exporter_last_push_failure_unixtime` | gauge | — | Timestamp of last failed push |
| `android_exporter_collect_duration_seconds` | gauge | — | Time spent collecting metrics |
| `android_exporter_push_duration_seconds` | gauge | — | Time spent pushing metrics |
| `android_exporter_payload_size_bytes` | gauge | — | Size of last payload in bytes |
| `android_exporter_metrics_count` | gauge | — | Number of metric families exported |
| `android_exporter_push_attempts_total` | counter | — | Total push attempts |
| `android_exporter_push_failures_total` | counter | — | Total failed push attempts |
| `android_exporter_job_scheduled` | gauge | — | Whether the periodic job is scheduled (0/1) |
| `android_exporter_collector_errors_total` | gauge | — | Number of collectors that failed this cycle |

## 2. Device / OS / build info (`DeviceInfoCollector`)

| Metric | Type | Labels | Description |
|---|---|---|---|
| `android_device_info` | gauge | manufacturer, model, brand, device, product, hardware, fingerprint, build_id, display_id, build_type, build_tags, android_release, android_codename, android_incremental, sdk_int, supported_abis | Device and OS build metadata |

## 3. Time / uptime (`UptimeCollector`)

| Metric | Type | Description |
|---|---|---|
| `android_device_elapsed_realtime_milliseconds` | gauge | Milliseconds since boot including deep sleep |
| `android_device_uptime_milliseconds` | gauge | Milliseconds since boot excluding deep sleep |
| `android_device_boot_time_seconds` | gauge | Estimated boot time as unix timestamp |

## 4. Memory (`MemoryCollector`)

| Metric | Type | Description |
|---|---|---|
| `android_memory_available_bytes` | gauge | Available RAM in bytes |
| `android_memory_total_bytes` | gauge | Total RAM in bytes |
| `android_memory_threshold_bytes` | gauge | Low-memory threshold in bytes |
| `android_memory_low` | gauge | Whether the system considers memory low (0/1) |
| `android_device_low_ram` | gauge | Whether `ActivityManager.isLowRamDevice()` (0/1) |

## 5. Storage (`StorageCollector`)

| Metric | Type | Labels | Description |
|---|---|---|---|
| `android_storage_total_bytes` | gauge | storage_scope | Total storage in bytes (per mount: `internal_data`, `internal_cache`, `external_storage`) |
| `android_storage_available_bytes` | gauge | storage_scope | Available storage in bytes |
| `android_storage_free_bytes` | gauge | storage_scope | Free storage in bytes (including reserved blocks) |
| `android_storage_block_size_bytes` | gauge | storage_scope | Filesystem block size in bytes |
| `android_storage_external_state` | gauge | state | Current `Environment.getExternalStorageState()` value |
| `android_storage_external_emulated` | gauge | — | Whether external storage is emulated (0/1) |
| `android_storage_external_removable` | gauge | — | Whether external storage is removable (0/1) |

## 6. Battery / power (`BatteryCollector`)

| Metric | Type | Labels | Description |
|---|---|---|---|
| `android_battery_level_ratio` | gauge | — | Battery level as 0.0–1.0 ratio |
| `android_battery_level_percent` | gauge | — | Battery level percentage |
| `android_battery_scale` | gauge | — | Battery level scale |
| `android_battery_status` | gauge | — | Battery status numeric code |
| `android_battery_status_info` | gauge | status | Battery status as labeled info metric |
| `android_battery_health` | gauge | — | Battery health numeric code |
| `android_battery_health_info` | gauge | health | Battery health as labeled info metric |
| `android_battery_plugged` | gauge | — | Plugged state (0=none, 1=AC, 2=USB, 4=wireless) |
| `android_battery_present` | gauge | — | Whether battery is present (0/1) |
| `android_battery_temperature_celsius` | gauge | — | Battery temperature |
| `android_battery_voltage_millivolts` | gauge | — | Battery voltage |
| `android_battery_technology_info` | gauge | technology | Battery chemistry (e.g. Li-ion) |
| `android_battery_charge_counter_microampere_hours` | gauge | — | Remaining charge counter |
| `android_battery_current_now_microamperes` | gauge | — | Instantaneous current |
| `android_battery_current_average_microamperes` | gauge | — | Average current |
| `android_battery_energy_nano_watt_hours` | gauge | — | Remaining energy |
| `android_battery_capacity_percent` | gauge | — | Capacity from `BatteryManager.BATTERY_PROPERTY_CAPACITY` |

Sentinel/unsupported `BatteryManager` properties are omitted rather than
reported as `0` — see CLAUDE.md invariant 2.

## 7. Connectivity / network topology (`NetworkCollector`)

| Metric | Type | Labels | Description |
|---|---|---|---|
| `android_network_active_connected` | gauge | — | Active network connected (0/1) |
| `android_network_active_roaming` | gauge | — | Active network roaming (0/1) |
| `android_network_active_info` | gauge | type_name, subtype_name | Active network metadata |
| `android_network_count` | gauge | — | Total number of known networks |
| `android_network_up` | gauge | iface | Network interface up (0/1) |
| `android_network_dns_servers_count` | gauge | iface | DNS server count per interface (count only — see privacy note below) |
| `android_network_routes_count` | gauge | iface | Route count per interface |
| `android_network_link_addresses_count` | gauge | iface | Link address count per interface |
| `android_network_proxy_configured` | gauge | iface | Whether a proxy is configured (0/1) |

Only bounded counts are exported by default; raw DNS servers / IP addresses
are gated behind `AppConfig.enableSensitiveNetworkLabels` (off by default).

## 8. Wi-Fi (`WifiCollector`)

| Metric | Type | Labels | Description |
|---|---|---|---|
| `android_wifi_enabled` | gauge | — | Wi-Fi enabled (0/1) |
| `android_wifi_state` | gauge | — | Wi-Fi state numeric code |
| `android_wifi_connected` | gauge | — | Wi-Fi connected (0/1) |
| `android_wifi_rssi_dbm` | gauge | — | Signal strength in dBm |
| `android_wifi_link_speed_mbps` | gauge | — | Link speed |
| `android_wifi_network_id` | gauge | — | Network ID |
| `android_wifi_info` | gauge | ssid, bssid | **Sensitive** — only exported when `enableSensitiveWifiLabels` is on |
| `android_wifi_dhcp_lease_duration_seconds` | gauge | — | DHCP lease duration |

## 9. Telephony (`TelephonyCollector`)

| Metric | Type | Labels | Description |
|---|---|---|---|
| `android_telephony_present` | gauge | — | Whether telephony feature exists (0/1) |
| `android_telephony_phone_type` | gauge | — | Phone type (0=none, 1=GSM, 2=CDMA, 3=SIP) |
| `android_telephony_network_type` | gauge | — | Network type numeric code |
| `android_telephony_data_state` | gauge | — | Data state (0–3) |
| `android_telephony_call_state` | gauge | — | Call state (0–2) |
| `android_telephony_operator_info` | gauge | operator_name, operator_numeric, country_iso, sim_country_iso | Operator metadata |

Never uses IMEI/IMSI/subscriber ID; degrades gracefully without
`READ_PHONE_STATE` (which is intentionally not requested by default).

## 10. Traffic counters (`TrafficCollector`)

| Metric | Type | Description |
|---|---|---|
| `android_network_total_receive_bytes` | counter | Total bytes received, all interfaces |
| `android_network_total_transmit_bytes` | counter | Total bytes transmitted, all interfaces |
| `android_network_total_receive_packets` | counter | Total packets received |
| `android_network_total_transmit_packets` | counter | Total packets transmitted |
| `android_network_mobile_receive_bytes` | counter | Mobile-interface bytes received |
| `android_network_mobile_transmit_bytes` | counter | Mobile-interface bytes transmitted |
| `android_network_mobile_receive_packets` | counter | Mobile-interface packets received |
| `android_network_mobile_transmit_packets` | counter | Mobile-interface packets transmitted |
| `android_exporter_uid_receive_bytes` | counter | Bytes received by this app's UID |
| `android_exporter_uid_transmit_bytes` | counter | Bytes transmitted by this app's UID |
| `android_exporter_uid_receive_packets` | counter | Packets received by this app's UID |
| `android_exporter_uid_transmit_packets` | counter | Packets transmitted by this app's UID |

Any counter returning `TrafficStats.UNSUPPORTED` is omitted, not zeroed.

## 11. Display (`DisplayCollector`)

| Metric | Type | Labels | Description |
|---|---|---|---|
| `android_display_width_pixels` | gauge | — | Display width |
| `android_display_height_pixels` | gauge | — | Display height |
| `android_display_density_dpi` | gauge | — | Display density |
| `android_display_xdpi` | gauge | — | Exact X DPI |
| `android_display_ydpi` | gauge | — | Exact Y DPI |
| `android_display_rotation` | gauge | — | Rotation (0–3) |
| `android_display_info` | gauge | name | Display metadata |

## 12. Hardware / software features (`FeatureCollector`)

| Metric | Type | Labels | Description |
|---|---|---|---|
| `android_feature_present` | gauge | name | Hardware/software feature present (value 1) |
| `android_gles_version` | gauge | version | OpenGL ES version |

## 13. Sensors (`SensorCollector`)

| Metric | Type | Labels | Description |
|---|---|---|---|
| `android_sensor_info` | gauge | name, vendor, type, type_name, version, wake_up | Sensor metadata |
| `android_sensor_power_milliamps` | gauge | name, type | Sensor power draw |
| `android_sensor_resolution` | gauge | name, type | Sensor resolution |
| `android_sensor_max_range` | gauge | name, type | Sensor maximum range |
| `android_sensor_min_delay_microseconds` | gauge | name, type | Sensor minimum sample delay |

Static inventory only — no continuous sampling by default (see CLAUDE.md /
INITIAL_PROMPT.md).
