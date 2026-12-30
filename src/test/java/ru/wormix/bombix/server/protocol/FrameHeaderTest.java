package ru.wormix.bombix.server.protocol;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import org.junit.jupiter.api.Test;

import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class FrameHeaderTest {
    @Test
    void encodedHeaderHasValidRandomBitsAndRoundTrips() {
        Random random = new Random(42);
        for (int i = 0; i < 2000; i++) {
            int id = random.nextInt(FrameHeader.MAX_COMMAND_ID + 1);
            int length = random.nextInt(100_000);
            byte[] body = new byte[length];
            random.nextBytes(body);

            ByteBuf frame = FrameCodec.encode(id, body);
            try {
                assertEquals(FrameHeader.HEADER_LENGTH + length, frame.readableBytes());

                int flags = frame.getUnsignedByte(0);
                int word = frame.getUnsignedShort(1);
                long dword = frame.getUnsignedInt(3);
                assertEquals(0x57, flags & 0x57);
                assertNotEquals((flags & 0x80) != 0, (word & 0x8000) != 0);
                assertNotEquals((flags & 0x20) != 0, (dword & 0x40000000L) != 0);
                assertNotEquals((flags & 0x08) != 0, (dword & 0x80000000L) != 0);

                FrameHeader header = FrameHeader.decode(frame);
                assertEquals(id, header.commandId());
                assertEquals(length, header.length());

                byte[] decoded = new byte[length];
                frame.readBytes(decoded);
                assertArrayEquals(body, decoded);
            } finally {
                frame.release();
            }
        }
    }

    @Test
    void acceptsPaddedBitsAndExtractsIdAndLength() {
        ByteBuf buf = Unpooled.buffer(7);
        try {
            // flags: 0x57 | 0x80 (word bit must be 0); word: commandId 0x1234, high bit 0;
            // dword: length 0x00ABCDEF, 0x40000000 clear (flags 0x20 set), 0x80000000 set.
            buf.writeByte(0x57 | 0x80 | 0x20)
                    .writeShort(0x1234)
                    .writeInt((int) (0x80000000L | 0x00ABCDEFL));
            FrameHeader header = FrameHeader.decode(buf);
            assertEquals(0x1234, header.commandId());
            assertEquals(0x00ABCDEF, header.length());
            assertEquals(0, buf.readableBytes());
        } finally {
            buf.release();
        }
    }

    @Test
    void rejectsMissingRequiredFlags() {
        assertDecodeFails(0x00, 0x0000, 0x00000000L);
        assertDecodeFails(0x57 & ~0x40, 0x0000, 0xC0000000L);
    }

    @Test
    void rejectsMismatchedRandomBits() {
        // both bits unset
        assertDecodeFails(0x57, 0x0000, 0x00000000L);
        // both bits set
        assertDecodeFails(0x57 | 0x80, 0x8000, 0xC0000000L | 0x08L);
        assertDecodeFails(0x57 | 0x80 | 0x20 | 0x08, 0x8000, 0x00000000L);
        // one pair wrong, others fine
        assertDecodeFails(0x57 | 0x80 | 0x20, 0x0000, 0xC0000000L);
        assertDecodeFails(0x57 | 0x20, 0x0000, 0x40000000L | 0x80000000L);
        assertDecodeFails(0x57, 0x0001, 0x80000000L | 0x40000000L);
    }

    @Test
    void rejectsShortBuffer() {
        ByteBuf buf = Unpooled.wrappedBuffer(new byte[6]);
        try {
            assertThrows(ProtocolException.class, () -> FrameHeader.decode(buf));
        } finally {
            buf.release();
        }
    }

    private static void assertDecodeFails(int flags, int word, long dword) {
        ByteBuf buf = Unpooled.buffer(7);
        try {
            buf.writeByte(flags).writeShort(word).writeInt((int) dword);
            assertThrows(ProtocolException.class, () -> FrameHeader.decode(buf));
        } finally {
            buf.release();
        }
    }
}
