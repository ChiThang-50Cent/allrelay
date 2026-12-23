package com.allrelay.daemon.audio;

import com.allrelay.daemon.AsyncProcessor;
import com.allrelay.daemon.device.WifiLowLatency;
import com.allrelay.daemon.model.Codec;
import com.allrelay.daemon.model.StreamId;
import com.allrelay.daemon.util.Ln;

import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioTimestamp;
import android.media.AudioTrack;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.os.Process;
import android.os.SystemClock;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Receives Opus-encoded audio from the PC and plays it through the phone speaker.
 *
 * <p>A receive thread keeps the transport current while a playback thread owns
 * the decoder and AudioTrack.
 *
 * <p>The PC sends nothing while it is silent: the track is then paused, so that the phone can sleep.
 */
public final class AudioReversePlayback implements AsyncProcessor {

    private static final int SAMPLE_RATE = AudioConfig.SAMPLE_RATE;
    private static final int CHANNELS = AudioConfig.CHANNELS;
    private static final int CHANNEL_CONFIG = AudioFormat.CHANNEL_OUT_STEREO;
    private static final int ENCODING = AudioConfig.ENCODING;

    private static final int HEADER_SIZE = 16;
    private static final long PACKET_FLAG_CONFIG = 1L << 62;
    private static final byte[] OPUS_HEAD_MAGIC = {'O', 'p', 'u', 's', 'H', 'e', 'a', 'd'};
    private static final int PACKET_QUEUE_CAPACITY = 25;
    private static final long EOS_DEQUEUE_TIMEOUT_US = 10_000;
    private static final int EOS_MAX_DEQUEUE_RETRIES = 100;

    private static final int PACKET_FRAMES = SAMPLE_RATE / 50; // the PC sends 20 ms packets
    private static final int PCM_FRAME_SIZE = CHANNELS * AudioConfig.BYTES_PER_SAMPLE;
    private static final long DECODE_TIMEOUT_US = 10_000;
    // The AudioTrack buffer absorbs the network jitter: grow it on underrun, shrink it back once the network is stable
    private static final int MIN_BUFFER_FRAMES = 3 * PACKET_FRAMES;
    private static final long BUFFER_SHRINK_DELAY_MS = 5 * 60_000;

    private static final long POLL_TIMEOUT_MS = 50;
    private static final long IDLE_DELAY_MS = 1000;
    // The thread is interrupted on stop and at the end of the stream
    private static final long IDLE_POLL_TIMEOUT_MS = 60_000;
    // The packets arrive irregularly until the Wi-Fi has left the power save
    private static final long RESUME_DELAY_MS = 2000;

    private static final AtomicBoolean playbackActive = new AtomicBoolean(false);

    private final InputStream inputStream;
    private final ArrayBlockingQueue<Packet> packetQueue = new ArrayBlockingQueue<>(PACKET_QUEUE_CAPACITY);
    private final AtomicLong droppedPacketCount = new AtomicLong();
    private final AtomicLong receivedPacketCount = new AtomicLong();
    private final AtomicBoolean receiverFinished = new AtomicBoolean();
    private final AtomicBoolean fatalError = new AtomicBoolean();

    private Thread thread;
    private Thread playbackThread;
    private volatile boolean stopped;

    public AudioReversePlayback(InputStream inputStream) {
        this.inputStream = inputStream;
    }

    public static boolean isPlaybackActive() {
        return playbackActive.get();
    }

    static boolean isValidOpusHead(byte[] data) {
        if (data == null || data.length < 19 || data[8] != 1 || data[9] == 0) {
            return false;
        }
        for (int i = 0; i < OPUS_HEAD_MAGIC.length; ++i) {
            if (data[i] != OPUS_HEAD_MAGIC[i]) {
                return false;
            }
        }
        return true;
    }

