/*
 * Copyright (C) 2018 Genymobile
 * Copyright (C) 2018-2026 Romain Vimont
 *
 * This file comes from scrcpy 5.2 <https://github.com/Genymobile/scrcpy>, and has been modified for AllRelay.
 * Licensed under the Apache License, Version 2.0 (see daemon/LICENSE).
 */
package com.allrelay.daemon.device;

import com.allrelay.daemon.model.Codec;
import com.allrelay.daemon.model.StreamId;

import android.media.MediaCodec;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

/**
 * Write the encoded packets of a stream to its socket, with the AllRelay framing.
 */
public final class WifiStreamer {

    private static final long PACKET_FLAG_SESSION = 1L << 63;
    private static final long PACKET_FLAG_CONFIG = 1L << 62;
    private static final long PACKET_FLAG_KEY_FRAME = 1L << 61;

    // Header: [stream_id (4)] [pts+flags (8)] [packet_size (4)] = 16 bytes
    private static final int HEADER_SIZE = 16;

    private final OutputStream outputStream;
    private final Codec codec;
    private final StreamId streamId;

    // Reused for each packet: the header and the payload must be sent by a single write, because TCP_NODELAY is enabled
    private byte[] packetBuffer = new byte[64 * 1024];

    public WifiStreamer(OutputStream outputStream, Codec codec, StreamId streamId) {
        this.outputStream = outputStream;
        this.codec = codec;
        this.streamId = streamId;
    }

    public Codec getCodec() {
        return codec;
    }

    /**
     * Write the codec id, as the first packet of the stream.
     */
    public void writeCodecId() throws IOException {
        ByteBuffer buffer = ByteBuffer.allocate(4);
        buffer.putInt(codec.getId());
        buffer.flip();
        // Send codec ID as metadata, not config (config flag triggers
        // Opus header validation which expects 16+ byte OpusHead packet).
        writePacket(buffer, 0, false, false);
    }

    public void writeDisableStream(boolean error) throws IOException {
        byte[] code = new byte[4];
        if (error) {
            code[3] = 1;
        }
        outputStream.write(code);
        outputStream.flush();
    }

    private void writePacket(ByteBuffer buffer, long pts, boolean config, boolean keyFrame) throws IOException {
        if (config && codec == Codec.OPUS) {
            fixOpusConfigPacket(buffer);
        }

        int size = buffer.remaining();
        if (packetBuffer.length < HEADER_SIZE + size) {
            packetBuffer = new byte[HEADER_SIZE + size];
        }
        putFrameMeta(size, pts, config, keyFrame);
        buffer.get(packetBuffer, HEADER_SIZE, size);
        outputStream.write(packetBuffer, 0, HEADER_SIZE + size);
        outputStream.flush();
    }

    public void writePacket(ByteBuffer codecBuffer, MediaCodec.BufferInfo bufferInfo) throws IOException {
        long pts = bufferInfo.presentationTimeUs;
        boolean config = (bufferInfo.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
        boolean keyFrame = (bufferInfo.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;

        // MediaCodec output buffers may expose a larger backing buffer than the
        // actual encoded packet. Restrict position/limit to the valid slice,
        // otherwise we may send garbage bytes before/after the encoded frame.
        ByteBuffer packet = codecBuffer.duplicate();
        packet.position(bufferInfo.offset);
        packet.limit(bufferInfo.offset + bufferInfo.size);

        writePacket(packet.slice(), pts, config, keyFrame);
    }

    public void writeSessionMeta(int width, int height) throws IOException {
        ByteBuffer headerBuffer = ByteBuffer.wrap(packetBuffer, 0, HEADER_SIZE);

        // Write stream_id (4 bytes)
        headerBuffer.putInt(streamId.getId());
        // Write pts+flags with session flag (8 bytes, but only 4 used here)
        headerBuffer.putInt((int) (PACKET_FLAG_SESSION >> 32));
        // Write width (4 bytes) and height (4 bytes)
        headerBuffer.putInt(width);
        headerBuffer.putInt(height);
        outputStream.write(packetBuffer, 0, HEADER_SIZE);
        outputStream.flush();
    }

    private void putFrameMeta(int packetSize, long pts, boolean config, boolean keyFrame) {
        ByteBuffer headerBuffer = ByteBuffer.wrap(packetBuffer, 0, HEADER_SIZE);

        // Write stream_id (4 bytes)
        headerBuffer.putInt(streamId.getId());

        long ptsAndFlags;
        if (config) {
            ptsAndFlags = PACKET_FLAG_CONFIG;
        } else {
            ptsAndFlags = pts;
            if (keyFrame) {
                ptsAndFlags |= PACKET_FLAG_KEY_FRAME;
            }
        }

        // Write pts+flags (8 bytes)
        headerBuffer.putLong(ptsAndFlags);
        // Write packet_size (4 bytes)
        headerBuffer.putInt(packetSize);
    }

    private static void fixOpusConfigPacket(ByteBuffer buffer) throws IOException {
        if (buffer.remaining() < 16) {
            throw new IOException("Not enough data in OPUS config packet");
        }

        final byte[] opusHeaderId = {'A', 'O', 'P', 'U', 'S', 'H', 'D', 'R'};
        byte[] idBuffer = new byte[8];
        buffer.get(idBuffer);
        if (!Arrays.equals(idBuffer, opusHeaderId)) {
            throw new IOException("OPUS header not found");
        }

        buffer.order(ByteOrder.nativeOrder());
        long sizeLong = buffer.getLong();
        if (sizeLong < 0 || sizeLong >= 0x7FFFFFFF) {
            throw new IOException("Invalid block size in OPUS header: " + sizeLong);
        }

        int size = (int) sizeLong;
        if (buffer.remaining() < size) {
            throw new IOException("Not enough data in OPUS header (invalid size: " + size + ")");
        }

        buffer.limit(buffer.position() + size);
    }
}
