/*
 * Copyright (C) 2018 Genymobile
 * Copyright (C) 2018-2026 Romain Vimont
 *
 * This file comes from scrcpy 5.2 <https://github.com/Genymobile/scrcpy>, and has been modified for AllRelay.
 * Licensed under the Apache License, Version 2.0 (see daemon/LICENSE).
 */
package com.allrelay.daemon.audio;

import com.allrelay.daemon.FakeContext;
import com.allrelay.daemon.Workarounds;
import com.allrelay.daemon.util.Ln;

import android.annotation.SuppressLint;
import android.content.Context;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.MediaCodec;
import android.media.MediaRecorder;
import android.media.audiofx.AcousticEchoCanceler;
import android.media.audiofx.NoiseSuppressor;

import java.nio.ByteBuffer;

public class AudioDirectCapture implements AudioCapture {

    private static final int SAMPLE_RATE = AudioConfig.SAMPLE_RATE;
    private static final int STEREO_CHANNEL_CONFIG = AudioConfig.CHANNEL_CONFIG;
    private static final int STEREO_CHANNELS = AudioConfig.CHANNELS;
    private static final int STEREO_CHANNEL_MASK = AudioConfig.CHANNEL_MASK;
    private static final int MONO_CHANNEL_CONFIG = android.media.AudioFormat.CHANNEL_IN_MONO;
    private static final int MONO_CHANNELS = 1;
    private static final int MONO_CHANNEL_MASK = android.media.AudioFormat.CHANNEL_IN_MONO;
    private static final int ENCODING = AudioConfig.ENCODING;
    private static final Object audioModeLock = new Object();
    private static int audioModeRefCount;
    private static Integer previousAudioMode;

    private final boolean enableVoiceProcessing;
    private final int captureAudioSource;
    private final int channelConfig;
    private final int channelCount;
    private final int channelMask;

    private AudioRecord recorder;
    private AudioRecordReader reader;
    private AcousticEchoCanceler acousticEchoCanceler;
    private NoiseSuppressor noiseSuppressor;

    public AudioDirectCapture(boolean enableVoiceProcessing) {
        this.enableVoiceProcessing = enableVoiceProcessing;
        this.captureAudioSource = enableVoiceProcessing
                ? MediaRecorder.AudioSource.VOICE_COMMUNICATION
                : MediaRecorder.AudioSource.MIC;
        this.channelConfig = enableVoiceProcessing ? MONO_CHANNEL_CONFIG : STEREO_CHANNEL_CONFIG;
        this.channelCount = enableVoiceProcessing ? MONO_CHANNELS : STEREO_CHANNELS;
        this.channelMask = enableVoiceProcessing ? MONO_CHANNEL_MASK : STEREO_CHANNEL_MASK;
    }

    @SuppressLint({"WrongConstant", "MissingPermission"})
    private AudioRecord createAudioRecord(int audioSource) {
        AudioRecord.Builder builder = new AudioRecord.Builder();
        builder.setContext(FakeContext.get());
        builder.setAudioSource(audioSource);
        builder.setAudioFormat(AudioConfig.createAudioFormat(channelConfig));
        int minBufferSize = AudioRecord.getMinBufferSize(SAMPLE_RATE, channelConfig, ENCODING);
        if (minBufferSize > 0) {
            // This buffer size does not impact latency
            builder.setBufferSizeInBytes(8 * minBufferSize);
        }

        return builder.build();
    }

    @Override
    public void start() throws AudioCaptureException {
        try {
            recorder = createAudioRecord(captureAudioSource);
        } catch (NullPointerException e) {
            // Creating an AudioRecord using an AudioRecord.Builder does not work on Vivo phones:
            // - <https://github.com/Genymobile/scrcpy/issues/3805>
            // - <https://github.com/Genymobile/scrcpy/pull/3862>
            recorder = Workarounds.createAudioRecord(captureAudioSource, SAMPLE_RATE, channelConfig, channelCount, channelMask, ENCODING);
        }
        configureCommunicationMode();
        configureVoiceProcessing();
        recorder.startRecording();
        reader = new AudioRecordReader(recorder, channelCount, getMaxReadSize());
        Ln.i("Mic capture started: source=" + captureAudioSource
                + " channels=" + channelCount
                + " voice_processing=" + enableVoiceProcessing);
    }

    // The system associates the audio mode and speaker requests to the instance, so the same one must release them.
    private static AudioManager audioManagerInstance;

    private static AudioManager getAudioManager() {
        synchronized (audioModeLock) {
            if (audioManagerInstance == null) {
                audioManagerInstance = createAudioManager();
            }
            return audioManagerInstance;
        }
    }

