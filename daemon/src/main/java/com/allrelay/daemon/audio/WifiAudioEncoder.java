/*
 * Copyright (C) 2018 Genymobile
 * Copyright (C) 2018-2026 Romain Vimont
 *
 * This file comes from scrcpy 5.2 <https://github.com/Genymobile/scrcpy>, and has been modified for AllRelay.
 * Licensed under the Apache License, Version 2.0 (see daemon/LICENSE).
 */
package com.allrelay.daemon.audio;

import com.allrelay.daemon.AsyncProcessor;
import com.allrelay.daemon.device.WifiStreamer;
import com.allrelay.daemon.model.Codec;
import com.allrelay.daemon.util.Ln;

import android.media.MediaCodec;
import android.media.MediaFormat;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;

import java.io.IOException;
import java.net.SocketException;
import java.nio.ByteBuffer;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;

/**
 * Encode an audio capture and send it to a WifiStreamer.
 */
public final class WifiAudioEncoder implements AsyncProcessor {

    private static final int BIT_RATE = 128000;

    private static class InputTask {
        private final int index;
        InputTask(int index) { this.index = index; }
    }

    private static class OutputTask {
        private final int index;
        private final MediaCodec.BufferInfo bufferInfo;
        OutputTask(int index, MediaCodec.BufferInfo bufferInfo) {
            this.index = index;
            this.bufferInfo = bufferInfo;
        }
    }

    private final AudioCapture capture;
    private final WifiStreamer streamer;

    private boolean recreatePts;
    private long previousPts;

    private final BlockingQueue<InputTask> inputTasks = new ArrayBlockingQueue<>(64);
    private final BlockingQueue<OutputTask> outputTasks = new ArrayBlockingQueue<>(64);

    private Thread thread;
    private HandlerThread mediaCodecThread;
    private Thread inputThread;
    private Thread outputThread;
    private boolean ended;
    private boolean failed;

    public WifiAudioEncoder(AudioCapture capture, WifiStreamer streamer) {
        this.capture = capture;
        this.streamer = streamer;
    }

    private static MediaFormat createFormat(String mimeType, int sampleRate, int channels) {
        MediaFormat format = new MediaFormat();
        format.setString(MediaFormat.KEY_MIME, mimeType);
        format.setInteger(MediaFormat.KEY_BIT_RATE, BIT_RATE);
        format.setInteger(MediaFormat.KEY_CHANNEL_COUNT, channels);
        format.setInteger(MediaFormat.KEY_SAMPLE_RATE, sampleRate);
        return format;
    }

    private void inputThread(MediaCodec mediaCodec, AudioCapture capture) throws IOException, InterruptedException {
        final MediaCodec.BufferInfo bufferInfo = new MediaCodec.BufferInfo();
        while (!Thread.currentThread().isInterrupted()) {
            InputTask task = inputTasks.take();
            ByteBuffer buffer = mediaCodec.getInputBuffer(task.index);
            int r = capture.read(buffer, bufferInfo);
            if (r <= 0) {
                throw new IOException("Could not read audio: " + r);
            }
            mediaCodec.queueInputBuffer(task.index, bufferInfo.offset, bufferInfo.size,
                    bufferInfo.presentationTimeUs, bufferInfo.flags);
        }
    }

    private void outputThread(MediaCodec mediaCodec) throws IOException, InterruptedException {
        streamer.writeCodecId();
        while (!Thread.currentThread().isInterrupted()) {
            OutputTask task = outputTasks.take();
            ByteBuffer buffer = mediaCodec.getOutputBuffer(task.index);
            try {
                if (recreatePts) {
                    fixTimestamp(task.bufferInfo);
                }
                streamer.writePacket(buffer, task.bufferInfo);
            } finally {
                mediaCodec.releaseOutputBuffer(task.index, false);
            }
        }
    }

