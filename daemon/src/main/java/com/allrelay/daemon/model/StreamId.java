package com.allrelay.daemon.model;

/**
 * Identifies the type of stream in the AllRelay multi-stream protocol.
 *
 * The stream ID is written as the first 4 bytes of each packet header,
 * allowing the client to identify which stream a packet belongs to.
 *
 * Header format (16 bytes):
 *   [stream_id (4)] [pts+flags (8)] [packet_size (4)]
 */
public enum StreamId {
    SCREEN(1),
    CAMERA(2),
    MIC(3),
    SPEAKER(4);

    private final int id;

    StreamId(int id) {
        this.id = id;
    }

    public int getId() {
        return id;
    }
}
