# Android bridge — GT 6 Pro heart rate with the screen off

Minimal Android app that replaces the Chrome bridge
([`../public/bridge.html`](../public/bridge.html)): it reads the heart rate
of the Huawei Watch GT 6 Pro over standard Bluetooth LE and uploads it over
WebSocket to this repo's server, **with the screen off and the phone in your
pocket** while you train. Optionally it can also share your location and
stream live video from the phone camera (both off by default, see below).

Validated on real hardware on 24 Dec 2026: when *Heart rate data broadcasts*
is enabled on the watch, the GT 6 Pro advertises itself as
`HUAWEI WATCH HR-C1C` and exposes the Heart Rate service (`0x180D`) with
notifications on `0x2A37`. This app scans filtering by `0x180D`, prefers the
name `HUAWEI WATCH HR…`, subscribes to `0x2A37` and publishes every sample
with the same protocol as the rest of the project:

```json
{"type":"hr","bpm":64,"ts":1766000000000,"source":"watch"}
```

(if the watch emitted RR intervals they would go as `"rr":[ms,...]`; the
validated GT 6 Pro does not emit them).

## Getting the APK (no Android Studio)

Every push that touches `android-bridge/` builds the debug APK in GitHub
Actions ([`.github/workflows/build-apk.yml`](../.github/workflows/build-apk.yml)):

1. On GitHub, **Actions** tab → **Build APK (puente Android)** run.
2. At the end of the run, download the **`hr-bridge-debug-apk`** artifact
   (a zip with `app-debug.apk` inside).
3. Copy the APK to the phone and install it. Android will ask you to allow
   installing from that source (it is a debug APK, not store-signed; normal
   for a personal project).

## Building locally

Requires JDK 17 and the Android SDK (platform 34, build-tools 34.0.0).

- **Android Studio:** open the `android-bridge/` folder and run the app. If
  Studio asks to generate the Gradle wrapper, accept (the repo ships
  `gradle/wrapper/gradle-wrapper.properties` pinning Gradle 8.7, but not the
  binary `gradle-wrapper.jar`).
- **Terminal:** with Gradle 8.7 installed,
  `cd android-bridge && gradle assembleDebug` leaves the APK at
  `app/build/outputs/apk/debug/app-debug.apk`.

Pinned, mutually compatible versions: Gradle 8.7, AGP 8.5.2, Kotlin 2.0.20,
compile/target SDK 34, minSdk 26. External dependencies: OkHttp (WebSocket),
ZXing (QR scanner), WebRTC (live video), RootEncoder (Instagram Live
RTMPS, Apache-2.0 via JitPack) and minimal AndroidX
core/appcompat. UI with Views/XML, no Compose.

> **WebRTC dependency note:** the classic `org.webrtc:google-webrtc`
> artifact no longer exists on Maven Central (it lived on Bintray/JCenter,
> shut down in 2021), so it cannot resolve with `google()` + `mavenCentral()`.
> The app uses `io.getstream:stream-webrtc-android:1.3.10` from Maven
> Central instead: a maintained fork that keeps the `org.webrtc.*` package
> and the same API (`PeerConnection`, `Camera2Capturer`, …).

## How to use it

1. Deploy the repo server ([`../server/`](../server/)) on an HTTPS host
   (Render, Railway, a VPS…) or run it on your local network to test.
2. On the watch, enable **Heart rate data broadcasts** and leave that screen
   active (or start the workout from there).
3. In the app, type the server URL and tap **Iniciar** (Start) — or tap
   **Escanear QR** and point at the QR code the dashboard shows: the URL is
   filled in and saved for you, no typing the IP by hand:
   - On the internet: `wss://your-server` (`https://…` or just the host are
     also accepted and converted).
   - On your local network: `ws://192.168.1.10:8080` (cleartext traffic is
     allowed only for this case; on the internet always use `wss://`).
4. The app finds the watch, connects and starts streaming. Lock the phone:
   the foreground service keeps working and the persistent notification
   shows your BPM and status.
5. The dashboard (server `/`) can be viewed from any screen.

The URL is saved. If the watch moves away or the server goes down, both
sides reconnect on their own with growing backoff (1 s → 30 s). The UI
counter says how many samples have been sent in the session.

