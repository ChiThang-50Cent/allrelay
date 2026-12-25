# Changelog

## 2026-12-25 — v0.2.28

### Fixed
- After the PC restarts, a phone which was not used for a while is found by the first search in most cases, instead of after up to a minute. A search takes up to 15 seconds when no phone replies.
- A search no longer skips some phones of the network. About one phone in eight could be skipped, even when it was awake.

### Packaging
- Debian and Android versions advanced to `0.2.28` with Android `versionCode` 13.

## 2026-12-23 — v0.2.27

**Update both the Ubuntu package and the Android app, then restart AllRelay on the phone.** This version cannot connect to the previous ones.

### Changed
- The phone uses a single port, 5000 (TCP and UDP), instead of six. Port 5008 is still used for wireless ADB. The camera, the microphone, the speaker and the screen still have separate connections, so they do not slow each other down.
- When a stream is not allowed in the settings of the phone, the error is displayed at once instead of after several seconds. The dashboard also tells when the app on the phone is too old.
- While no phone is connected, the tray asks the phones it already found whether they are still there, and only searches the whole network if none of them replies. **Scan now** always searches the whole network.
- When the PC plays nothing for a few seconds, the phone stops playing and lets its Wi-Fi sleep until the next sound, instead of using its battery all the time it is connected.
- Sending the PC audio to the phone uses less CPU.
- The log is no longer filled by speaker statistics, so it goes back further.

### Fixed
- Turning on wireless ADB from the dashboard no longer fails when it was turned off or expired shortly before.
- Turning wireless ADB on or off no longer fails when the phone takes more than 10 seconds to restart it.
- The camera picture is no longer about one second late on the PC, and it appears faster when the camera is turned on.

### Packaging
- Debian and Android versions advanced to `0.2.27` with Android `versionCode` 12.

## 2026-12-23 — v0.2.26

### Changed
- The phone daemon is now part of AllRelay instead of a separate scrcpy project. It is smaller, and its code from scrcpy is updated from 4.0 to 5.2. The notice and license of scrcpy are included in the Android app.
- The screen is captured at its full size even if the phone reports a lower video encoder limit. The limit only applies if the encoder fails.

### Fixed
- Vietnamese characters and emojis typed on the PC are no longer lost for the rest of the session after typing on the lock screen.
- Vietnamese characters and emojis typed on the PC are no longer lost when Android selects the previous keyboard back just after AllRelay selected its own.
- Restarting or stopping AllRelay while the screen of a folded phone is displayed no longer leaves the phone in its unfolded state.
- Closing the screen of a folded phone and opening it again immediately no longer fails or displays the wrong screen.
- If the PC disappears without closing the connection, for example when it loses the Wi-Fi, the phone closes all the streams after 10 to 20 seconds. They can then be opened again, instead of staying blocked for minutes, or until AllRelay is restarted for the speaker and the control.
- The camera stream no longer hangs if the camera is disconnected while it is opening.
- Closing a video stream no longer restarts the encoder several times before stopping.

### Packaging
- Debian and Android versions advanced to `0.2.26` with Android `versionCode` 11.

## 2026-12-23 — v0.2.25

### Changed
- Text typed on the PC is inserted by a keyboard included in the Android app instead of being pasted, so it no longer goes through the phone clipboard or its history. It is selected when you start typing in the remote window, and the previous keyboard comes back when the window is closed.

### Fixed
- Characters typed with Shift at the beginning of a word, such as `(`, `@` or `?`, are no longer lost when an input method is enabled on the PC.
- Holding Shift with the arrow keys selects text right after typing a word.

### Packaging
- Debian and Android versions advanced to `0.2.25` with Android `versionCode` 10.

## 2026-12-23 — v0.2.24

### Fixed
- Text typed with an input method appears on the phone at each key, instead of only when the word is finished with a space.
- Tapping the phone in the middle of a word no longer types this word again.

### Packaging
- Debian and Android versions advanced to `0.2.24` with Android `versionCode` 9.

## 2026-12-23 — v0.2.23

### Added
- The dashboard tells when the phone stops responding, and offers to connect again. It recovers by itself if the phone comes back.
- The phone is listed with its own name instead of "AllRelay".
- The Android app remembers whether the PC may use the camera and the microphone.
- The dashboard and the Android app follow the light or dark theme of the system.

