/*
 * Copyright (C) 2018 Genymobile
 * Copyright (C) 2018-2026 Romain Vimont
 *
 * This file comes from scrcpy 5.2 <https://github.com/Genymobile/scrcpy>, and has been modified for AllRelay.
 * Licensed under the Apache License, Version 2.0 (see daemon/LICENSE).
 */
package com.allrelay.daemon.video;

import android.media.MediaCodec;
import android.os.Bundle;

public class CaptureControl {

    public static final int RESET_REASON_TERMINATED = 1;
    public static final int RESET_REASON_DISPLAY_PROPERTIES_CHANGED = 1 << 1;
    public static final int RESET_REASON_CLIENT_RESET = 1 << 2;

    private int reset = 0;

    // Current instance of MediaCodec to "interrupt" on reset
    private MediaCodec runningMediaCodec;

    private long keyFrameCount;

    public synchronized boolean isResetRequested() {
        return reset != 0;
    }

    public synchronized int consumeReset() {
        int value = reset;
        reset = 0;
        return value;
    }

    public synchronized void reset(int reason) {
        assert reason != 0;
        reset |= reason;
        if (runningMediaCodec != null) {
            try {
                runningMediaCodec.signalEndOfInputStream();
            } catch (IllegalStateException e) {
                // ignore
            }
        }
    }

    /**
     * Ask the encoder for a key frame without restarting it.
     *
     * @return a token for {@link #resetIfNoKeyFrameSince(long)}
     */
    public synchronized long requestKeyFrame() {
        if (runningMediaCodec != null) {
            Bundle params = new Bundle();
            params.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
            try {
                runningMediaCodec.setParameters(params);
            } catch (IllegalStateException e) {
                // ignore
            }
        }
        return keyFrameCount;
    }

    /**
     * A static screen gives the encoder no input to turn into a key frame, so restart the capture if the request had no effect.
     */
    public synchronized void resetIfNoKeyFrameSince(long token) {
        if (keyFrameCount == token) {
            reset(RESET_REASON_CLIENT_RESET);
        }
    }

    public synchronized void onKeyFrame() {
        ++keyFrameCount;
    }

    public synchronized void setRunningMediaCodec(MediaCodec runningMediaCodec) {
        this.runningMediaCodec = runningMediaCodec;
    }
}
