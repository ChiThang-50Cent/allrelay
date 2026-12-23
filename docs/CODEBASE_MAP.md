---
last_mapped: 2026-12-23T06:56:07Z
total_files: 202
---

# Codebase Map

> Last mapped: 2026-12-23T06:56:07Z, for v0.2.26

## System Overview

AllRelay turns a rooted Android phone into a screen/control endpoint, camera, microphone input, and speaker. Android owns listening sockets; Ubuntu connects to the phone and coordinates streams. The dashboard and tray only call the local Go service.

```mermaid
flowchart LR
    subgraph Phone[Android phone]
        App[AllRelay Android app]
        Daemon[Rooted Wi-Fi daemon]
        App -->|app_process launch| Daemon
    end

    subgraph Ubuntu[Ubuntu user session]
        Server[allrelay-server]
        Web[Dashboard and /remote]
        Tray[GTK tray]
        Media[PipeWire/PulseAudio, FFmpeg, V4L2]
        Web <-->|HTTP + WebSocket| Server
        Tray -->|local HTTP API| Server
        Server --> Media
    end

    Daemon <-->|TCP 5000, one connection per stream| Server
    Daemon -->|UDP 5000 discovery reply| Server
```

### Runtime ownership

| Runtime | Owner | Boundary |
|---|---|---|
| Android control app | `android/app/**` | Starts/stops the daemon with root, exposes ADB controls on phone TCP 5008, and contains the keyboard which inserts the text typed on the PC. It does not carry media. |
| Android Wi-Fi daemon | `daemon/**` | Accepts phone media/control sockets, captures/encodes media, plays reverse speaker audio, serves discovery. Started as root, then runs as `shell`. A second process (`CleanUp`) restores the display and the fold state if it dies. |
| Ubuntu coordinator | `allrelay-server/**` | Connects to the phone, owns stream lifecycle, routes media, exposes HTTP/WebSocket. |
| Browser/tray | `internal/web/static/**`, `scripts/allrelay-tray.py` | Local clients of the Go HTTP API. Never connect to Android stream ports. |
| Packaging | `scripts/`, `deb/` | Produces the APK and Debian artifacts. |

## Directory Structure

```text
allrelay/
├── allrelay-server/                 Ubuntu Go receiver and web service
│   ├── cmd/allrelay-server/         production entrypoint
│   ├── cmd/mock-android-server/     test/manual protocol simulator
│   └── internal/
│       ├── web/                     HTTP API, controller, WebSocket hub, browser assets
│       ├── transport/               Android TCP connections, handshake and dial retries
│       ├── protocol/                AllRelay 16-byte media framing and demuxer
│       ├── audio/                   Opus, PipeWire/PulseAudio and FFmpeg capture
│       ├── video/                   Annex-B inspection, FFmpeg/V4L2 output
│       ├── discovery/               route-aware UDP subnet scanner
│       ├── logging/                 size-limited log file
│       └── {bitrate,control,heartbeat,input,reconnect}/  currently unwired utilities
├── android/                         AllRelay Android control application
├── daemon/                          Java phone daemon, contains code derived from scrcpy v5.2 (see NOTICE)
├── scripts/                         APK/Debian build helpers, shell helper and GTK tray source
├── NOTICE                           credits of the code from scrcpy and AOSP, included in the APK
├── deb/                             Debian package staging tree and user systemd units
├── assets/                          desktop launcher and icon source
├── docs/                            user docs, protocol notes, this map
└── bin/                             ignored build artifacts
```

## Module Guide

### Ubuntu receiver and stream lifecycle

**Purpose:** Connect to the phone, start/stop each media flow, publish state, and provide the only desktop-side API.

**Entry point:** `allrelay-server/cmd/allrelay-server/main.go`

| File / module | Responsibility |
|---|---|
| `internal/web/server.go` | `WebServer`, routes, current connection status, template/static lookup, dynamic URL publication. |
| `internal/web/controller.go` | `ServerController`; source of truth for connection and screen/camera/mic/speaker lifecycle. |
| `internal/web/phone_monitor.go` | Probes the connected phone over UDP discovery and publishes `unresponsive`. |
| `internal/transport/connection.go` | Dialing of each stream with retries, handshake, stream install/close. |
| `internal/protocol/{packet,demuxer}.go` | Big-endian packet decoding and handler dispatch. |
| `internal/web/hub.go` | WebSocket client pumps, H.264 replay cache, status/event broadcast, raw control forwarding. |
| `internal/web/adb.go` | Dashboard-mediated Android ADB control (phone API 5008 and host `adb`). |
| `internal/discovery/scanner.go` | Default-route-aware UDP discovery. |

