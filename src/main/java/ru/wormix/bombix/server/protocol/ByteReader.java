package ru.wormix.bombix.server.protocol;

import java.nio.charset.StandardCharsets;

/** Big-endian reader for command bodies. UTF strings are u16 byte length + UTF-8 bytes (not Java modified UTF). */
public final class ByteReader {
    private final byte[] data;
    private int pos;

    public ByteReader(byte[] data) {
        this.data = data;
    }

    public int remaining() {
        return data.length - pos;
    }

    public int u8() {
        need(1);
        return data[pos++] & 0xFF;
    }

    public int u16() {
        need(2);
        int value = ((data[pos] & 0xFF) << 8) | (data[pos + 1] & 0xFF);
        pos += 2;
        return value;
    }

    public int i32() {
        return (int) u32();
    }

    public long u32() {
        need(4);
        long value = ((long) (data[pos] & 0xFF) << 24)
                | ((long) (data[pos + 1] & 0xFF) << 16)
                | ((long) (data[pos + 2] & 0xFF) << 8)
                | (long) (data[pos + 3] & 0xFF);
        pos += 4;
        return value;
    }

    public String utf() {
        int length = u16();
        need(length);
        String value = new String(data, pos, length, StandardCharsets.UTF_8);
        pos += length;
        return value;
    }

    public void skip(int count) {
        need(count);
        pos += count;
    }

    private void need(int count) {
        if (count < 0 || remaining() < count) {
            throw new ProtocolException("Truncated body: need " + count + " byte(s), have " + remaining());
        }
    }
}
