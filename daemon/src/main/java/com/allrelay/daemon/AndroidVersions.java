/*
 * Copyright (C) 2018 Genymobile
 * Copyright (C) 2018-2026 Romain Vimont
 *
 * This file comes from scrcpy 5.2 <https://github.com/Genymobile/scrcpy>, and has been modified for AllRelay.
 * Licensed under the Apache License, Version 2.0 (see daemon/LICENSE).
 */
package com.allrelay.daemon;

import android.os.Build;

/**
 * Android version code constants, done right.
 * <p/>
 * <a href="https://apilevels.com/">API levels</a>
 */
public final class AndroidVersions {

    private AndroidVersions() {
        // not instantiable
    }

    // The oldest supported version is Android 12 (API 31)
    public static final int API_34_ANDROID_14 = Build.VERSION_CODES.UPSIDE_DOWN_CAKE;
}
