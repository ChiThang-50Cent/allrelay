# AllRelay — Usage Guide

## Build artifacts

### Ubuntu package

```bash
./scripts/build-deb.sh
```

Output:
- `bin/allrelay_<version>_amd64.deb`

### Android APK

Use a full JDK 21 and set `JAVA_HOME` and `ANDROID_HOME` to the installed JDK and Android SDK. The backend source build requires Go 1.24+, `pkg-config`, and `libopus-dev`.

```bash
./scripts/build-apk.sh
```

Output:
- `bin/allrelay-app-debug.apk`

---

## Android (Phone)

Install `bin/allrelay-app-debug.apk`, open it, and tap the power button to start or stop the daemon.
If an older AllRelay Magisk module is installed, remove it in **Magisk → Modules** and reboot before using the APK. This removes the former boot-time daemon; after reboot, open the APK and tap the power button.

The settings of the app contain:

- **Camera**, **Microphone** — whether the PC may use them. A change restarts the daemon.
- **Wireless ADB** — turns ADB over Wi-Fi on or off
- **Restart AllRelay**, **View log**

The app uses root access to start, stop and check the daemon, to show its log, and to change wireless ADB. The daemon itself runs as the `shell` user. After reboot, open the app and tap the power button again; the daemon does not auto-start.

After an update of the APK, tap **Restart AllRelay**: the running daemon is still the old one until then.

---

## Ubuntu (PC)

### Install the package

```bash
sudo apt install v4l-utils   # needed by the camera
sudo dpkg -i bin/allrelay_<version>_amd64.deb
allrelay tray
```

### Check the service

```bash
allrelay status
allrelay logs      # follows ~/.local/state/allrelay/remote.log
allrelay restart
```

### Open the dashboard

```bash
allrelay open
allrelay url
```

The dashboard binds to `127.0.0.1` on an automatically selected port. Use the URL printed by `allrelay url`; neither user service auto-starts at login.

### Typical flow

1. Click **Connect** next to the phone. The dashboard searches the network automatically; if the phone is not listed, enter its IP address.
2. Turn streams on or off independently:
   - **Open screen** → opens the remote popup
   - **Camera** → exposes the phone camera on Linux via `v4l2loopback`
   - **Microphone** → exposes the phone mic as a Linux audio input
   - **Speaker** → plays PC audio on the phone

Click the phone name to disconnect or to choose another phone. Wireless ADB, the phone address and the stream bitrates are in the settings (top right).

If the phone stops responding for about 10 seconds, the dashboard says so and offers to connect again. The streams stop if the Wi-Fi is interrupted for more than about 10 seconds: turn them on again.

Stream controls are unavailable until a phone connection succeeds. Failed starts leave the stream inactive and report the error.

### Remote window

Screen ON keeps the popup open while the stream starts. Refreshing or navigating the popup does not stop mirroring; closing it stops only Screen while other streams continue. A remote window opened from the tray is an ordinary browser window: closing it does not stop Screen, so turn it off in the tray.

| On the PC | On the phone |
|---|---|
| Click, drag, touch screen | Touch, with several fingers |
| Wheel | Scroll |
| Right click | Back |
| Middle click | Home |
| Typing | Inserted in the focused text field, including with an input method such as Unikey |
| Ctrl+V or Shift+Insert | Pastes the clipboard of the PC |

Text copied on the phone goes to the clipboard of the PC, once the remote window has the focus.

The text goes through a keyboard included in the Android app, **AllRelay (typing from PC)**. It is selected when you start typing, and your own keyboard is selected back when the remote window is closed. On the lock screen, Android does not start it: the first key takes about 3 seconds and only basic characters can be typed there.

### Folded phones

Screen checks the phone's physical fold state at the start of each session. On a folded phone, the Android daemon requests a firmware-supported fully opened state so it can capture the main display; on an unfolded or non-foldable phone, it does not request a fold override. During an active Screen session, Android stays awake for remote interaction while the physical display panels stay off.

On the tested Galaxy Z Flip3, waking a sleeping phone briefly unblanked the panel driver before Screen reasserted OFF. Startup sampling caught one non-OFF sample at roughly 100 ms intervals, with both brightness readings remaining zero. Screen does not guarantee zero transient unblank during wake; a remote recording cannot establish whether the physical panel emitted light.

Stopping Screen releases only the fold override owned by that video session and returns display handling to the phone's normal fold and sleep policies. This does not force the inner panel on while the phone is folded: the cover display and ordinary power-button behavior remain under Android's control. On an open phone, normal display restoration and sleep timeout apply. The override is also released if the daemon is restarted or killed. An existing opened-state override can be used without taking ownership, while a conflicting external override prevents startup. For setup failures, inspect the Android app's daemon log for the detailed fold/display error.

Fold-state preparation runs on the phone; normal Screen use does not require ADB or a desktop scrcpy installation.

### Wireless ADB

Turn it on in the settings of the dashboard or of the Android app. The dashboard also authorizes this PC on the phone and runs `adb connect`; this requires `adb` on the PC.

When the dashboard turned it on, the phone turns it off 15 minutes after it lost the PC. As long as the dashboard is connected to the phone, it restores a lost ADB connection, unless you turned wireless ADB off on the phone.

### Camera tips for Meet / Zoom / Chrome

1. Start the **Camera** stream first
2. Then open the meeting app/page
3. Select the AllRelay virtual camera

The Android camera profile is 640×480 at 15 FPS with a 3 Mbps encoder target, including when screen mirroring is enabled.

---

## Files

| File | Purpose |
|------|---------|
| `bin/allrelay_<version>_amd64.deb` | Ubuntu package |
| `bin/allrelay-app-debug.apk` | Android APK with the bundled daemon |
| `~/.local/state/allrelay/remote.log` | Log on the PC |
| `/data/local/tmp/allrelay-unified.log` | Log of the daemon on the phone, also in the settings of the app |