### Changed
- New dashboard: one page with the phone and large camera, microphone and speaker buttons. Connecting, wireless ADB and stream details only appear when needed, and phones are searched automatically.
- New Android app: a single button turns AllRelay on or off. The camera, microphone, wireless ADB, restart and log are in its settings.
- The dashboard no longer loads its font from the Internet.

### Removed
- "Enable All" and "Disable All" in the dashboard, and the screen and speaker switches in the Android app.

### Packaging
- Debian and Android versions advanced to `0.2.23` with Android `versionCode` 8.

## 2026-12-23 — v0.2.22

### Fixed
- PC audio on the phone speaker is no longer delayed by most of a second. A delay added by a network stall is now removed within a few seconds instead of staying until the speaker is restarted.

### Packaging
- Debian and Android versions advanced to `0.2.22` with Android `versionCode` 7.

## 2026-12-22 — v0.2.21

### Fixed
- The phone display is turned back on if the daemon is killed while it was off.
- Using the phone microphone together with the phone speaker enables the communication audio mode again.
- Wireless ADB reconnects by itself after a connection loss or an expired lease. It stays off when it is disconnected from the dashboard or turned off on the phone.
- Updating the Android app no longer requires opening it again before the dashboard can control wireless ADB.
- The speaker no longer logs a warning every second for delays of 1 or 2 ms.

### Packaging
- Debian and Android versions advanced to `0.2.21` with Android `versionCode` 6.

## 2026-12-22 — v0.2.20

### Added
- Type on the phone with a PC input method (Vietnamese, emoji, accents). Text the phone keyboard map cannot express is pasted, then the phone clipboard is restored.
- Text copied on the phone reaches the PC clipboard while the remote window is open.
- Mouse wheel scrolling, multi-touch, right click for Back and middle click for Home in the remote window.
- The remote window shows the decoding time next to the frame rate.

### Changed
- The phone keeps Wi-Fi out of power-save while a stream is running, and leaves it when all streams stop.
- The browser decodes each screen frame immediately instead of holding it until the next one.

### Fixed
- Ctrl+V in the remote window pastes the current PC clipboard instead of the last text synchronized to the phone.
- Pasting a long text no longer freezes the remote window.
- A viewer that misses a screen frame, joins late or hits a decoder error requests a key frame instead of showing corruption for up to 10 seconds.
- The control connection reopens by itself if it drops during a screen session.
- Keys and touches are released when the remote window loses focus, and a drag continues outside the window.

### Packaging
- Debian and Android versions advanced to `0.2.20` with Android `versionCode` 5.

## 2026-10-15 — v0.2.19

### Changed
- Screen startup now checks the physical fold state, dynamically requests a supported opened state only when needed, and keeps physical panels off while mirroring the main display.
- Fold overrides belong to the video session and are released on stop or failure; external overrides are preserved, conflicting requests reject startup, and display restoration is suppressed while the phone remains folded.

### Fixed
- Starting Screen from a sleeping phone wakes the logical display on both folded and unfolded paths without requiring a separate manual wake action.

### Packaging
- Debian and Android versions advanced to `0.2.19` with Android `versionCode` 4.

## 2026-10-12

### Fixed
- Failed phone connections and stream starts return errors instead of reporting requested state as success; status and metrics use the controller's current state.
- Disconnect, stream OFF, and superseding ON requests cancel pending handshakes; OFF also cancels stalled reads. Stream dials no longer hold the controller lock, and worker cleanup is scoped to its connection and generation.
- Speaker capture shutdown is idempotent, keeps the stdout pipe immutable, and gives one goroutine ownership of subprocess `Wait`.
- WebSocket teardown removes disconnected/overflowed clients, closes their sockets, and stops the hub on server shutdown without closing producer-facing queues.
- Mismatched or malformed browser Origins are rejected for WebSockets and mismatched Origins for mutating APIs. Disconnect requires POST.
- Listener and dynamic-URL publication failures exit nonzero; the dashboard listener defaults to loopback.
- Android stream workers stop/join their own processors rather than quitting the shared main looper, and close accepted sockets during teardown.
- Screen popups survive inactive statuses while ON is pending; decoder bootstrap waits for an active screen session. Popup reload/navigation still does not stop mirroring; actual popup closure stops only Screen.
- Dashboard connection actions use one handler, preserve connected phone identity/IP, disable unavailable or pending actions, expose accessible stream names, retain API error details, and label latency as estimated.

### Changed
- Android camera capture now matches the 640×480 output profile at 15 FPS with a 3 Mbps encoder target, independently of the 16 Mbps screen target.
- Single-file log trimming retains approximately 75% of the configured ceiling, leaving append headroom while preserving newest line boundaries and oversized-record tails.

