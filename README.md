# NavAT

**NavAT** is an Android turn-by-turn GPS navigation companion and low-latency telemetry streamer built for a custom **240 × 320 ESP32 hardware HUD** (`DisplayESP`). It combines OpenStreetMap routing, local SQLite & rolling tile caching, responsive rotation/GNSS heading fusion, zero-allocation 30 Hz UDP vector projection, incoming call alerts, and an in-app 1:1 hardware simulator.

---

## Key Features

- **Hybrid Bluetooth SPP → Hotspot UDP Transport** ([`Esp32HybridTransmitter`](app/src/main/java/com/example/navat/streaming/Esp32HybridTransmitter.kt))
  - **Phase 1 (Bluetooth Handshake):** Connects over Classic Bluetooth SPP (`00001101-0000-1000-8000-00805F9B34FB`), supports scanning nearby 2.4 GHz Wi-Fi SSIDs (`SCAN\n`), sends hotspot credentials (`WIFI:<ssid>\t<password>\n`), receives the ESP32's assigned `IP:<ip>` (or `ERR:WIFI_FAIL`), and closes the Bluetooth socket cleanly.
  - **Phase 2 (30 Hz Raw UDP):** Streams compact little-endian `"MP"` packets over an unbound `DatagramSocket` with DSCP Expedited Forwarding (`trafficClass = 0xB8`) to `<esp32Ip>:4210` at a monotonic 30 Hz (`33 ms`) cadence without touching cellular internet or Android Private DNS.
  - **Keepalive & Clean Disconnect:** Sends `KA` keepalive datagrams every `1.5 s` while idle/previewing, and transmits 3× `BYE` datagrams (`30 ms` apart) on disconnect with a `1.2 s` ESP32 reset cooldown.

- **Zero-Allocation 30 Hz Vector Pipeline** ([`RoadProjector`](app/src/main/java/com/example/navat/navigation/RoadProjector.kt), [`UdpMapSerializer`](app/src/main/java/com/example/navat/streaming/UdpMapSerializer.kt))
  - Uses pre-allocated primitive scratch buffers (`LiveProjectionScratch`) and caller-owned 600-byte UDP buffers to project nearby streets and the active route into 240 × 220 viewport coordinates (`y = 55..275`).
  - Precomputes WGS84 bounding boxes on `RoadPolyline` instances for early culling prior to trig rotation and Cohen-Sutherland clipping, selecting up to **40** prioritized background street segments (closest + connected intersections) and **25** active route segments.
  - Logs 1 Hz performance summaries under Logcat tag `NavAT_PERF` (`txFps`, `projAvgMs`, `projMaxMs`, `compassHz`, `heading`, `waysTotal`, `waysCulled`, `bgSent`).

- **Dual-Mode Offline + Online Maps & Tile Cache**
  - **Place Search & Shared Links:** Search OpenStreetMap places via Komoot Photon + Nominatim fallback ([`OsmPlaceSearchClient`](app/src/main/java/com/example/navat/maps/OsmPlaceSearchClient.kt), [`NominatimClient`](app/src/main/java/com/example/navat/maps/NominatimClient.kt)), or paste/share shortened Google Maps URLs (`maps.app.goo.gl`, `goo.gl/maps`) via [`GoogleMapsLinkExtractor`](app/src/main/java/com/example/navat/maps/GoogleMapsLinkExtractor.kt).
  - **Turn-by-Turn & Surrounding Roads:** Fetches driving routes + alternatives from OSRM ([`OsrmRoutingClient`](app/src/main/java/com/example/navat/maps/OsrmRoutingClient.kt)) and surrounding roads from `api.overpass.ch` (with conditional fallback to `overpass.private.coffee`) serialized behind a dedicated Overpass `Mutex` ([`OverpassRoadClient`](app/src/main/java/com/example/navat/maps/OverpassRoadClient.kt)).
  - **Lock-Free Live Snapshots:** Persists trips, polylines, maneuvers, and road buffers in SQLite (`navat_offline.db` via [`NavAtDatabaseHelper`](app/src/main/java/com/example/navat/data/NavAtDatabaseHelper.kt) and [`OfflineTripRepository`](app/src/main/java/com/example/navat/data/OfflineTripRepository.kt)) plus a 30-tile LRU local tile cache ([`RollingRoadTileCache`](app/src/main/java/com/example/navat/navigation/RollingRoadTileCache.kt)), merging new online tiles atomically into an `AtomicReference<List<RoadPolyline>>` without stalling the 30 Hz loop.

