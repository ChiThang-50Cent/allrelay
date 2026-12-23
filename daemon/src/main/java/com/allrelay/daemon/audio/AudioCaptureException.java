/*
 * Copyright (C) 2018 Genymobile
 * Copyright (C) 2018-2026 Romain Vimont
 *
 * This file comes from scrcpy 5.2 <https://github.com/Genymobile/scrcpy>, and has been modified for AllRelay.
 * Licensed under the Apache License, Version 2.0 (see daemon/LICENSE).
 */
package com.allrelay.daemon.audio;

/**
 * Exception for any audio capture issue.
 * <p/>
 * This includes the case where audio capture failed on Android 11 specifically because the running App (Shell) was not in foreground.
 * <p/>
 * Its purpose is to disable audio without errors (that's why the exception is empty, any error message must be printed by the caller before
 * throwing the exception).
 */
public class AudioCaptureException extends Exception {
}
