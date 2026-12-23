package com.allrelay.daemon.model;

/**
 * Identifies the type of stream in the AllRelay multi-stream protocol.
 *
 * The client sends the stream ID (1 byte) as soon as it is connected, to choose the stream of this connection.
 *
 * The stream ID is also written as the first 4 bytes of each packet header (the control stream has no packet header).
 *
 * Header format (16 bytes):
 *   [stream_id (4)] [pts+flags (8)] [packet_size (4)]
 */
public enum StreamId {
    SCREEN(1),
    CAMERA(2),
    MIC(3),
    SPEAKER(4),
    CONTROL(5);

    private final int id;

    StreamId(int id) {
        this.id = id;
    }

    public int getId() {
        return id;
    }
}
