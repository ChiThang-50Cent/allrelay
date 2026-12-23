#!/bin/bash
# Build the AllRelay debug APK with its bundled daemon.
set -e

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
BIN_DIR="$ROOT/bin"
DAEMON_ARTIFACT="$ROOT/daemon/build/outputs/apk/release/daemon-release-unsigned.apk"
APK_SOURCE="$ROOT/android/app/build/outputs/apk/debug/app-debug.apk"
APK_DESTINATION="$BIN_DIR/allrelay-app-debug.apk"

mkdir -p "$BIN_DIR"
rm -f "$DAEMON_ARTIFACT" "$APK_DESTINATION"

echo "=== [1/2] Build daemon ==="
(
    cd "$ROOT/daemon"
    ./gradlew assembleRelease
)

if [ ! -f "$DAEMON_ARTIFACT" ]; then
    echo "ERROR: Daemon artifact was not produced" >&2
    exit 1
fi

echo "=== [2/2] Build debug APK ==="
(
    cd "$ROOT/android"
    ./gradlew :app:assembleDebug
)
cp "$APK_SOURCE" "$APK_DESTINATION"

echo "APK: $APK_DESTINATION"