**Public API:** `GET /`, `GET /remote`, `GET /api/status`, `GET /api/phones`, `POST /api/phones/scan` (`?known=1` asks the phones found before first), `POST /api/connect`, `POST /api/disconnect`, `POST /api/streams/toggle`, `GET /api/streams/metrics`, `GET /ws`; `/api/adb/{connect,disconnect,status}` are in `adb.go`.

**Dependency direction:** `cmd` → `web.WebServer` → `ServerController` → `transport` + media helpers. Browser/tray → HTTP/WebSocket → `web`; no reverse dependency.

**Lifecycle invariant:** `ToggleStream()` cancels and waits outside the controller mutex, then re-reads state. Each stream has `Active`, `Running`, a generation counter, cancellation function, and `done` channel. Socket closure is intentional cancellation: it wakes a demuxer blocked in `Read`.

### Four media flows

| Stream | Id / direction | Android source | Ubuntu consumer | User-facing result |
|---|---|---|---|---|
| Screen | 1, phone → PC | `ScreenCapture` → `WifiSurfaceEncoder` H.264 | `runScreenCapture()` → Hub → browser WebCodecs | `/remote` viewer and raw input control |
| Camera | 2, phone → PC | `CameraCapture` → H.264 | `runCameraCapture()` → FFmpeg → V4L2 | `/dev/video10` camera |
| Mic | 3, phone → PC | `AudioDirectCapture` → Opus. The source is `VOICE_COMMUNICATION` when the speaker is allowed, for echo cancellation, else `MIC`. | `runMicCapture()` → `pacat` null sink/source | **AllRelay Phone Mic** input |
| Speaker | 4, PC → phone | `AudioReversePlayback` → Android AudioTrack | FFmpeg monitor capture → Go Opus encoder | Phone plays PC audio |
| Control | 5, bidirectional | `Controller` | Hub forwards browser binary controls | Touch, keyboard, text, clipboard, display power |

The microphone stream is `StreamMic`. No independent Android playback-audio stream is present.

### Android control application

**Purpose:** Native UI for root daemon lifecycle and wireless ADB support, and keyboard for the text typed on the PC.

| File | Responsibility |
|---|---|
| `android/app/src/main/java/com/allrelay/app/ToggleActivity.kt` | Exported launcher; power button; settings (camera, microphone, wireless ADB, restart, log); status polling. |
| `RootDaemonManager.kt` | Root shell launch script and daemon options, JAR lookup/copy, daemon checks (process and discovery query), Android ADB helpers. |
| `PcKeyboardService.kt` | Input method which inserts the text for the daemon (`control/PcKeyboard.java`), through a content provider and a binder restricted to the shell user. |
| `AppUpdatedReceiver.kt` | Restarts `AllRelayService` after an update of the APK. The daemon is not restarted. |
| `AllRelayService.kt` | Sticky foreground service with unauthenticated phone HTTP controls on port 5008. |
| `android/app/build.gradle.kts` | Bundles the release daemon artifact as `allrelay.jar`. |

`RootDaemonManager` always copies the bundled APK asset, writes `/data/local/tmp/allrelay-start.sh`, clears stale ports/processes, then runs `app_process / com.allrelay.daemon.Server`. APK updates require **Restart AllRelay** in the settings of the app to change the active daemon bytecode/options. The daemon does not auto-start after reboot; open the app and tap the power button.

`AllRelayService` exposes `GET /health`, `GET /adb/status`, and ADB enable/disable/heartbeat/authorize POST endpoints on TCP 5008. Its idle auto-disable state is Android SharedPreferences, not a repository-managed file.

### Android Wi-Fi daemon

**Purpose:** Capture the phone screen, camera and microphone, play the PC audio and inject the input, over direct Wi-Fi TCP listeners.

**Entry point:** `daemon/src/main/java/com/allrelay/daemon/Server.java`

| File / class | Responsibility |
|---|---|
| `Options.java` | `key=value` parser of the options passed by `RootDaemonManager`. |
| `Server.java` | Persistent TCP listener, dispatch of the clients to one thread per stream, connection timeouts, handshake, UDP discovery. |
| `CleanUp.java` | Separate process which restores the display power and cancels the fold override if the daemon dies. |
| `device/WifiStreamer.java` | Writes AllRelay framed media to TCP `OutputStream`s. |
| `device/FoldManager.java` | Opens a folded phone (device state override) during a screen session. |
| `device/WifiLowLatency.java` | Keeps the Wi-Fi out of power save while a stream is running (for the speaker, while the PC sends audio). |
| `model/StreamId.java` | SCREEN/CAMERA/MIC/SPEAKER/CONTROL IDs. |
| `display/DisplayMonitor.java` | Detects the rotations and size changes of the screen. |
| `video/{ScreenCapture,CameraCapture}.java` | Video sources, with the limits of `VideoConstraints.java`. |
| `video/WifiSurfaceEncoder.java` | H.264 MediaCodec adapter; screen bitrate separate from camera bitrate. |
| `audio/WifiAudioEncoder.java` | Opus MediaCodec adapter for phone-originated audio. |
| `audio/AudioReversePlayback.java` | Reads reverse Opus speaker stream and plays it on Android. |
| `control/{ControlChannel,Controller}.java` | Raw binary input/control protocol. |
| `control/PcKeyboard.java` | Selects the keyboard of the app when text is typed, and the previous one at the end of the session. |