### Packaging
- Debian and Android versions advanced to `0.2.18`; Debian archives use root ownership.
- Documented Go/libopus and JDK/Android SDK source-build prerequisites.

## 2026-08-30

### Fixed
- Remote screen power now follows the scrcpy lifecycle: the host turns the phone display off only after the active video session and control route are ready, and restores it before that route is closed.
- Screen/control reconnects are generation-scoped so stale sessions cannot forward input, emit stale decoder metadata, or close a newer control socket.
- Remote popup navigation or page lifecycle events no longer stop screen mirroring; the dashboard stops it only after observing that popup has actually closed.

### Packaging
- Debian package version advanced to `0.2.17`.

## 2026-08-28

### Added
- `scripts/build-apk.sh` builds the Android server, bundles it into the debug APK, and emits `bin/allrelay-app-debug.apk`.

### Changed
- Android daemon lifecycle is APK-only: the app is the sole server source and Start/Restart control surface. After reboot, open the app and tap **Start**.
- Removed the Magisk module/runtime, boot daemon, packaging flow, and raw-server fallback paths.
- Desktop Debian packaging now builds desktop components only.
- Wireless ADB now renews its lease only while the desktop sees the device connected; cached phone status avoids periodic root polling.

### Fixed
- Phone speaker playback now configures Android Opus `MediaCodec` with `OpusHead` as `csd-0` and native-order delay/preroll CSD buffers; decoded PCM reaches the Android output mixer.
- Speaker stale-packet timing now starts with the first audio packet, preventing cold decoder startup from dropping an entire stream.
- APK-generated daemon scripts now emit valid shell command substitution when clearing stale stream ports.
- ADB key authorization now validates, deduplicates, and atomically replaces `adb_keys`; legacy active leases survive app upgrade.
- Phone UI ADB actions and the dashboard lease monitor now synchronize state across reconnects without stale monitor updates.

### Packaging
- Verified APK-only build, Android unit tests, installed APK daemon lifecycle, active listeners, and the absence of the legacy Magisk module.

## 2026-07-20

### Added
- Ubuntu App Grid launcher for **AllRelay**. It starts the server and tray controls without opening the dashboard.
- GTK/Ayatana tray controls with automatic phone discovery, connection controls, stream toggles, and a link to detailed web settings.
- A dedicated `allrelay-tray.service`, installed and enabled with the existing user service.
- Route-aware, subnet-aware phone discovery that uses the active network interface and retransmits UDP queries to handle Wi-Fi packet loss.

### Changed
- Both backend and tray are now on-demand: neither starts at boot/login, while the App Grid launcher or `allrelay tray` starts them together. Package upgrades disable and stop any prior auto-started services.
- The tray **Screen** action opens the existing remote viewer in the default browser before enabling the stream.
- App icon now uses a dark tile, blue circle, and centered phone glyph.
- Camera and microphone connections are opened only when enabled; speaker starts by default after connecting.
- Android camera mode uses a conservative 1280×720 / 15 FPS profile for stability without reducing screen mirroring quality.
- Debian package version advanced to `0.2.15` and declares the tray and URL-launcher dependencies.

### Fixed
- A remote viewer that opens after Screen has started now receives the current screen session, H.264 codec configuration, and a key frame required to decode.
- Decoder bootstrap occurs once per WebSocket connection instead of on periodic stream metrics, preventing repeated decoder resets.
- WebSocket control forwarding and client cleanup are synchronized to avoid concurrent access races.
- Discovery no longer binds the phone beacon port locally, returns actionable scan failures, and ignores malformed/unrelated UDP replies.
- Camera capture no longer shuts down healthy streams after a short idle period.
- V4L2 unlocks, configures, verifies, then relocks YUYV output so the virtual camera recovers after a module/kernel reload.
- Tray leaves Screen disabled when the system browser cannot be launched.
- Tray now follows dashboard connection behavior: it waits for slow phone connections, retries discovery up to three times, avoids transient offline state while an action is pending, and supports direct IPv4 connection.

### Cleanup
- Fixed the multi-stream integration test's data race and listener leak.
- Ignored generated Debian application/icon install paths; tracked source assets remain under `assets/`.
- Updated README build, install, release-artifact, and on-demand tray/backend instructions.

### Packaging
- Rebuilt and verified `allrelay_0.2.15_amd64.deb`, including launcher, icon, tray script, and user service.

