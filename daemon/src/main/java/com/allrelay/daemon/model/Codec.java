/*
 * Copyright (C) 2018 Genymobile
 * Copyright (C) 2018-2026 Romain Vimont
 *
 * This file comes from scrcpy 5.2 <https://github.com/Genymobile/scrcpy>, and has been modified for AllRelay.
 * Licensed under the Apache License, Version 2.0 (see daemon/LICENSE).
 */
package com.allrelay.daemon.model;

import android.media.MediaFormat;

public enum Codec {
    H264(0x68_32_36_34, MediaFormat.MIMETYPE_VIDEO_AVC),
    OPUS(0x6f_70_75_73, MediaFormat.MIMETYPE_AUDIO_OPUS);

    private final int id; // 4-byte ASCII representation of the name
    private final String mimeType;

    Codec(int id, String mimeType) {
        this.id = id;
        this.mimeType = mimeType;
    }

    public int getId() {
        return id;
    }

    public String getMimeType() {
        return mimeType;
    }
}