    private void fixTimestamp(MediaCodec.BufferInfo bufferInfo) {
        assert recreatePts;
        if ((bufferInfo.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
            return;
        }
        long pts = bufferInfo.presentationTimeUs;
        if (previousPts != 0) {
            long now = System.nanoTime() / 1000;
            long duration = pts - previousPts;
            bufferInfo.presentationTimeUs = now - duration;
        }
        previousPts = pts;
    }

    @Override
    public void start(TerminationListener listener) {
        thread = new Thread(() -> {
            boolean fatalError = false;
            try {
                fatalError = !encode();
            } catch (AudioCaptureException e) {
                // expected when audio not available
            } catch (IOException e) {
                Ln.e("Audio encoding error", e);
                fatalError = true;
            } finally {
                Ln.d("Wi-Fi audio encoder stopped");
                listener.onTerminated(fatalError);
            }
        }, "wifi-audio-encoder");
        thread.start();
    }

    @Override
    public void stop() {
        if (thread != null) {
            end(false);
        }
    }

    @Override
    public void join() throws InterruptedException {
        if (thread != null) {
            thread.join();
        }
    }

    private synchronized void end(boolean error) {
        ended = true;
        failed |= error;
        notify();
    }

    // Return false if an error occurred, true otherwise
    private synchronized boolean waitEnded() {
        try {
            while (!ended) {
                wait();
            }
        } catch (InterruptedException e) {
            // ignore
        }
        return !failed;
    }

    // Return false if an error occurred, true otherwise
    private boolean encode() throws IOException, AudioCaptureException {
        MediaCodec mediaCodec = null;
        boolean mediaCodecStarted = false;
        try {
            Codec codec = streamer.getCodec();
            mediaCodec = createMediaCodec(codec);
            recreatePts = "c2.android.opus.encoder".equals(mediaCodec.getCanonicalName());

            mediaCodecThread = new HandlerThread("media-codec");
            mediaCodecThread.start();

            MediaFormat format = createFormat(codec.getMimeType(), capture.getSampleRate(), capture.getChannelCount());
            mediaCodec.setCallback(new EncoderCallback(), new Handler(mediaCodecThread.getLooper()));
            mediaCodec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);

            capture.start();

            final MediaCodec mediaCodecRef = mediaCodec;
            inputThread = new Thread(() -> {
                boolean error = false;
                try {
                    inputThread(mediaCodecRef, capture);
                } catch (InterruptedException e) {
                    // expected on close
                } catch (IOException e) {
                    Ln.e("Audio capture error", e);
                    error = true;
                } finally {
                    end(error);
                }
            }, "audio-in");

            outputThread = new Thread(() -> {
                boolean error = false;
                try {
                    outputThread(mediaCodecRef);
                } catch (InterruptedException e) {
                    // expected on close
                } catch (SocketException e) {
                    // expected on close, because the socket is closed by the client
                    Ln.i("Audio connection closed: " + e.getMessage());
                } catch (IOException e) {
                    Ln.e("Audio encoding error", e);
                    error = true;
                } finally {
                    end(error);
                }
            }, "audio-out");

            mediaCodec.start();
            mediaCodecStarted = true;
            inputThread.start();
            outputThread.start();

            return waitEnded();
        } catch (AudioCaptureException e) {
            streamer.writeDisableStream(false);
            throw e;
        } catch (Throwable e) {
            streamer.writeDisableStream(true);
            throw e;
        } finally {
            if (mediaCodecThread != null) {
                Looper looper = mediaCodecThread.getLooper();
                if (looper != null) {
                    looper.quitSafely();
                }
            }
            if (inputThread != null) {
                inputThread.interrupt();
            }
            if (outputThread != null) {
                outputThread.interrupt();
            }
            try {
                if (mediaCodecThread != null) mediaCodecThread.join();
                if (inputThread != null) inputThread.join();
                if (outputThread != null) outputThread.join();
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
            if (mediaCodec != null) {
                if (mediaCodecStarted) {
                    try {
                        mediaCodec.stop();
                    } catch (IllegalStateException e) {
                        // ignore (just in case)
                    }
                }
                mediaCodec.release();
            }
            if (capture != null) {
                capture.stop();
            }
        }
    }

    private static MediaCodec createMediaCodec(Codec codec) throws IOException {
        try {
            MediaCodec mediaCodec = MediaCodec.createEncoderByType(codec.getMimeType());
            Ln.d("Using audio encoder: '" + mediaCodec.getName() + "'");
            return mediaCodec;
        } catch (IOException | IllegalArgumentException e) {
            Ln.e("Could not create audio encoder for " + codec);
            throw e;
        }
    }

    private final class EncoderCallback extends MediaCodec.Callback {
        @Override
        public void onInputBufferAvailable(MediaCodec codec, int index) {
            try {
                inputTasks.put(new InputTask(index));
            } catch (InterruptedException e) {
                end(false);
            }
        }

        @Override
        public void onOutputBufferAvailable(MediaCodec codec, int index, MediaCodec.BufferInfo bufferInfo) {
            try {
                outputTasks.put(new OutputTask(index, bufferInfo));
            } catch (InterruptedException e) {
                end(false);
            }
        }

        @Override
        public void onError(MediaCodec codec, MediaCodec.CodecException e) {
            Ln.e("MediaCodec error", e);
            end(true);
        }

        @Override
        public void onOutputFormatChanged(MediaCodec codec, MediaFormat format) {
            // ignore
        }
    }
}