## 2026-06-20

### Added
- **Wireless ADB one-click** from dashboard: backend exposes `POST /api/adb/connect`, `POST /api/adb/disconnect`, and `GET /api/adb/status` endpoints that drive phone-side ADB-over-TCP via the app control bridge.
- Phone app now runs a foreground service on port `5008` with HTTP control endpoints: `/health`, `/adb/status`, `/adb/enable`, `/adb/disable`, `/adb/authorize`.
- Phone app UI (ToggleActivity) now shows a **Wireless ADB** block with Enable / Disable / Refresh buttons and live status.
- Dashboard Wireless ADB section shows a colored indicator dot: 🟢 connected, 🟡 unauthorized, 🔴 disconnected/listening but no host, ⚪ idle.
- Host key auto-authorize: handles the spec failure mode where `adb connect` returns `unauthorized` by sending the local `~/.android/adbkey.pub` to the phone via `/adb/authorize` and retrying the connection.

### Changed
- ADB auto-off now checks **host connection health** every 30 seconds instead of using a fixed 15-minute countdown. ADB TCP stays alive as long as at least one host remains connected; it only disables after 15 minutes of idle (no established host connections).
- Backend `callPhoneADB` timeout increased from 3s to 10s to accommodate the phone-side `adbd` startup delay.
- Backend preflights the host `adb` binary and reports a clear error if it is missing, per the spec failure mode.
- Dashboard `apiCall()` now parses the server error response body and surfaces the actual message instead of a generic HTTP status error.
- Dashboard `updateConnectionStatus()` now safely handles a missing `phone` field and refreshes ADB state without requiring a connection change event.
- Speaker (PC → phone) latency reduced by capturing raw PCM with ffmpeg, encoding to Opus in Go via libopus, and sending raw Opus packets (no Ogg container). Frame size reduced from 10 ms to 5 ms, AudioTrack buffer lowered to `minBufferSize`, speaker TCP write buffer set to 8 KiB, and playback thread set to `THREAD_PRIORITY_URGENT_AUDIO`.

### Fixed
- Android lint: added `<uses-feature android:required="false">` for camera hardware so the app no longer implies a required camera.
- Android lint: removed obsolete `Build.VERSION.SDK_INT` check in `createNotificationChannel()` (`minSdk` is already 31).

### Cleanup
- Removed verbose `console.log` debug output from dashboard frontend.
- Removed verbose `Log.d` debug output from Android `RootDaemonManager`; kept `Log.e` error logging.

### Packaging
- Rebuilt and verified Ubuntu `.deb`, Android debug APK with control service + Wireless ADB UI.

## 2026-06-19

### Added
- Debian package now ships an `allrelay` helper command that opens the active Web UI URL without requiring users to know the current port.

### Changed
- User systemd service now binds the Web UI on a dynamic local port and writes the active URL to a runtime file for discovery by the helper command.

### Fixed
- Remote screen popup no longer steals focus on repeated status updates, so minimizing the popup now stays minimized.
- Remote screen mode now issues explicit display power off/on requests at screen start/stop and remote wake/restore boundaries.
- Android daemon launch now follows scrcpy-style remote power semantics with `power_on=false` and `keep_active=true` to avoid unintended wake-ups while keeping the device awake during remote screen sessions.
- Remote keyboard input now supports Shift-modified uppercase entry, common punctuation keys, printable text injection, richer Android modifier meta-state handling closer to scrcpy behavior, and the missing Android left/right Alt meta constants used by those modifier paths.
- Remote clipboard flow is now streamlined around browser-native paste behavior: local clipboard polling and `Ctrl+V`/paste events can push text from PC to Android without any dedicated clipboard UI.
- Remote screen rendering now uses DPR-aware canvas backing-store sizing, explicit contain-fit draw math, and corrected frame-relative pointer mapping for sharper enlarged output closer to scrcpy behavior.
- Remote logging now writes both server-side and selected browser-side remote diagnostics into a single append-only sliding-window log file, which keeps the newest ~10 MiB of entries in place for easier debugging.

### Known limitations
- Android → PC clipboard autosync remains deferred because browser clipboard write restrictions make reliable background sync difficult in the current Web UI architecture.

### Packaging
- Rebuilt and verified updated Ubuntu package, Android debug APK, and Magisk module artifacts for the Web UI helper, popup, screen power, keyboard compatibility, clipboard cleanup, sharper remote screen rendering, and single-file remote logging changes.