- **Foreground Navigation & Heading Fusion** ([`NavigationForegroundService`](app/src/main/java/com/example/navat/service/NavigationForegroundService.kt), [`HeadingFusionEngine`](app/src/main/java/com/example/navat/navigation/HeadingFusionEngine.kt))
  - Runs as a `FOREGROUND_SERVICE_TYPE_LOCATION` service holding `PARTIAL_WAKE_LOCK` and `WIFI_MODE_FULL_LOW_LATENCY` so navigation and 30 Hz UDP streaming continue reliably with the screen off.
  - Fuses 1 Hz GNSS course headings at speed (`>= 6.0 km/h`) with responsive lock-free `TYPE_ROTATION_VECTOR` compass azimuth updates (`SENSOR_DELAY_GAME`, shortest-arc `alpha = 0.38f`, `0.5°` deadband) when stationary or slow.
  - Automatically triggers silent OSRM rerouting when online off-route, or displays a relative `REJOIN ROAD` compass bearing when offline ([`OffRouteRecoveryTracker`](app/src/main/java/com/example/navat/navigation/OffRouteRecoveryTracker.kt)).

- **Live Display Customization, Preview & Simulator** ([`HardwareDisplayPreviewView`](app/src/main/java/com/example/navat/HardwareDisplayPreviewView.kt), [`FakeRouteSimulator`](app/src/main/java/com/example/navat/FakeRouteSimulator.kt))
  - Live controls for **Map Zoom** (`0.5×–2.5×`), **Route Line Width** (`2–20 px`), **Arrow Size** (`0.6×–2.0×`), and 5 RGB565 route colors (`Cyan`, `Neon Green`, `Amber`, `Orange`, `Magenta`) backed by `@Volatile` properties in [`HudRepository`](app/src/main/java/com/example/navat/navigation/HudRepository.kt).
  - Full-route north-up **Preview Journey** ([`StaticRouteOverviewProjector`](app/src/main/java/com/example/navat/navigation/StaticRouteOverviewProjector.kt)) and interactive **Simulated Screen** (`1:1 Real Size`, `2×`, `Fit Width`) with Start (`S`) and Destination (`D`) markers; background phone canvas redraws automatically pause during live ESP32 UDP streaming.

- **Incoming Call Alert Overlay** ([`CallStateMonitor`](app/src/main/java/com/example/navat/service/CallStateMonitor.kt))
  - Monitors incoming calls (`CALL_STATE_RINGING`) in the foreground service and streams caller labels (`ICON_INCOMING_CALL = 6`) to the HUD, restoring navigation frames once answered or ended.

---

## HUD Wire Protocol

All multi-byte integers are **little-endian**.

### 1. Map Frame Packet (`"MP"`, port `4210`, max `<= 547` bytes with trailer)

| Offset | Size | Field | Description |
| --- | --- | --- | --- |
| `0..1` | 2 B | `magic` | `0x4D, 0x50` (`"MP"`) |
| `2..3` | 2 B | `seq` | Rolling sequence number (`uint16`) |
| `4` | 1 B | `speedKmh` | Rider speed in km/h (`0..255`) |
| `5..6` | 2 B | `turnDistM` | Distance to next maneuver in meters (`uint16`) |
| `7..8` | 2 B | `remDistKm10` | Remaining trip distance in `0.1 km` units (`uint16`) |
| `9` | 1 B | `turnIcon` | `0` Straight, `1` Left, `2` Right, `3` U-Turn, `4` Roundabout, `5` Off-Route Compass, `6` Incoming Call |
| `10` | 1 B | `bgCount` | Background street segment count (`0..40`) |
| `11` | 1 B | `rtCount` | Active route segment count (`0..25`) |
| `12..` | `(bgCount + rtCount) * 8 B` | `segments` | Repeated `(int16 x1, int16 y1, int16 x2, int16 y2)` segments |

### 2. Optional 15-Byte `"ST"` Style & Marker Trailer (appended immediately after `segments`)

| Offset | Size | Field | Description |
| --- | --- | --- | --- |
| `+0..+1` | 2 B | `tag` | `0x53, 0x54` (`"ST"`) |
| `+2` | 1 B | `routeWidthPx` | Route line width clamped `1..10` (`uint8`) |
| `+3` | 1 B | `arrowScale10` | `round(arrowScale * 10)` clamped `3..25` (`uint8`) |
| `+4..+5` | 2 B | `routeColor565` | Route line color encoded as RGB565 (`uint16`) |
| `+6` | 1 B | `flags` | Bit `0x01`: `hasStart`, Bit `0x02`: `hasDest`, Bit `0x04`: `isPreview` |
| `+7..+10` | 4 B | `startX, startY` | Projected Start marker coordinates (`int16, int16`) |
| `+11..+14` | 4 B | `destX, destY` | Projected Destination marker coordinates (`int16, int16`) |