The screen follows the web dashboard style: black background, giant BPM
beating in the zone color, live neon chart of the last 10 minutes and dark
cards, organized in sections: **Conexión** (URL, QR, start/stop),
**Transmisión** (location and video toggles), session metrics and
**Ajustes personales** (personal settings, collapsed by default).
**Rotating the phone to landscape** looks like the dashboard: full-screen
chart as the protagonist, giant BPM overlaid top-left, circular %HRmax gauge
top-right, trend vs 60 s ago and the metrics in a compact strip at the
bottom (URL, QR, location/video switches and start/stop stay in a discreet
row; personal settings and zone bars are edited in portrait). Rotating does
not restart the session: the service keeps running and the chart keeps its
history. It shows the **session metrics** computed from the BPM stream
(duration, %HRmax and % reserve, zone and time per zone, average/min/max,
Edwards and Banister TRIMP, Keytel calories and kcal/min, cardiac drift,
60 s recovery and session resting HR), identical to the dashboard's. The
**personal settings** (age, weight, sex, resting and max HR; defaults
35 years, 75 kg, male, 60 and 190 bpm) feed calories, TRIMP and % reserve:
they are saved, and if you edit something while the bridge is running the
metrics are recomputed immediately. Formulas and limits are in the
[root README](../README.md#métricas-calculadas).

## Permissions and why

| Permission | What for |
|---|---|
| `BLUETOOTH_SCAN` (Android 12+, with `neverForLocation`) | Finding the watch over BLE. Not used to locate you. |
| `BLUETOOTH_CONNECT` (Android 12+) | Connecting to the watch and reading `0x2A37`. It is also the permission that enables the `connectedDevice` foreground service type. |
| `ACCESS_FINE_LOCATION` / `ACCESS_COARSE_LOCATION` | On Android ≤ 11, BLE scanning requires location. On 12+ it is only requested if you enable "Compartir ubicación" (GPS + altitude for the dashboard/live map). |
| `CAMERA` | Scanning the server-URL QR code, and — only if you enable "Transmitir video" or open the Live preview — the phone camera for live video/framing. Requested at runtime when you turn the toggle on or open the preview; never used otherwise. No microphone permission is ever requested: the video has no audio. |
| `FOREGROUND_SERVICE` + `FOREGROUND_SERVICE_CONNECTED_DEVICE` | Keeping running with the screen off. |
| `FOREGROUND_SERVICE_LOCATION` | Extra service type only while "Compartir ubicación" is on with permission granted. |
| `FOREGROUND_SERVICE_CAMERA` | Extra service type only while "Transmitir video" is on with camera permission granted, so the video keeps going with the screen off. |
| `POST_NOTIFICATIONS` (Android 13+) | The persistent notification with your BPM/status. If you deny it, the bridge still works. |
| `INTERNET` / `ACCESS_NETWORK_STATE` | The WebSocket to the server. |
| `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` | Optional button to leave battery optimization (see limitations). |

No WakeLock is used: the foreground service is enough to receive BLE
callbacks and keep the socket alive with the screen off.

## Sharing location and temperature (optional)

The **Compartir ubicación y temperatura** switch is **off** by default. If
you enable it (Android asks for the location permission at that moment; if
you deny it, the switch turns back off), the app sends the server your GPS
with altitude and speed every ~2 s, plus the ambient temperature from the
phone sensor **if it has one** — most phones have no ambient temperature
sensor, and in that case the app says so on screen and sends no invented
temperature. The dashboard and the vertical `/live` view then show a map
(Leaflet + OpenStreetMap) with a bright dot at your position, altitude,
temperature, speed and pace. Turning the switch off notifies the server and
the map hides instantly; it also hides on its own if data stops arriving
for 30 s. You can toggle it while the bridge is running, without restarting
the session. Note: the server has no authentication, so only share location
on a server of your own.

## Live video (optional, WebRTC)

The **Transmitir video** switch is **off** by default. The intent is saved,
but the camera only starts while the bridge is running and the camera
permission is granted (requested when you flip the switch; if you deny it,
the switch turns back off). While it is on, the app announces
`{"type":"video","state":"on","source":"android-bridge"}` over the existing
WebSocket (and re-announces after every reconnect), and each viewer who
opens the dashboard or `/live` gets a WebRTC peer connection with the phone
camera: **video only, no audio**, 540×960@24 portrait, front camera by
default (switchable to the rear camera from the Transmisión section or from
the preview), capped at ~1.2 Mbps per viewer, H.264 hardware encoding. Turning the switch off or
stopping the bridge announces `"state":"off"` before closing, and the video
panel disappears for viewers. The video keeps going with the screen off or
the app in the background while the switch is on and the service is alive;
the persistent notification shows `VIDEO en vivo (n)` with the viewer
count.

**Vista previa Live** opens a full-screen 9:16 framing preview that mirrors
the `/live` view: live badge, giant BPM in the zone color, live chart, the
camera in the neon video panel, and a metrics row — with real session data
(or `--` with no signal). Privacy decision: if video is off, the preview
starts **local capture only** — nothing is announced, no viewer can connect,
and closing the preview turns the camera off. If you are already streaming,
the preview attaches to the live capture (badge `● EN VIVO`) and closing it
does not stop the stream. The front-camera preview is mirrored like any
selfie; what viewers see is not mirrored. Leaving the app or rotating the
phone closes the preview (a running stream is unaffected).

Video limits, honestly:

- **No TURN server**, only public STUN (`stun.l.google.com:19302`).
  Viewers behind symmetric NAT/CGNAT (common on mobile data) may fail to
  connect even though everything else works; on the same Wi-Fi or typical
  home broadband it usually connects.
- **Battery, heat and data:** camera + encoder + radio is the most expensive
  thing the app does. Each viewer is a separate peer connection with its
  own encoder, so CPU/heat and upload bandwidth scale per viewer
  (~2 Mbps ≈ 0.9 GB/hour of upload per viewer at the cap). Long streams
  will drain and warm the phone; plug it in when you can.
- **Android 14+ foreground-service rules:** a `camera`-type foreground
  service started while the app is in the background may be denied camera
  access. Here the switch and the Start button are tapped with the app in
  the foreground, which is the supported path; after that the stream
  survives screen-off/background as long as the service lives. If the
  system kills the service, the video ends with it.
- **No authentication**, like the rest of the MVP: while the switch is on,
  anyone who can reach your server can watch the video. Only stream to a
  server of your own, and turn the switch off when you are done.

## Instagram Live (optional, RTMPS, no server)

The **Instagram Live** section streams straight from the phone to
Instagram over RTMPS — no project server and no computer sending video.
The app composes a vertical 9:16 picture (720×1280@30, H.264) with the
phone camera plus an overlay with BPM, zone and the 10-minute chart, and a
silent AAC track (the microphone is never captured and `RECORD_AUDIO` is
never requested). The watch session can run **without a WebSocket URL**:
tap **Iniciar** with the URL field empty and the BPM still feeds the
overlay. If the watch disconnects, the overlay shows *Sin señal del reloj*
and recovers when it reconnects. The map and silhouette filter are a later
stage (see [`../docs/plan-android-instagram-live.md`](../docs/plan-android-instagram-live.md)).

The camera is optional: with **Usar cámara** off the app never opens the
camera and streams only the dashboard composition (same layout as the
`/live` page). With it on, the capture resolution is picked from the
sizes the chosen camera actually supports (16:9 near 720p, with fallback
to the next supported size) instead of a fixed 1280×720, which some
phones reject with `IllegalArgumentException: Unsupported resolution`.

Only one camera capture runs at a time: while Instagram Live is sending,
the WebRTC video switch cannot open the camera, and vice versa. The
foreground service keeps the capture alive when you switch to Chrome;
**Detener envío** is available in the app and in the persistent
notification, and stopping releases camera and encoder.

### Live Producer steps

1. Open Instagram Live Producer in Chrome (desktop mode on the phone works
   for a practice session) and create a live; copy the **stream URL**
   (`rtmps://…`) and the **stream key**.
2. In the app, paste URL and key in the Instagram Live section. With
   **Guardar credenciales en este teléfono** on, they are stored as a named
   profile (e.g. *Cuenta principal*); with it off they live only in memory
   for that session and disappear when the app closes.
3. Tap **Enviar señal**. States: *Conectando* → *Enviando señal* →
   *Reconectando* on network drops (retries with the session credentials).
   If Instagram rejects the credentials, retries stop and the app asks you
   to update URL and key.
4. When the signal arrives, tap **Iniciar directo** in Live Producer to
   make it public. To finish, end the live in Instagram first, then tap
   **Detener envío** in the app.

### Saved profiles and key replacement

Meta renews the Live Producer key every time it is used, so expect to
paste a fresh URL+key before each live. Selecting a saved profile loads
both values (key masked); editing them and sending with saving on replaces
the pair together and applies to that send. **Eliminar perfil** removes it.
Profiles are encrypted with AES-GCM using an Android Keystore key, stored
in private no-backup storage and excluded from Auto Backup/cloud backup;
the URL and key never appear in logs, notifications or error messages.

Honest status: this mode is implemented and compiles in CI, but it has not
yet been validated against real Instagram for 30 minutes on hardware —
start with a Live Producer practice session. Upload is ~2.5 Mbps
(≈1.1 GB/hour); on mobile data, a time-based unlimited package helps.

## Honest limitations

- **The watch broadcast must stay active.** If you leave that screen or end
  the workout, the watch stops advertising `0x180D` and the app stays on
  "Buscando reloj…" until you re-enable it.
- **BPM only.** Pace, distance and SpO2 do not come out over BLE (see
  [`../research.md`](../research.md)); that would be the Health Kit Extended
  phase. The calories the app shows are an estimate computed from BPM
  (Keytel), not data from the watch.
- **The manufacturer may kill the service** in long sessions (aggressive
  battery saving, especially on some Chinese Android phones). Mitigation:
  tap **Permitir ejecución en segundo plano** in the app (inside the
  collapsed personal settings) and, if your phone has its own
  "auto-start"/"background activity" setting for the app, enable that too.
- **No authentication**, like the rest of the MVP: anyone with the server
  URL can view the dashboard and publish samples.
- **Debug APK**: no release signing or Play Store; installed by hand and
  treated by Android as an unknown-source app.
- Huawei Health and this app may fight over the BLE connection to the watch
  while it broadcasts; if the app cannot find it, close Huawei Health or
  toggle the phone's Bluetooth off/on.
