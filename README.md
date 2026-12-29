# Huawei Watch GT 6 Pro heart rate, live on the web

**Project site: <https://brun3y.github.io/huawei-watch-realtime/>**

Watch the heart rate from a Huawei Watch GT 6 Pro live on a web page while
you train: the watch broadcasts over standard Bluetooth LE
(*HR Data Broadcasts*, service `0x180D`), a bridge in Chrome or the Android
app reads it and pushes it over WebSocket to a lightweight server, and the
dashboard shows it big, with a chart and zones, on any screen.

![Live heart-rate dashboard](docs/dashboard.png)

> ✅ **Phase 0 validated (Dec 24, 2026):** Bruney's GT 6 Pro does have
> *HR Data Broadcasts*. When enabled it advertises as `HUAWEI WATCH HR-C1C`
> and exposes the standard Heart Rate service (`0x180D`) with `0x2A37` in
> NOTIFY mode, confirmed with nRF Connect (64 bpm at rest, contact detected,
> no RR intervals in the value). Details in
> [`docs/fase-0-validacion.md`](docs/fase-0-validacion.md) (in Spanish). The
> MVP can also be tested end to end without a watch, using the bundled
> simulator.

## Vertical live view

The `/live` page fits Instagram Live and OBS in 9:16: large animated BPM,
full-session history colored by heart-rate zone, and an orbiting location
map blended into the chart. Zone times, session metrics, altitude, speed
and outdoor temperature stay visible over the map.

<p align="center">
  <a href="site/assets/live-session.png">
    <img src="site/assets/live-session.png" alt="Bruney's vertical live view with heart-rate history, five training zones, an orbiting map and session metrics." width="370">
  </a>
</p>

## MVP code

```
server/            Node server (dependencies: ws, qrcode)
  server.js        Static files + WebSocket relay + GET /health + GET /qr.svg
  package.json     npm start · npm run simulate
public/
  dashboard.html   Full-screen neon dashboard: animated BPM with a heartbeat
                   pulse, glowing zone-gradient chart, %max HR gauge,
                   sparkline, trend, computed-metric cards, a QR code
                   with the server address for the app to scan, and a
                   session log (bridge connect/disconnect, zone changes,
                   peaks, HRR60) downloadable as CSV/JSON
  live.html        Vertical 9:16 view-only page for Instagram lives:
                   giant BPM over a full session chart colored by historical
                   HR zones, MAX/MIN markers with timestamps, active-zone
                   glow and progress, blurred sample log, highlighted primary
                   metrics and zone times, no controls at all
  bridge.html      Web Bluetooth bridge: watch (0x180D/0x2A37) -> WebSocket
android-bridge/    Android bridge app: same BLE->WebSocket with the screen
                   off (foreground service), neon dashboard-style UI and QR
                   scanning to configure the server; APK via GitHub Actions
tools/
  simulator.js     Simulated workout to test without a watch
docs/
  fase-0-validacion.md   How to validate the broadcast on your GT 6 Pro
research.md        Full technical research (routes, limits, phases)
site/              Project landing page (GitHub Pages)
```

### Run it locally

Requires Node.js 18+.

```bash
cd server
npm install
npm start
```

- Dashboard: <http://localhost:8080/>
- Live view (9:16, for Instagram): <http://localhost:8080/live> — display
  only; it reads the personal profile you saved on the dashboard
- Watch bridge: <http://localhost:8080/bridge> (Chrome, HTTPS or localhost)

To connect the Android app without typing the IP, open **Ajustes → Conectar
celular** on the dashboard and tap **Escanear QR** in the Android app. The QR
carries the server URL (`ws://IP:port` on your local network) and the app
configures itself. Then tap **Iniciar**. You can also copy the URL manually.
When opening the dashboard on localhost, it detects the computer's network
addresses; if there are several, select the one your phone can reach. On a
local network, keep both devices on the same Wi-Fi. The QR is generated
locally, without external services.

No watch? In another terminal:

```bash
cd server
npm run simulate                 # or: npm run simulate -- --speed 10
npm run simulate -- --location   # also emit sample GPS + temperature,
                                 # to preview the map without a phone
```

### Location, altitude and temperature (optional)