    static ByteBuffer createNativeOrderLongCsd(long value) {
        ByteBuffer csd = ByteBuffer.allocate(8).order(ByteOrder.nativeOrder());
        csd.putLong(value);
        csd.flip();
        return csd;
    }

    private static MediaCodec createDecoder() {
        try {
            MediaCodec decoder = MediaCodec.createDecoderByType(Codec.OPUS.getMimeType());
            Ln.i("Speaker: decoder created");
            return decoder;
        } catch (Exception e) {
            Ln.e("Speaker: failed to create decoder", e);
            return null;
        }
    }

    @Override
    public void start(TerminationListener listener) {
        thread = new Thread(() -> {
            try {
                byte[] opusHead = readConfiguration();
                if (opusHead != null && !stopped) {
                    startPlayback(opusHead);
                    receivePackets();
                }
            } catch (IOException e) {
                if (!stopped) {
                    Ln.e("Audio reverse playback error", e);
                    fatalError.set(true);
                    stopped = true;
                }
            } finally {
                receiverFinished.set(true);
                wakePlayback();
                joinPlayback();
                Ln.d("Audio reverse playback stopped");
                listener.onTerminated(fatalError.get());
            }
        }, "audio-reverse");
        thread.start();
    }

    @Override
    public void stop() {
        stopped = true;
        closeInputStream();
        Thread receiver = thread;
        if (receiver != null) {
            receiver.interrupt();
        }
        wakePlayback();
    }

    @Override
    public void join() throws InterruptedException {
        if (thread != null) {
            thread.join();
        }
    }

    private byte[] readConfiguration() throws IOException {
        byte[] headerBuf = new byte[HEADER_SIZE];
        byte[] opusHead = null;
        for (int i = 0; i < 2; i++) {
            int read = readFully(inputStream, headerBuf, 0, HEADER_SIZE);
            if (read < HEADER_SIZE) {
                if (!stopped) {
                    Ln.w("Speaker: connection closed before config packet " + i);
                }
                return null;
            }

            int streamId = ByteBuffer.wrap(headerBuf, 0, 4).order(ByteOrder.BIG_ENDIAN).getInt();
            if (streamId != StreamId.SPEAKER.getId()) {
                Ln.e("Speaker: unexpected stream ID: 0x" + Integer.toHexString(streamId));
                return null;
            }

            int size = ByteBuffer.wrap(headerBuf, 12, 4).order(ByteOrder.BIG_ENDIAN).getInt();
            if (size <= 0 || size > 65536) {
                Ln.e("Speaker: invalid config packet size: " + size);
                return null;
            }
            byte[] data = new byte[size];
            if (readFully(inputStream, data, 0, size) < size) {
                if (!stopped) {
                    Ln.w("Speaker: connection closed in config packet " + i);
                }
                return null;
            }
            if (i == 0) {
                if (!isValidOpusHead(data)) {
                    Ln.e("Speaker: invalid OpusHead");
                    return null;
                }
                opusHead = data;
            }
        }

        Ln.i("Speaker stream connected, OpusHead=" + opusHead.length + " bytes");
        return opusHead;
    }