The capture, MediaCodec, control and hidden Android API code comes from scrcpy, reduced to what AllRelay uses. Each file which comes from it has a license header.

**Constraints:** Wi-Fi listeners bind the network interface without authentication/encryption. The daemon requires Android 12+.

### Dashboard and tray

**Purpose:** Two local interfaces over one HTTP API.

| File | Responsibility |
|---|---|
| `internal/web/static/app.js` | Dashboard state, API client, `/remote` behavior, WebSocket H.264/WebCodecs, browser control serialization. |
| `internal/web/templates/{index,remote}.html` | Dashboard and standalone remote viewer documents. |
| `internal/web/static/style.css` | Dashboard/remote rendering. |
| `scripts/allrelay-tray.py` | GTK/Ayatana tray HTTP client; background worker and discovery/status polling. |
| `scripts/allrelay-helper.sh` | `allrelay open|tray|url|status|start|stop|restart|logs`. |

Dashboard screen start opens `/remote` first and tracks its popup handle. Tray opens `/remote` through `xdg-open` and has no browser-window handle, so it cannot focus/close/detect the viewer. Both submit the same `POST /api/streams/toggle` request.

The remote viewer receives H.264 video only.

### Packaging and deployment

| Artifact | Builder | Runtime cutover |
|---|---|---|
| `bin/allrelay-app-debug.apk` | `scripts/build-apk.sh` | Install APK; open app and start or restart the daemon. |
| `bin/allrelay_<version>_amd64.deb` | `scripts/build-deb.sh` | `dpkg -i`; restart user server/tray. |

`build-apk.sh` rebuilds the daemon and bundles it in the debug APK. `build-deb.sh` builds only the Go binary and desktop package.

The Debian user service runs the Go server on localhost with a dynamic port and writes `$XDG_RUNTIME_DIR/allrelay/url`. It logs to `$XDG_STATE_HOME/allrelay/remote.log`. Static/template resolution prefers `/usr/share/allrelay`; a source-tree dashboard edit is not the deployed UI until the Debian package is rebuilt/reinstalled.


## Data Flow

### Connect and toggle a stream

```mermaid
sequenceDiagram
    participant UI as Dashboard / Tray
    participant API as Go WebServer
    participant C as ServerController
    participant D as Android daemon

    UI->>API: POST /api/connect or /api/streams/toggle
    API->>C: Connect / ToggleStream
    C->>D: TCP connect to port 5000, then stream id
    D-->>C: 0xAC when ready, then media/control bytes
    C-->>API: connection and stream status
    API-->>UI: HTTP response + WebSocket status update
```

Initial `Connect()` opens only the speaker. Screen, camera and mic are lazy connections opened by their stream ON transitions. Control follows the screen.

The framing, the control messages and the timeouts are in [wifi-protocol.md](wifi-protocol.md).

### Screen and remote control

```mermaid
sequenceDiagram
    participant Dash as Dashboard or tray
    participant Go as ServerController + Hub
    participant Phone as Android daemon
    participant Remote as /remote browser

    Dash->>Go: enable screen
    Go->>Phone: fresh screen connection
    Go->>Phone: fresh control connection (best effort)
    Phone-->>Go: session + SPS/PPS + H.264 frames
    Go-->>Remote: WS JSON metadata + binary H.264
    Remote->>Go: raw control bytes
    Go->>Phone: raw bytes on the control connection
```

Every screen ON closes old screen/control sockets, clears replay cache, and uses a fresh generation. Hub retains current dimensions, up to four configuration frames, and one key frame so a late viewer can request `screen_init`.

### Microphone and speaker

```mermaid
flowchart LR
    PhoneMic[Android physical microphone] -->|Opus| MicDecode[runMicCapture]
    MicDecode -->|PCM via pacat| MicVirtual[AllRelay Phone Mic source]

    Desktop[Default Pulse monitor] --> FF[FFmpeg PCM capture]
    FF --> Opus[Go Opus encoder]
    Opus -->|nothing while the PC is silent| PhoneSpeaker[Android AudioTrack]
```

