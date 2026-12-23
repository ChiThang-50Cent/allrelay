/*
 * Copyright (C) 2018 Genymobile
 * Copyright (C) 2018-2026 Romain Vimont
 *
 * This file comes from scrcpy 5.2 <https://github.com/Genymobile/scrcpy>, and has been modified for AllRelay.
 * Licensed under the Apache License, Version 2.0 (see daemon/LICENSE).
 */
package com.allrelay.daemon;

import com.allrelay.daemon.device.Device;
import com.allrelay.daemon.device.FoldManager;
import com.allrelay.daemon.util.Ln;

import android.os.Looper;
import android.system.ErrnoException;
import android.system.Os;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;

/**
 * Restore the state of the displays when the daemon stops, even if it is killed.
 * <p>
 * This is done by a separate process, which waits for the end of its standard input.
 */
public final class CleanUp {

    // The app always executes the daemon with the absolute path of its jar as the first item in the classpath
    private static final String SERVER_PATH = System.getProperty("java.class.path").split(File.pathSeparator)[0];

    // Sent to the process on every change
    private static final int FLAG_RESTORE_DISPLAY_POWER = 1;
    private static final int FLAG_CANCEL_FOLD_OVERRIDE = 1 << 1;

    private final Process process;
    private int flags;

    private CleanUp(Process process) {
        this.process = process;
    }

    /**
     * @return {@code null} if the process could not be started
     */
    public static CleanUp start() {
        ProcessBuilder builder = new ProcessBuilder("app_process", "/", CleanUp.class.getName());
        builder.environment().put("CLASSPATH", SERVER_PATH);
        try {
            return new CleanUp(builder.start());
        } catch (IOException e) {
            Ln.e("Could not start the clean up process", e);
            return null;
        }
    }

    public void setRestoreDisplayPower(boolean restoreDisplayPower) {
        setFlag(FLAG_RESTORE_DISPLAY_POWER, restoreDisplayPower);
    }

    public void setCancelFoldOverride(boolean cancelFoldOverride) {
        setFlag(FLAG_CANCEL_FOLD_OVERRIDE, cancelFoldOverride);
    }

    private synchronized void setFlag(int flag, boolean enabled) {
        flags = enabled ? flags | flag : flags & ~flag;
        OutputStream out = process.getOutputStream();
        try {
            out.write(flags);
            out.flush();
        } catch (IOException e) {
            Ln.e("Clean up I/O exception", e);
        }
    }

    private static void unlinkSelf() {
        try {
            new File(SERVER_PATH).delete();
        } catch (Exception e) {
            Ln.e("Could not unlink server", e);
        }
    }

    @SuppressWarnings("deprecation")
    private static void prepareMainLooper() {
        Looper.prepareMainLooper();
    }

    public static void main(String... args) {
        try {
            // Start a new session to avoid being terminated along with the server process on some devices
            Os.setsid();
        } catch (ErrnoException e) {
            Ln.e("setsid() failed", e);
        }
        unlinkSelf();

        // Needed for workarounds
        prepareMainLooper();
        Workarounds.apply();

        int flags = 0;

        try {
            // Wait for the server to die
            int msg;
            while ((msg = System.in.read()) != -1) {
                flags = msg;
            }
        } catch (IOException e) {
            // Expected when the server is dead
        }

        Ln.i("Cleaning up");

        if ((flags & FLAG_CANCEL_FOLD_OVERRIDE) != 0) {
            Ln.i("Cancelling fold override");
            try {
                FoldManager.getInstance().cancelOrphanOverride();
            } catch (Exception e) {
                Ln.e("Could not cancel fold override", e);
            }
        }

        if ((flags & FLAG_RESTORE_DISPLAY_POWER) != 0 && Device.isScreenOn(Device.MAIN_DISPLAY_ID)) {
            if (!Device.isPhysicallyFolded()) {
                Ln.i("Restoring display power");
                Device.setDisplayPower(true);
            } else {
                Ln.i("Device is physically folded; skipping display power restore");
            }
        }

        System.exit(0);
    }
}