    private void startPlayback(byte[] opusHead) {
        playbackThread = new Thread(() -> {
            playbackActive.set(true);
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO);
                playPackets(opusHead);
            } catch (Exception e) {
                if (!stopped) {
                    Ln.e("Audio reverse playback error", e);
                    fatalError.set(true);
                    stopReceiving();
                }
            } finally {
                playbackActive.set(false);
                if (!receiverFinished.get() && !stopped) {
                    stopReceiving();
                }
            }
        }, "audio-reverse-playback");
        playbackThread.start();
    }

    private void receivePackets() throws IOException {
        byte[] headerBuf = new byte[HEADER_SIZE];
        while (!stopped && !Thread.currentThread().isInterrupted()) {
            int headerBytes = readFully(inputStream, headerBuf, 0, HEADER_SIZE);
            if (headerBytes < HEADER_SIZE) {
                Ln.d("Speaker: connection closed after " + receivedPacketCount.get() + " packets");
                return;
            }

            long ptsFlags = ByteBuffer.wrap(headerBuf, 4, 8).order(ByteOrder.BIG_ENDIAN).getLong();
            boolean config = (ptsFlags & PACKET_FLAG_CONFIG) != 0;
            int payloadSize = ByteBuffer.wrap(headerBuf, 12, 4).order(ByteOrder.BIG_ENDIAN).getInt();
            if (payloadSize <= 0 || payloadSize > 65536) {
                continue;
            }

            byte[] payload = new byte[payloadSize];
            if (readFully(inputStream, payload, 0, payloadSize) < payloadSize) {
                Ln.d("Speaker: incomplete payload");
                return;
            }
            if (config) {
                continue;
            }

            receivedPacketCount.incrementAndGet();
            enqueuePacket(new Packet(payload, ptsFlags & 0x1FFFFFFFFFFFFFL));
        }
    }

    private void enqueuePacket(Packet packet) {
        if (packetQueue.offer(packet)) {
            return;
        }
        Packet dropped = packetQueue.poll();
        if (dropped != null) {
            droppedPacketCount.incrementAndGet();
        }
        if (!packetQueue.offer(packet)) {
            droppedPacketCount.incrementAndGet();
        }
    }

    private void playPackets(byte[] opusHead) throws IOException {
        MediaCodec decoder = null;
        AudioTrack audioTrack = null;
        boolean decoderStarted = false;
        boolean idle = false;
        WifiLowLatency.acquire();
        try {
            decoder = createDecoder();
            if (decoder == null) {
                Ln.e("Speaker: no decoder available");
                return;
            }

            MediaFormat format = MediaFormat.createAudioFormat(
                    Codec.OPUS.getMimeType(), SAMPLE_RATE, CHANNELS);
            format.setByteBuffer("csd-0", ByteBuffer.wrap(opusHead));
            format.setByteBuffer("csd-1", createNativeOrderLongCsd(6_500_000L));
            format.setByteBuffer("csd-2", createNativeOrderLongCsd(80_000_000L));

            decoder.configure(format, null, null, 0);
            decoder.start();
            decoderStarted = true;

            MediaCodec.BufferInfo bufferInfo = new MediaCodec.BufferInfo();
            int minBufferSize = AudioTrack.getMinBufferSize(SAMPLE_RATE, CHANNEL_CONFIG, ENCODING);
            int bufferSize = ((minBufferSize * 2 + PCM_FRAME_SIZE - 1) / PCM_FRAME_SIZE) * PCM_FRAME_SIZE;
            audioTrack = createAudioTrack(bufferSize);
            if (audioTrack.getState() != AudioTrack.STATE_INITIALIZED) {
                Ln.e("Speaker: AudioTrack initialization failed, state=" + audioTrack.getState());
                return;
            }

            int bufferFrames = setBufferSizeInFrames(audioTrack, MIN_BUFFER_FRAMES);
            int playbackStartThreshold = bufferFrames * PCM_FRAME_SIZE;
            StandingQueue standingQueue = new StandingQueue();
            int lastUnderruns = 0;
            long lastBufferChangeTime = System.currentTimeMillis();
            long trimmedPackets = 0;

            long inputFed = 0;
            PcmWriter pcmWriter = new PcmWriter(audioTrack, playbackStartThreshold);
            Packet pendingPacket = null;
            long lastPacketTime = SystemClock.uptimeMillis();
            long resumeTime = lastPacketTime;
            long lastLogTime = 0;

            while (!stopped) {
                long now = System.currentTimeMillis();
                if (!idle && now - lastLogTime >= 5000) {
                    int bufferSizeFrames = audioTrack.getBufferSizeInFrames();
                    int bufferCapacityFrames = audioTrack.getBufferCapacityInFrames();
                    int underruns = audioTrack.getUnderrunCount();
                    String route = getRoutedDeviceSummary(audioTrack);
                    Ln.i("Speaker: pkts=" + receivedPacketCount.get()
                            + " queue=" + packetQueue.size() + "/" + PACKET_QUEUE_CAPACITY
                            + " dropped=" + droppedPacketCount.get() + " fed=" + inputFed
                            + " out=" + pcmWriter.outputGot + " outBytes=" + pcmWriter.outputBytes
                            + " writes=" + pcmWriter.audioTrackWrites + " writeBytes=" + pcmWriter.bytesWritten
                            + " shortWrites=" + pcmWriter.shortWrites + " writeErrors=" + pcmWriter.writeErrors
                            + " lastWrite=" + pcmWriter.lastWriteResult + "/" + pcmWriter.lastWriteSize
                            + " prefilled=" + pcmWriter.prefilledBytes + "/" + playbackStartThreshold
                            + " bufFrames=" + bufferSizeFrames + "/" + bufferCapacityFrames
                            + " underruns=" + underruns + " initState=" + audioTrack.getState()
                            + " playState=" + audioTrack.getPlayState()
                            + " headFrames=" + audioTrack.getPlaybackHeadPosition() + " route=" + route
                            + " trimmed=" + trimmedPackets
                            + " latencyMs=" + getLatencyMs(audioTrack, pcmWriter.bytesWritten / PCM_FRAME_SIZE));
                    lastLogTime = now;
                }

                if (pendingPacket == null) {
                    try {
                        boolean waitLong = idle && !receiverFinished.get();
                        pendingPacket = packetQueue.poll(waitLong ? IDLE_POLL_TIMEOUT_MS : POLL_TIMEOUT_MS, TimeUnit.MILLISECONDS);
                    } catch (InterruptedException e) {
                        if (stopped) {
                            return;
                        }
                        continue;
                    }
                    if (pendingPacket == null) {
                        if (receiverFinished.get()) {
                            if (queueDecoderEos(decoder)) {
                                drainDecoderEos(decoder, bufferInfo, pcmWriter);
                            }
                            if (!stopped && !pcmWriter.playbackStarted && pcmWriter.prefilledBytes > 0) {
                                playPrefilledPcm(audioTrack, pcmWriter.prefilledBytes, PCM_FRAME_SIZE);
                            }
                            return;
                        }
                        if (!idle && SystemClock.uptimeMillis() - lastPacketTime >= IDLE_DELAY_MS) {
                            idle = true;
                            pcmWriter.pause();
                            WifiLowLatency.release();
                            Ln.i("Speaker: nothing to play, paused");
                        }
                        continue;
                    }
                    lastPacketTime = SystemClock.uptimeMillis();
                    if (idle) {
                        idle = false;
                        resumeTime = lastPacketTime;
                        WifiLowLatency.acquire();
                        // The track ran out of data before the pause, this is not caused by the network
                        lastUnderruns = audioTrack.getUnderrunCount();
                        Ln.i("Speaker: playing again");
                    }
                    int excess = standingQueue.update(packetQueue.size());
                    pcmWriter.packetsToSkip += excess;
                    trimmedPackets += excess;

                    // A single stall increases the underrun count many times: only check it once packets are received again
                    int underruns = audioTrack.getUnderrunCount();
                    if (underruns != lastUnderruns) {
                        lastUnderruns = underruns;
                        if (lastPacketTime - resumeTime >= RESUME_DELAY_MS) {
                            lastBufferChangeTime = now;
                            bufferFrames = setBufferSizeInFrames(audioTrack, bufferFrames + PACKET_FRAMES);
                        }
                        if (packetQueue.isEmpty()) {
                            // Without a cushion, the track would underrun again on the next late packet
                            pcmWriter.writePcm(new byte[PACKET_FRAMES * PCM_FRAME_SIZE]);
                        }
                    } else if (bufferFrames > MIN_BUFFER_FRAMES && now - lastBufferChangeTime >= BUFFER_SHRINK_DELAY_MS) {
                        lastBufferChangeTime = now;
                        bufferFrames = setBufferSizeInFrames(audioTrack, bufferFrames - PACKET_FRAMES);
                    }
                }

                int inputBufferId = decoder.dequeueInputBuffer(10000);
                if (inputBufferId < 0) {
                    continue;
                }

                ByteBuffer inputBuffer = decoder.getInputBuffer(inputBufferId);
                if (inputBuffer == null) {
                    throw new IOException("Speaker: MediaCodec input buffer unavailable");
                }
                inputBuffer.clear();
                inputBuffer.put(pendingPacket.data);
                inputBuffer.flip();
                decoder.queueInputBuffer(inputBufferId, 0, pendingPacket.data.length, pendingPacket.ptsUs, 0);
                inputFed++;
                pendingPacket = null;

                // Wait for the packet just queued, otherwise it would only be played when the next one arrives
                long outputTimeoutUs = DECODE_TIMEOUT_US;
                while (true) {
                    int outputBufferId = decoder.dequeueOutputBuffer(bufferInfo, outputTimeoutUs);
                    if (outputBufferId == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        continue;
                    }
                    if (outputBufferId < 0) {
                        break;
                    }
                    outputTimeoutUs = 0;

                    try {
                        pcmWriter.write(decoder.getOutputBuffer(outputBufferId), bufferInfo);
                    } finally {
                        decoder.releaseOutputBuffer(outputBufferId, false);
                    }
                }
            }
        } finally {
            if (!idle) {
                WifiLowLatency.release();
            }
            if (audioTrack != null) {
                try {
                    audioTrack.stop();
                } catch (Exception ignored) {
                    // Ignore cleanup failures.
                }
                try {
                    audioTrack.release();
                } catch (Exception ignored) {
                    // Ignore cleanup failures.
                }
            }
            if (decoder != null) {
                if (decoderStarted) {
                    try {
                        decoder.stop();
                    } catch (Exception ignored) {
                        // Ignore cleanup failures.
                    }
                }
                try {
                    decoder.release();
                } catch (Exception ignored) {
                    // Ignore cleanup failures.
                }
            }
        }
    }

    private boolean queueDecoderEos(MediaCodec decoder) {
        for (int retry = 0; !stopped && retry < EOS_MAX_DEQUEUE_RETRIES; ++retry) {
            int inputBufferId = decoder.dequeueInputBuffer(EOS_DEQUEUE_TIMEOUT_US);
            if (inputBufferId >= 0) {
                decoder.queueInputBuffer(inputBufferId, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                return true;
            }
        }
        if (!stopped) {
            Ln.w("Speaker: timed out waiting to queue decoder EOS");
        }
        return false;
    }

    private void drainDecoderEos(MediaCodec decoder, MediaCodec.BufferInfo bufferInfo, PcmWriter pcmWriter)
            throws IOException {
        for (int attempt = 0; !stopped && attempt < EOS_MAX_DEQUEUE_RETRIES; ++attempt) {
            int outputBufferId = decoder.dequeueOutputBuffer(bufferInfo, EOS_DEQUEUE_TIMEOUT_US);
            if (outputBufferId == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                continue;
            }
            if (outputBufferId < 0) {
                continue;
            }

            try {
                pcmWriter.write(decoder.getOutputBuffer(outputBufferId), bufferInfo);
            } finally {
                decoder.releaseOutputBuffer(outputBufferId, false);
            }
            if ((bufferInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                return;
            }
        }
        if (!stopped) {
            Ln.w("Speaker: timed out draining decoder EOS");
        }
    }

    private void playPrefilledPcm(AudioTrack audioTrack, long prefilledBytes, int pcmFrameSize) {
        audioTrack.play();
        long playbackFrames = prefilledBytes / pcmFrameSize;
        while (!stopped && audioTrack.getPlayState() == AudioTrack.PLAYSTATE_PLAYING
                && audioTrack.getPlaybackHeadPosition() < playbackFrames) {
            try {
                Thread.sleep(10);
            } catch (InterruptedException e) {
                if (stopped) {
                    return;
                }
            }
        }
        Ln.i("Speaker: EOF prefill=" + prefilledBytes + " bytes playState=" + audioTrack.getPlayState()
                + " headFrames=" + audioTrack.getPlaybackHeadPosition());
    }

    /**
     * Detects packets which stay in the queue permanently.
     *
     * <p>Packets are played as fast as they are received, so a backlog (caused by a network stall for example) would never be
     * absorbed, and would delay the audio until the stream is restarted.
     */
    static final class StandingQueue {
        static final int WINDOW_PACKETS = 50; // 1 second

        private int count;
        private int min = Integer.MAX_VALUE;

        /**
         * @param size the number of packets waiting after the current one
         * @return the number of packets to skip
         */
        int update(int size) {
            min = Math.min(min, size);
            if (++count < WINDOW_PACKETS) {
                return 0;
            }
            int excess = min;
            count = 0;
            min = Integer.MAX_VALUE;
            return excess;
        }
    }

    /**
     * Fade from {@code from} to {@code to} (16-bit little-endian stereo), and store the result in {@code to}.
     */
    static void crossfade(byte[] from, byte[] to) {
        int frames = Math.min(from.length, to.length) / PCM_FRAME_SIZE;
        ByteBuffer src = ByteBuffer.wrap(from).order(ByteOrder.LITTLE_ENDIAN);
        ByteBuffer dst = ByteBuffer.wrap(to).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < frames * CHANNELS; ++i) {
            int frame = i / CHANNELS;
            int offset = i * AudioConfig.BYTES_PER_SAMPLE;
            dst.putShort(offset, (short) ((src.getShort(offset) * (frames - frame) + dst.getShort(offset) * frame) / frames));
        }
    }

    private static final class PcmWriter {
        private final AudioTrack audioTrack;
        private final int playbackStartThreshold;

        private long outputGot;
        private long outputBytes;
        private long audioTrackWrites;
        private long bytesWritten;
        private long shortWrites;
        private long writeErrors;
        private int lastWriteResult;
        private int lastWriteSize;
        private long prefilledBytes;
        private boolean playbackStarted;
        private int packetsToSkip;
        private byte[] firstSkipped;

        PcmWriter(AudioTrack audioTrack, int playbackStartThreshold) {
            this.audioTrack = audioTrack;
            this.playbackStartThreshold = playbackStartThreshold;
        }

        void write(ByteBuffer outputBuffer, MediaCodec.BufferInfo bufferInfo) throws IOException {
            outputGot++;
            outputBytes += bufferInfo.size;
            if (outputBuffer == null || bufferInfo.size <= 0) {
                return;
            }

            byte[] pcmData = new byte[bufferInfo.size];
            outputBuffer.position(bufferInfo.offset);
            outputBuffer.get(pcmData, 0, bufferInfo.size);

            if (packetsToSkip > 0) {
                packetsToSkip--;
                if (firstSkipped == null) {
                    firstSkipped = pcmData;
                }
                return;
            }
            if (firstSkipped != null) {
                // Avoid an audible click where the packets were removed
                crossfade(firstSkipped, pcmData);
                firstSkipped = null;
            }
            writePcm(pcmData);
        }

        /**
         * Pause the track once it has played everything. The next packets are buffered again before it restarts.
         */
        void pause() {
            if (playbackStarted) {
                audioTrack.pause();
                playbackStarted = false;
                prefilledBytes = 0;
            }
        }

        void writePcm(byte[] pcmData) throws IOException {
            int writeOffset = 0;
            while (writeOffset < pcmData.length) {
                int writeSize = pcmData.length - writeOffset;
                if (!playbackStarted) {
                    writeSize = (int) Math.min(writeSize, playbackStartThreshold - prefilledBytes);
                }
                int written = audioTrack.write(pcmData, writeOffset, writeSize);
                audioTrackWrites++;
                lastWriteResult = written;
                lastWriteSize = writeSize;
                if (written <= 0) {
                    if (written < 0) {
                        writeErrors++;
                    } else {
                        shortWrites++;
                    }
                    throw new IOException("Speaker: AudioTrack.write() returned " + written);
                }
                bytesWritten += written;
                if (written < writeSize) {
                    shortWrites++;
                }
                writeOffset += written;
                if (!playbackStarted) {
                    prefilledBytes += written;
                    if (prefilledBytes >= playbackStartThreshold) {
                        audioTrack.play();
                        playbackStarted = true;
                        Ln.i("Speaker: playing after prefill=" + prefilledBytes
                                + "/" + playbackStartThreshold + " bytes");
                    }
                }
            }
        }
    }

    private void stopReceiving() {
        stopped = true;
        closeInputStream();
        Thread receiver = thread;
        if (receiver != null) {
            receiver.interrupt();
        }
    }

    private void closeInputStream() {
        try {
            inputStream.close();
        } catch (IOException ignored) {
            // Ignore close failures during shutdown.
        }
    }

    private void wakePlayback() {
        Thread worker = playbackThread;
        if (worker != null) {
            worker.interrupt();
        }
    }

    private void joinPlayback() {
        Thread worker = playbackThread;
        if (worker == null) {
            return;
        }
        boolean interrupted = false;
        while (true) {
            try {
                worker.join();
                break;
            } catch (InterruptedException e) {
                interrupted = true;
                stopped = true;
                closeInputStream();
                wakePlayback();
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private static final class Packet {
        private final byte[] data;
        private final long ptsUs;

        Packet(byte[] data, long ptsUs) {
            this.data = data;
            this.ptsUs = ptsUs;
        }
    }

    private AudioTrack createAudioTrack(int bufferSize) {
        return new AudioTrack.Builder()
                .setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build())
                .setAudioFormat(new AudioFormat.Builder()
                        .setEncoding(ENCODING)
                        .setSampleRate(SAMPLE_RATE)
                        .setChannelMask(CHANNEL_CONFIG)
                        .build())
                .setBufferSizeInBytes(bufferSize)
                .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                .build();
    }

    private static String getRoutedDeviceSummary(AudioTrack audioTrack) {
        AudioDeviceInfo routedDevice = audioTrack.getRoutedDevice();
        return routedDevice == null ? "none" : routedDevice.getType() + ":" + routedDevice.getProductName();
    }

    private static int setBufferSizeInFrames(AudioTrack audioTrack, int frames) {
        int result = audioTrack.setBufferSizeInFrames(frames);
        return result > 0 ? result : audioTrack.getBufferSizeInFrames();
    }

    /**
     * Return the delay before a sample written now is heard, or -1 if unknown.
     */
    private static long getLatencyMs(AudioTrack audioTrack, long writtenFrames) {
        AudioTimestamp timestamp = new AudioTimestamp();
        if (!audioTrack.getTimestamp(timestamp)) {
            return -1;
        }
        long elapsedFrames = (System.nanoTime() - timestamp.nanoTime) * SAMPLE_RATE / 1_000_000_000L;
        return (writtenFrames - timestamp.framePosition - elapsedFrames) * 1000 / SAMPLE_RATE;
    }

    private static int readFully(InputStream in, byte[] buf, int off, int len) throws IOException {
        int totalRead = 0;
        while (totalRead < len) {
            int r = in.read(buf, off + totalRead, len - totalRead);
            if (r < 0) break;
            totalRead += r;
        }
        return totalRead;
    }
}
