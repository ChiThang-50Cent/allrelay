/*
 * Copyright (C) 2018 Genymobile
 * Copyright (C) 2018-2026 Romain Vimont
 *
 * This file comes from scrcpy 5.2 <https://github.com/Genymobile/scrcpy>, and has been modified for AllRelay.
 * Licensed under the Apache License, Version 2.0 (see daemon/LICENSE).
 */
package com.allrelay.daemon.device;

import com.allrelay.daemon.AndroidVersions;
import com.allrelay.daemon.util.Ln;
import com.allrelay.daemon.wrappers.ClipboardManager;
import com.allrelay.daemon.wrappers.DisplayControl;
import com.allrelay.daemon.wrappers.InputManager;
import com.allrelay.daemon.wrappers.ServiceManager;
import com.allrelay.daemon.wrappers.SurfaceControl;

import android.os.Build;
import android.os.IBinder;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;

public final class Device {

    public static final int MAIN_DISPLAY_ID = 0;

    public static final int INJECT_MODE_ASYNC = InputManager.INJECT_INPUT_EVENT_MODE_ASYNC;
    public static final int INJECT_MODE_WAIT_FOR_FINISH = InputManager.INJECT_INPUT_EVENT_MODE_WAIT_FOR_FINISH;

    private Device() {
        // not instantiable
    }

    public static boolean injectEvent(InputEvent inputEvent, int injectMode) {
        return ServiceManager.getInputManager().injectInputEvent(inputEvent, injectMode);
    }

    public static boolean injectKeyEvent(int action, int keyCode, int repeat, int metaState, int injectMode) {
        long now = SystemClock.uptimeMillis();
        KeyEvent event = new KeyEvent(now, now, action, keyCode, repeat, metaState, KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0,
                InputDevice.SOURCE_KEYBOARD);
        return injectEvent(event, injectMode);
    }

    public static boolean pressReleaseKeycode(int keyCode, int injectMode) {
        return injectKeyEvent(KeyEvent.ACTION_DOWN, keyCode, 0, 0, injectMode)
                && injectKeyEvent(KeyEvent.ACTION_UP, keyCode, 0, 0, injectMode);
    }

    public static boolean isScreenOn(int displayId) {
        return ServiceManager.getPowerManager().isScreenOn(displayId);
    }

    public static void keepActive(int displayId) {
        ServiceManager.getPowerManager().userActivity(displayId);
    }

    public static String getClipboardText() {
        ClipboardManager clipboardManager = ServiceManager.getClipboardManager();
        if (clipboardManager == null) {
            return null;
        }
        CharSequence s = clipboardManager.getText();
        if (s == null) {
            return null;
        }
        return s.toString();
    }

    public static boolean setClipboardText(String text) {
        ClipboardManager clipboardManager = ServiceManager.getClipboardManager();
        if (clipboardManager == null) {
            return false;
        }

        String currentClipboard = getClipboardText();
        if (currentClipboard != null && currentClipboard.equals(text)) {
            // The clipboard already contains the requested text.
            // Since pasting text from the computer involves setting the device clipboard, it could be set twice on a copy-paste. This would cause
            // the clipboard listeners to be notified twice, and that would flood the Android keyboard clipboard history. To workaround this
            // problem, do not explicitly set the clipboard text if it already contains the expected content.
            return false;
        }

        return clipboardManager.setText(text);
    }

    /**
     * Change the power of the physical displays, the device stays awake.
     */
    public static boolean setDisplayPower(boolean on) {
        int mode = on ? SurfaceControl.POWER_MODE_NORMAL : SurfaceControl.POWER_MODE_OFF;

        if (Build.VERSION.SDK_INT >= AndroidVersions.API_34_ANDROID_14
                && Build.BRAND.equalsIgnoreCase("honor")
                && SurfaceControl.hasGetBuildInDisplayMethod()) {
            // Workaround for Honor devices with Android 14:
            //  - <https://github.com/Genymobile/scrcpy/issues/4823>
            //  - <https://github.com/Genymobile/scrcpy/issues/4943>
            IBinder d = SurfaceControl.getBuiltInDisplay();
            if (d == null) {
                Ln.e("Could not get built-in display");
                return false;
            }
            return SurfaceControl.setDisplayPowerMode(d, mode);
        }

        // On Android 14, these internal methods have been moved to DisplayControl
        boolean useDisplayControl =
                Build.VERSION.SDK_INT >= AndroidVersions.API_34_ANDROID_14 && !SurfaceControl.hasGetPhysicalDisplayIdsMethod();

        // Change the power mode for all physical displays
        long[] physicalDisplayIds = useDisplayControl ? DisplayControl.getPhysicalDisplayIds() : SurfaceControl.getPhysicalDisplayIds();
        if (physicalDisplayIds == null) {
            Ln.e("Could not get physical display ids");
            return false;
        }

        boolean allOk = true;
        for (long physicalDisplayId : physicalDisplayIds) {
            IBinder binder = useDisplayControl ? DisplayControl.getPhysicalDisplayToken(
                    physicalDisplayId) : SurfaceControl.getPhysicalDisplayToken(physicalDisplayId);
            allOk &= SurfaceControl.setDisplayPowerMode(binder, mode);
        }
        return allOk;
    }

    public static boolean isPhysicallyFolded() {
        return FoldManager.getInstance().isPhysicallyFolded();
    }
}
