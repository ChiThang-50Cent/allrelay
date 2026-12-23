/*
 * Copyright (C) 2018 Genymobile
 * Copyright (C) 2018-2026 Romain Vimont
 *
 * This file comes from scrcpy 5.2 <https://github.com/Genymobile/scrcpy>, and has been modified for AllRelay.
 * Licensed under the Apache License, Version 2.0 (see daemon/LICENSE).
 */
package com.allrelay.daemon.audio;

import android.media.MediaCodec;

import java.nio.ByteBuffer;

public interface AudioCapture {
    void start() throws AudioCaptureException;
    void stop();

    default int getSampleRate() {
        return AudioConfig.SAMPLE_RATE;
    }

    default int getChannelCount() {
        return AudioConfig.CHANNELS;
    }

    default int getMaxReadSize() {
        return AudioConfig.maxReadSize(getChannelCount());
    }

    /**
     * Read a chunk of PCM samples.
     *
     * @param outDirectBuffer The target buffer
     * @param outBufferInfo The info to provide to MediaCodec
     * @return the number of bytes actually read.
     */
    int read(ByteBuffer outDirectBuffer, MediaCodec.BufferInfo outBufferInfo);
}
