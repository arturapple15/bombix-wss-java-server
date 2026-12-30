package ru.wormix.bombix.server.protocol;

import io.netty.buffer.ByteBuf;

/**
 * 7-byte Bombix frame header: flags:u8, word:u16, dword:u32 (big-endian).
 *
 * <p>Bits 0x57 of flags are always set. Three random bits are written in pairs, exactly one bit
 * of each pair must be set (otherwise the client's §_-P1P§ throws ArgumentError):
 * flags 0x80 / word 0x8000, flags 0x20 / dword 0x40000000, flags 0x08 / dword 0x80000000.
 *
 * <p>commandId = word &amp; 0x7FFF, length = dword &amp; 0x3FFFFFFF.
 */
public record FrameHeader(int flags, int word, long dword, int commandId, int length) {
    public static final int HEADER_LENGTH = 7;
    public static final int REQUIRED_FLAGS = 0x57;
    public static final int FLAG_WORD_RANDOM = 0x80;
    public static final int FLAG_DWORD_RANDOM_A = 0x20;
    public static final int FLAG_DWORD_RANDOM_B = 0x08;
    public static final int WORD_RANDOM_BIT = 0x8000;
    public static final long DWORD_RANDOM_BIT_A = 0x40000000L;
    public static final long DWORD_RANDOM_BIT_B = 0x80000000L;
    public static final int MAX_COMMAND_ID = 0x7FFF;
    public static final int MAX_LENGTH = 0x3FFFFFFF;

    /** Reads and validates one header from {@code in}; the reader index is advanced by 7 bytes. */
    public static FrameHeader decode(ByteBuf in) {
        if (in.readableBytes() < HEADER_LENGTH) {
            throw new ProtocolException("Not enough bytes for header: " + in.readableBytes());
        }
        int flags = in.readUnsignedByte();
        int word = in.readUnsignedShort();
        long dword = in.readUnsignedInt();

        if ((flags & REQUIRED_FLAGS) != REQUIRED_FLAGS) {
            throw new ProtocolException("Header flags 0x" + Integer.toHexString(flags) + " miss required bits 0x57");
        }
        if (((flags & FLAG_WORD_RANDOM) != 0) == ((word & WORD_RANDOM_BIT) != 0)) {
            throw new ProtocolException("Header random bit mismatch: flags 0x80 vs word 0x8000");
        }
        if (((flags & FLAG_DWORD_RANDOM_A) != 0) == ((dword & DWORD_RANDOM_BIT_A) != 0)) {
            throw new ProtocolException("Header random bit mismatch: flags 0x20 vs dword 0x40000000");
        }
        if (((flags & FLAG_DWORD_RANDOM_B) != 0) == ((dword & DWORD_RANDOM_BIT_B) != 0)) {
            throw new ProtocolException("Header random bit mismatch: flags 0x08 vs dword 0x80000000");
        }
        return new FrameHeader(flags, word, dword, word & MAX_COMMAND_ID, (int) (dword & MAX_LENGTH));
    }
}
