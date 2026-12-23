/*
 * Copyright (C) 2018 Genymobile
 * Copyright (C) 2018-2026 Romain Vimont
 *
 * This file comes from scrcpy 5.2 <https://github.com/Genymobile/scrcpy>, and has been modified for AllRelay.
 * Licensed under the Apache License, Version 2.0 (see daemon/LICENSE).
 */
package com.allrelay.daemon.wrappers;

import com.allrelay.daemon.util.Ln;

import android.os.IInterface;
import android.view.IDisplayWindowListener;

public final class WindowManager {

    private final IInterface manager;

    static WindowManager create() {
        IInterface manager = ServiceManager.getService("window", "android.view.IWindowManager");
        return new WindowManager(manager);
    }

    private WindowManager(IInterface manager) {
        this.manager = manager;
    }

    public boolean isKeyguardLocked() {
        try {
            return (boolean) manager.getClass().getMethod("isKeyguardLocked").invoke(manager);
        } catch (Exception e) {
            Ln.e("Could not check if the phone is locked", e);
            return false;
        }
    }

    public int[] registerDisplayWindowListener(IDisplayWindowListener listener) {
        try {
            return (int[]) manager.getClass().getMethod("registerDisplayWindowListener", IDisplayWindowListener.class).invoke(manager, listener);
        } catch (Exception e) {
            Ln.e("Could not register display window listener", e);
        }
        return null;
    }

    public void unregisterDisplayWindowListener(IDisplayWindowListener listener) {
        try {
            manager.getClass().getMethod("unregisterDisplayWindowListener", IDisplayWindowListener.class).invoke(manager, listener);
        } catch (Exception e) {
            Ln.e("Could not unregister display window listener", e);
        }
    }
}
