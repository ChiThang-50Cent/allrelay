package com.genymobile.scrcpy.device;

import com.genymobile.scrcpy.util.Ln;

import android.system.Os;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/**
 * Keep the Wi-Fi radio out of power-save while at least one stream is running.
 * <p>
 * Power-save delays each packet by tens to hundreds of milliseconds. A WifiLock acquired from the shell UID is never activated by the system, and the
 * equivalent shell command requires root, which the daemon drops on startup. So a small helper, started while still root, executes the command.
 */
public final class WifiLowLatency {

    // On EOF (the daemon was stopped or killed), always leave the low-latency mode
    private static final String HELPER_SCRIPT = "while read -r state; do cmd wifi force-low-latency-mode \"$state\"; done; "
            + "cmd wifi force-low-latency-mode disabled";

    private static OutputStream helperInput;
    private static int streams;

    private WifiLowLatency() {
        // not instantiable
    }

    /**
     * Must be called before the root privileges are dropped.
     */
    public static synchronized void startHelper() {
        if (Os.getuid() != 0) {
            Ln.w("Not started as root, Wi-Fi low-latency mode unavailable");
            return;
        }
        try {
            helperInput = new ProcessBuilder("/system/bin/sh", "-c", HELPER_SCRIPT)
                    .redirectOutput(new File("/dev/null"))
                    .redirectErrorStream(true)
                    .start()
                    .getOutputStream();
        } catch (IOException e) {
            Ln.w("Could not start Wi-Fi low-latency helper", e);
        }
    }

    public static synchronized void acquire() {
        if (++streams == 1) {
            send("enabled");
        }
    }

    public static synchronized void release() {
        if (--streams == 0) {
            send("disabled");
        }
    }

    private static void send(String state) {
        if (helperInput == null) {
            return;
        }
        try {
            helperInput.write((state + "\n").getBytes(StandardCharsets.US_ASCII));
            helperInput.flush();
            Ln.i("Wi-Fi low-latency mode " + state);
        } catch (IOException e) {
            Ln.w("Wi-Fi low-latency helper failed", e);
            helperInput = null;
        }
    }
}