The Android app has a **Share location and temperature** switch, **off by
default**. While it is on (and location permission is granted), the phone
sends its GPS position with altitude and speed, plus ambient temperature
from the phone sensor when it has one — most phones do not, and then no
temperature is sent rather than inventing one. The dashboard and `/live`
then show a map with a glowing dot at the current position. The dashboard
uses Leaflet + OpenStreetMap. The live view uses MapLibre with dark
CARTO/OpenStreetMap tiles, raised buildings and a slowly orbiting, tilted
camera. Without WebGL it uses a tilted raster-map fallback; without network
access, the available sensor readings remain visible.
Map libraries load on demand. The app re-sends the last known position
every 10 s (heartbeat), keeping the map visible when the phone is standing
still indoors and GPS stops delivering updates. Turning the switch off sends
`state:"off"` and the map disappears immediately. The dashboard hides the
location panel after 60 s without GPS updates. The live view keeps the last
shared point while heart-rate readings continue; it clears the panel when
both streams go quiet for 60 s. Raw coordinates and accuracy values are
not displayed in the live view.
Coordinates are never
exposed on `/health` (only timestamps), but remember there is still no
authentication: anyone with the server URL can watch the dashboard, so
only share location on a server you control.

When no fresh phone-temperature reading is available, `/live` looks up
outdoor air temperature from [Open-Meteo](https://open-meteo.com/). This is
weather data, labeled **Outdoor temp**, rather than a phone measurement.
The lookup uses coordinates rounded to 0.01° and refreshes every ten
minutes. Phone-sensor readings take priority. Stopping location sharing
clears the map and weather reading, aborts pending weather requests and
stops the camera orbit.

### Live video (optional, WebRTC)

The Android app (v1.2.1) also has a **Stream video** switch, **off by
default**. While it is on (camera permission granted, bridge running), the
phone streams its camera in real time over **WebRTC**: the server only
relays signaling (`offer`/`answer`/ICE over the same WebSocket), media
flows peer-to-peer between phone and each dashboard/`/live` viewer
(540×960 @ 24 fps H.264 hardware encoding, ~1.2 Mbps cap per viewer,
front/back camera switchable, no audio). In the dashboard and `/live` the video takes the map's panel as
the protagonist, with the map shrunk to a corner thumbnail when location
sharing is also on; turning the switch off removes the video instantly and
the map takes the panel back. A **Live preview** screen in the app shows
the camera inside a 9:16 mock of the `/live` layout so you can frame the
shot before or during streaming; with the switch off the preview is
local-only and nothing is transmitted.

Select **Silueta** in the dashboard for blocks of color and a neon contour
in the current heart-rate zone color, with the room and objects still visible.
The backlight pulses in time with recent heart-rate readings. On `/live`
the video fills the panel and follows the person within the crop. The setting
applies to the dashboard and `/live` viewers connected to the same server. Each browser renders the
effect locally with the [MediaPipe Selfie Segmenter](https://storage.googleapis.com/mediapipe-models/image_segmenter/selfie_segmenter/float16/1/selfie_segmenter.tflite).

The **Instagram** button on the local dashboard sends `/live` to Instagram
Live Producer. Run the server with FFmpeg (`libx264`) on your `PATH` and
open `http://localhost:8080/` in a regular Chrome or Edge window. Open the
live view, paste the session URL and key from Instagram, then select the
**Heart Rate** tab when prompted. The encoder sends 720×1280 video at 30 fps
with silent audio. Start and end the broadcast in Live Producer.

Honest limits: signaling uses a public STUN server but **no TURN**, so
video works on the same network and most home connections, but can fail
behind strict NAT/CGNAT (typical mobile data). Each extra viewer costs the
phone another peer connection (bandwidth, battery, heat), so the app caps
viewers at 3 and closes peers that stay disconnected. And the privacy
warning doubles: with no authentication yet, **do not deploy this server
publicly without a private key** — anyone with the link could watch your
video and location.

### Protocol

JSON over WebSocket, same port as HTTP:

| Direction | Message |
|---|---|
| Bridge/simulator → server | `{type:"hr", bpm, ts, source, rr?}` |
| Server → dashboards | the same message, relayed |
| Server → new client | `{type:"history", samples:[...]}` (session buffer) |
| Android app → server | `{type:"location", lat, lon, alt?, speed?, accuracy?, ts, source}` (only while location sharing is on) |
| Android app → server | `{type:"location", state:"off", ts}` (sharing turned off) |
| Android app → server | `{type:"env", tempC, ts, source}` (phone ambient temperature) |
| Server → dashboards | `location`/`env` relayed after validation; a new client also gets the last known location/env after the history |
| Android app → server | `{type:"video", state:"on"\|"off", ts, source}` (camera streaming toggled; relayed, last state sent to new clients) |
| Viewer ↔ Android app | `{type:"webrtc", from, to, viewerId, kind:"hello"\|"offer"\|"answer"\|"ice"\|"bye", sdp?, candidate?}` (WebRTC signaling, relayed only to the addressed peer, never broadcast) |

The buffer lives in memory (last ~2 h at 1 sample/s); there is no database
in the MVP. To use it while training away from home, deploy `server/` on any
Node host with HTTPS (Render, Railway, a VPS…; it listens on
`process.env.PORT`), open `/bridge` in Chrome on Android next to the watch
— or use the Android app — and open the dashboard wherever you want to see
it. A public server is not deployed yet; `Dockerfile` and `render.yaml` are
ready for a one-click Render deploy.

### Preview the project site locally

The project site's Interactive Preview uses the same `/live` view with a
simulated session. Build the static site from the repository root and serve it
with Python 3.

```bash
sh tools/build-site.sh
python3 -m http.server 8000 --bind 127.0.0.1 --directory build/site
```

Open <http://127.0.0.1:8000/#interactive-preview>.

### Computed metrics

From the BPM stream (~1 sample/s) the dashboard and the Android app compute
the same things with the same engine (`MetricsEngine` in
`public/dashboard.html`, `Metrics.kt` in the app). The session starts with
the first sample (in the app, when you tap Start; on the dashboard it
includes the received history). Intervals between samples are integrated
with a 10 s cap: a signal gap does not count as effort. Age, weight, sex,
resting HR and max HR are configured on each surface (localStorage /
SharedPreferences, with defaults of 35 years, 75 kg, male, 60 and 190 bpm);
if a value is missing, the metrics that need it show "—".

| Metric | How it is computed |
|---|---|
| Duration, average, min, max | Straight from the session samples |
| % max HR and current zone | BPM / max HR; zones Z1–Z5 from 0/60/70/80/90 % of max HR, with time in each zone |
| % heart-rate reserve | Karvonen: (HR − rest) / (max − rest) |
| TRIMP Edwards | Σ minutes in zone × zone weight (1–5) |
| TRIMP Banister | Σ per sample: minutes × %reserve × 0.64·e^(1.92·%reserve) for men, 0.86·e^(1.67·%reserve) for women (%reserve clipped to 0–1) |
| Calories (Keytel et al.) | kJ/min = −55.0969 + 0.6309·HR + 0.1988·weight + 0.2017·age (men); −20.4022 + 0.4472·HR − 0.1263·weight + 0.074·age (women); ÷ 4.184 → kcal/min, integrated per sample and never negative |
| Cardiac drift | Average HR of the second half vs the first, in %; only for sessions > 10 min, "—" before that |
| 60 s recovery (HRR60) | Automatic: a sustained peak ≥ 10 s (and ≥ rest + 40) followed by a drop ≥ 15 bpm; records peak − HR 60 s after the plateau ends, with its time. If HR rises again before that, it is cancelled (intervals do not count) |
| Session resting HR | 5th percentile of the samples; informational, not a substitute for measuring it on waking |

Honest limits: these are population-formula estimates, not measurements.
Keytel works reasonably for steady cardio and worse for strength/CrossFit;
drift only means something at constant effort (without pace/power you cannot
separate fatigue from simply going faster); HRR60 depends on the drop being
real and on not continuing to move hard. Without RR intervals there is no
HRV, and SpO2/pace/distance do not come out over BLE (see the research).

### Known limitations

- Over BLE only **BPM** comes out (and RR if the watch emits them): no pace,
  distance or SpO2; the calories shown are a computed estimate (Keytel), not
  watch data. Pace/distance/SpO2 would be the Health Kit Extended phase —
  see the research.
- Web Bluetooth: Chrome/Edge on Android/desktop only, with HTTPS or
  localhost and the bridge tab alive. Nothing on iOS. To train with the
  phone in your pocket there is the [`android-bridge/`](android-bridge/)
  app, which bridges with the screen off.
- No authentication: anyone with the URL can view the dashboard and publish
  samples. Fine for personal use; if it is ever exposed for real, a token
  needs to be added to the bridge.

## Research

The full technical research — what the GT 6 Pro allows (Lite Wearable,
HarmonyOS 6), BLE broadcast, Health Kit and Health Kit Extended,
Gadgetbridge, recommended architecture, phased plan and risks — is in
[`research.md`](research.md).

## Links

- Project site: <https://brun3y.github.io/huawei-watch-realtime/>
- Listed as **EXPERIMENT_014** on Bruney's personal page:
  <https://brun3y.github.io/>