## Conventions

- Go calls the microphone stream `mic`.
- All Android-to-Ubuntu media frames use the `internal/protocol` 16-byte big-endian header. Session frames use a different final-eight-byte width/height layout.
- Control bytes are a raw binary protocol, not JSON.
- Stream state transitions are serialized by `ServerController.mu`; blocking cancellation waits happen after releasing that mutex.
- On the PC, screen, camera, and microphone intentionally have no idle read deadline. Static screens and delayed encoders are valid; TCP close is the OFF/unblock mechanism.
- The phone closes a connection after 10 seconds without an answer from the PC (keepalive and send timeouts in `Server.java`), so a PC which disappeared does not block a stream.
- Go tests are under `allrelay-server/internal/**`; daemon unit tests are under `daemon/src/test/**`; Android app tests are under `android/app/src/test/**`.

## Gotchas

1. **Handshake and stream ID are coupled contracts.** Update Android `Server`/`WifiStreamer`/`StreamId`, Go `transport`/`protocol`/controller, UI status, tests, and docs together.
2. **Mic remains the only phone-to-PC audio input.** It uses `StreamMic`; Android playback audio is not streamed independently.
3. **Each stream is independent.** They share a port, but the daemon serves one client at a time per stream, each on its own thread, forever; a failing stream never stops the others.
4. **The Hub has two outbound WebSocket paths.** Text status/events and binary H.264 run on independent pumps; preserve write serialization and frame-drop behavior for slow viewers.
5. **Some Linux packages are present but unwired.** `internal/bitrate`, `heartbeat`, `reconnect`, `control`, and `input` are not reached from the production entrypoint. Do not document them as active behavior without wiring them.
6. **The Android phone control API on 5008 and Android Wi-Fi media listeners have no source-observed authentication.** Keep them on trusted local networks.
7. **The Android daemon ships only in the APK.** Run `scripts/build-apk.sh`, then install the APK and restart the daemon from the app; remove any older AllRelay Magisk module before rebooting.
8. **Do not edit `deb/usr/share/allrelay` as source.** `build-deb.sh` overwrites it from `allrelay-server/internal/web`.

## Navigation Guide

| Goal | Start here | Complete change surface | Verify |
|---|---|---|---|
| Change screen quality | `RootDaemonManager.kt`, `Options.java`, `WifiSurfaceEncoder.java` | APK artifact | Android server test, APK build, real screen viewer |
| Change browser rendering/control | `internal/web/static/app.js` | Hub framing/replay, remote template/style, touch coordinate mapping | real `/remote`, keyboard/touch/rotation/popup cases |
| Change stream lifecycle | `internal/web/controller.go` | transport socket ownership, Hub, Android daemon behavior, UI error state | repeated ON/OFF/reconnect/disconnect |
| Change microphone | `Server.java`, `AudioDirectCapture.java`, Go `runMicCapture`, `audio/mic_output.go` | UI labels, virtual source, docs and deployment artifacts | daemon log, PipeWire/Pulse source, calling-app input |
| Change camera | Android `CameraCapture`, Go `runCameraCapture`, `video/*` | V4L2 setup and UI status | `/dev/video10` plus real consuming app |
| Change speaker | `runSpeakerCapture`, `audio/pipeline.go`, Android `AudioReversePlayback` | framing, silence and cancellation queue | audio reaches phone without stale backlog |
| Change protocol/port | `StreamId`, `Server`, `WifiStreamer` | Go `protocol`, `transport`, controller, tests, client seams | packet + connection tests and live cross-device stream |
| Change discovery | Android `startUdpResponder`, Go `discovery/scanner.go` | dashboard/tray scan API | default route, VPN/Docker, manual IP fallback |
| Change dashboard API | `internal/web/server.go` | Hub events, `app.js`, tray parsing | HTTP response, WebSocket, tray refresh |
| Change deployment | `scripts/build-apk.sh`, `scripts/build-deb.sh`, `deb/` | APK/desktop artifact consumer and service restart | installed artifact, not source checkout |

## Verification Commands

```bash
(cd allrelay-server && go test ./...)
(cd daemon && ./gradlew testDebugUnitTest)
./scripts/build-apk.sh
(cd android && ./gradlew :app:testDebugUnitTest)   # needs the daemon built by build-apk.sh
```

Set `JAVA_HOME` (JDK 21) and `ANDROID_HOME` first.

These validate source-level contracts only. A connected-phone smoke test is still required for Android capture permissions, Wi-Fi lifecycle, PipeWire/V4L2 routing, WebCodecs rendering, and Discord behavior.
