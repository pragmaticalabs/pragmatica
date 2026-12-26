package org.pragmatica.serialization;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.pragmatica.serialization.FrameworkCodecs.frameworkCodecs;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/// Each reader of a length-prefixed value refuses a length or count that the rest of the frame cannot hold, or that is
/// negative, with the ordinary typed decode failure.
class AnnouncedLengthRefusalTest {
    private static final int[] REFUSED = {1_000_000, -1};

    private final SliceCodec codec = frameworkCodecs();

    @Test
    void read_stringLengthBeyondTheFrame_isRefused() {
        assertRefused("", "String length");
    }

    @Test
    void read_byteArrayLengthBeyondTheFrame_isRefused() {
        assertRefused(new byte[0], "Byte array length");
    }

    @Test
    void read_listCountBeyondTheFrame_isRefused() {
        assertRefused(List.of(), "List count");
    }

    @Test
    void read_setCountBeyondTheFrame_isRefused() {
        assertRefused(Set.of(), "Set count");
    }

    @Test
    void read_mapCountBeyondTheFrame_isRefused() {
        assertRefused(Map.of(), "Map count");
    }

    @Test
    void read_mapCountAtHalfOfTheBytesLeft_isRead() {
        var written = Unpooled.buffer();
        var map = Map.of(true, false, false, true);

        codec.write(written, map);

        assertEquals(map, codec.read(written));
    }

    @Test
    void read_mapCountOneAboveHalfOfTheBytesLeft_isRefused() {
        var frame = announcing(Map.of(), 3);

        for (var element : List.of(true, false, false, true)) {
            codec.write(frame, element);
        }

        var thrown = assertThrows(IllegalArgumentException.class, () -> codec.read(frame));

        assertTrue(thrown.getMessage().contains("Map count 3"), thrown.getMessage());
    }

    private void assertRefused(Object empty, String subject) {
        for (var length : REFUSED) {
            var frame = announcing(empty, length);
            var thrown = assertThrows(IllegalArgumentException.class, () -> codec.read(frame));

            assertTrue(thrown.getMessage().contains(subject + " " + length), thrown.getMessage());
        }
    }

    /// The frame of an empty value, its trailing zero length replaced by `length`.
    private ByteBuf announcing(Object empty, int length) {
        var written = Unpooled.buffer();

        codec.write(written, empty);

        var frame = written.writerIndex(written.writerIndex() - 1);

        SliceCodec.writeCompact(frame, length);

        return frame;
    }
}