### 3. Control & Call Packets
- **Keepalive (`KA`):** 2-byte UDP packet `0x4B, 0x41` sent every `1.5 s` when connected without active navigation frames.
- **Disconnect (`BYE`):** 3-byte UDP packet `0x42, 0x59, 0x45` sent 3× (`30 ms` apart) to reset the ESP32 back to Bluetooth handshake mode.
- **Incoming Call:** `turnIcon = 6`, `bgCount = 0`, `rtCount = 0`, followed by `uint8 callerLen` (`<= 24`) and ASCII caller bytes.

---

## Requirements & Setup

- **Android Studio / JDK:** JDK 11+
- **Android SDK:** Compile & Target SDK `37`, Min SDK `26` (Android 8.0+)
- **Gradle / AGP:** Gradle `9.6.0` (included via wrapper), Android Gradle Plugin `9.5.3`
- **Hardware Companion:** ESP32 HUD firmware advertising Classic Bluetooth SPP device `DisplayESP` and listening on UDP port `4210` over the phone's 2.4 GHz mobile hotspot.

### Overpass API Key Configuration

Overpass surrounding-road queries default to [`https://api.overpass.ch/v1/interpreter`](https://overpass.ch/) using an API key read from your git-ignored `local.properties` file:

```properties
# local.properties (do not commit this file)
OVERPASS_CH_API_KEY=your_overpass_ch_api_key_here
```

If `OVERPASS_CH_API_KEY` is omitted from `local.properties`, `BuildConfig.OVERPASS_CH_API_KEY` defaults to `""` and the app conditionally falls back to `overpass.private.coffee`.

---

## Build & Test

### Build Debug APK
```powershell
.\gradlew.bat assembleDebug
```
*(macOS / Linux: `./gradlew assembleDebug`)*

### Run JVM Unit Tests
```powershell
.\gradlew.bat :app:testDebugUnitTest
```

Unit test coverage includes binary packet serialization (`UdpMapSerializerTest`), Hybrid BT/UDP handshake & socket setup (`Esp32HybridTransmitterTest`), Bluetooth framing (`Esp32BluetoothTransmitterTest`), projection/culling/heading fusion (`LiveNavigationEngineTest`), caching & Overpass client logic (`OfflineRoutingLogicTest`), Google Maps link extraction (`GoogleMapsLinkExtractorTest`), and route simulation (`FakeRouteSimulatorTest`).

---

## Permissions Overview

- **Location (`ACCESS_FINE_LOCATION`, `ACCESS_COARSE_LOCATION`, `ACCESS_BACKGROUND_LOCATION`, `FOREGROUND_SERVICE_LOCATION`):** Continuous 1 Hz GNSS tracking and foreground navigation while the phone screen is locked.
- **Bluetooth (`BLUETOOTH_CONNECT`, `BLUETOOTH_SCAN`, legacy `BLUETOOTH` / `BLUETOOTH_ADMIN`):** Paired device discovery (`DisplayESP`), Wi-Fi scan trigger, and initial hotspot credential handshake.
- **Network & Power (`INTERNET`, `ACCESS_NETWORK_STATE`, `CHANGE_NETWORK_STATE`, `WAKE_LOCK`, `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`, `POST_NOTIFICATIONS`):** Routing/map queries, validated online tile checks, and uninterrupted 30 Hz Wi-Fi UDP transmission.
- **Call Alerts (`READ_PHONE_STATE`, `READ_CALL_LOG`, `READ_CONTACTS`):** Optional caller-name resolution for HUD incoming-call notifications.

---

## Project Layout

```text
app/src/main/java/com/example/navat/
├── MainActivity.kt                  # Trip planning UI, sliders, HUD setup & simulator dialogs
├── HardwareDisplayPreviewView.kt    # 240×320 canvas renderer matching ESP32 HUD output
├── FakeRouteSimulator.kt            # Simulated ride generator for UI & HUD testing
├── MapPacket.kt                     # Shared HUD frame data model
├── data/                            # SQLite schema & offline trip/polyline repository
├── maps/                            # Photon, Nominatim, OSRM, Overpass, and Google Maps link clients
├── navigation/                      # Projection scratch buffers, heading fusion, caches & state
├── service/                         # Foreground location service & call-state monitor
└── streaming/                       # Hybrid BT->UDP transmitter & binary packet serializer
```