    private static AudioManager createAudioManager() {
        // Not its base context: AudioManager would use the application context of the latter, which is not usable
        Context context = FakeContext.get();
        try {
            java.lang.reflect.Constructor<AudioManager> ctor = AudioManager.class.getDeclaredConstructor(Context.class);
            ctor.setAccessible(true);
            return ctor.newInstance(context);
        } catch (Exception e) {
            Object service = context.getSystemService(Context.AUDIO_SERVICE);
            if (service instanceof AudioManager) {
                return (AudioManager) service;
            }
            Ln.w("Mic AudioManager init failed: " + e.getMessage());
            return null;
        }
    }

    private void configureCommunicationMode() {
        if (!enableVoiceProcessing) {
            return;
        }

        AudioManager audioManager = getAudioManager();
        if (audioManager == null) {
            Ln.w("Mic communication mode unavailable: no AudioManager");
            return;
        }
        synchronized (audioModeLock) {
            if (audioModeRefCount == 0) {
                previousAudioMode = audioManager.getMode();
                try {
                    audioManager.setMode(AudioManager.MODE_IN_COMMUNICATION);
                    audioManager.setSpeakerphoneOn(true);
                    Ln.i("Mic communication mode enabled: mode=" + audioManager.getMode()
                            + " speakerphone=" + audioManager.isSpeakerphoneOn());
                } catch (RuntimeException e) {
                    Ln.w("Mic communication mode enable failed: " + e.getMessage());
                }
            }
            audioModeRefCount++;
        }
    }

    private void restoreCommunicationMode() {
        if (!enableVoiceProcessing) {
            return;
        }

        AudioManager audioManager = getAudioManager();
        if (audioManager == null) {
            return;
        }
        synchronized (audioModeLock) {
            if (audioModeRefCount <= 0) {
                audioModeRefCount = 0;
                return;
            }
            audioModeRefCount--;
            if (audioModeRefCount == 0) {
                try {
                    // Drop our own request. Restoring the previous state could keep requesting the speaker, including for phone calls.
                    audioManager.setSpeakerphoneOn(false);
                    if (previousAudioMode != null) {
                        audioManager.setMode(previousAudioMode);
                    }
                    Ln.i("Mic communication mode restored: mode=" + audioManager.getMode()
                            + " speakerphone=" + audioManager.isSpeakerphoneOn());
                } catch (RuntimeException e) {
                    Ln.w("Mic communication mode restore failed: " + e.getMessage());
                } finally {
                    previousAudioMode = null;
                }
            }
        }
    }

    private void configureVoiceProcessing() {
        if (!enableVoiceProcessing || recorder == null) {
            return;
        }

        int sessionId = recorder.getAudioSessionId();
        boolean aecEnabled = false;
        boolean nsEnabled = false;

        if (AcousticEchoCanceler.isAvailable()) {
            acousticEchoCanceler = AcousticEchoCanceler.create(sessionId);
            if (acousticEchoCanceler != null) {
                try {
                    acousticEchoCanceler.setEnabled(true);
                    aecEnabled = acousticEchoCanceler.getEnabled();
                } catch (IllegalArgumentException | UnsupportedOperationException e) {
                    Ln.w("Mic AEC enable failed: " + e.getMessage());
                }
            }
        }

        if (NoiseSuppressor.isAvailable()) {
            noiseSuppressor = NoiseSuppressor.create(sessionId);
            if (noiseSuppressor != null) {
                try {
                    noiseSuppressor.setEnabled(true);
                    nsEnabled = noiseSuppressor.getEnabled();
                } catch (IllegalArgumentException | UnsupportedOperationException e) {
                    Ln.w("Mic NS enable failed: " + e.getMessage());
                }
            }
        }

        Ln.i("Mic preprocessing: aec=" + aecEnabled + " ns=" + nsEnabled + " session=" + sessionId);
    }

    private void releaseVoiceProcessing() {
        if (acousticEchoCanceler != null) {
            try {
                acousticEchoCanceler.release();
            } catch (Exception ignored) {}
            acousticEchoCanceler = null;
        }
        if (noiseSuppressor != null) {
            try {
                noiseSuppressor.release();
            } catch (Exception ignored) {}
            noiseSuppressor = null;
        }
    }

    @Override
    public void stop() {
        releaseVoiceProcessing();
        if (recorder != null) {
            // Will call .stop() if necessary, without throwing an IllegalStateException
            recorder.release();
            recorder = null;
        }
        restoreCommunicationMode();
    }

    @Override
    public int getChannelCount() {
        return channelCount;
    }

    @Override
    public int read(ByteBuffer outDirectBuffer, MediaCodec.BufferInfo outBufferInfo) {
        return reader.read(outDirectBuffer, outBufferInfo);
    }
}
