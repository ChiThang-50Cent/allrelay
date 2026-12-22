package com.genymobile.scrcpy.audio;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

public class AudioReversePlaybackTest {

    @Test
    public void testValidOpusHeadRequiresHeaderVersionAndChannels() {
        byte[] opusHead = {
                'O', 'p', 'u', 's', 'H', 'e', 'a', 'd',
                1, 2, 0, 0, 0, 0, 0, 0, 0, 0, 0,
        };

        assertTrue(AudioReversePlayback.isValidOpusHead(opusHead));

        opusHead[0] = 'X';
        assertFalse(AudioReversePlayback.isValidOpusHead(opusHead));
        opusHead[0] = 'O';
        opusHead[8] = 0;
        assertFalse(AudioReversePlayback.isValidOpusHead(opusHead));
        opusHead[8] = 1;
        opusHead[9] = 0;
        assertFalse(AudioReversePlayback.isValidOpusHead(opusHead));
        assertFalse(AudioReversePlayback.isValidOpusHead(new byte[18]));
        assertFalse(AudioReversePlayback.isValidOpusHead(null));
    }

    @Test
    public void testNativeOrderLongCsdContainsExpectedValue() {
        long value = 6_500_000L;

        ByteBuffer csd = AudioReversePlayback.createNativeOrderLongCsd(value);

        assertEquals(0, csd.position());
        assertEquals(8, csd.remaining());
        assertEquals(value, csd.duplicate().order(ByteOrder.nativeOrder()).getLong());
    }

    @Test
    public void testStandingQueueSkipsOnlyPermanentBacklog() {
        AudioReversePlayback.StandingQueue queue = new AudioReversePlayback.StandingQueue();
        int window = AudioReversePlayback.StandingQueue.WINDOW_PACKETS;

        // A burst which is absorbed within the window must not be skipped
        for (int i = 0; i < window; ++i) {
            assertEquals(0, queue.update(Math.max(0, 10 - i)));
        }

        // The queue never goes below 24 packets
        for (int i = 0; i < window - 1; ++i) {
            assertEquals(0, queue.update(24 + i % 2));
        }
        assertEquals(24, queue.update(25));

        // The previous window is forgotten
        for (int i = 0; i < window; ++i) {
            assertEquals(0, queue.update(0));
        }
    }

    @Test
    public void testCrossfadeIsContinuousAtBothEnds() {
        int frames = 960;
        ByteBuffer from = ByteBuffer.allocate(frames * 4).order(ByteOrder.LITTLE_ENDIAN);
        ByteBuffer to = ByteBuffer.allocate(frames * 4).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < frames; ++i) {
            from.putShort((short) 32767).putShort((short) -32768);
            to.putShort((short) -32768).putShort((short) 32767);
        }

        AudioReversePlayback.crossfade(from.array(), to.array());

        assertEquals(32767, to.getShort(0));
        assertEquals(-32768, to.getShort(2));
        assertEquals(0, to.getShort(frames * 2), 1);
        assertEquals(-32768, to.getShort((frames - 1) * 4), 70);
        assertEquals(32767, to.getShort((frames - 1) * 4 + 2), 70);
    }
}
