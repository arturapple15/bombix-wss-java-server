package ru.wormix.bombix.server.protocol;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.concurrent.ThreadLocalRandom;

/** Encodes command frames and computes/verifies the MD5(body + secretKey) signature. */
public final class FrameCodec {
    public static final int MD5_LENGTH = 16;

    private FrameCodec() {
    }

    /**
     * Builds a complete frame (7-byte header + body) with fresh random bits, like the client's §_-P29§.
     * The returned buffer is owned by the caller.
     */
    public static ByteBuf encode(int commandId, byte[] body) {
        if (commandId < 0 || commandId > FrameHeader.MAX_COMMAND_ID) {
            throw new IllegalArgumentException("commandId out of range: " + commandId);
        }
        if (body.length > FrameHeader.MAX_LENGTH) {
            throw new IllegalArgumentException("body too large: " + body.length);
        }
        ThreadLocalRandom random = ThreadLocalRandom.current();
        int flags = FrameHeader.REQUIRED_FLAGS;
        int word = commandId;
        long dword = body.length;

        if (random.nextBoolean()) {
            flags |= FrameHeader.FLAG_WORD_RANDOM;
        } else {
            word |= FrameHeader.WORD_RANDOM_BIT;
        }
        if (random.nextBoolean()) {
            flags |= FrameHeader.FLAG_DWORD_RANDOM_A;
        } else {
            dword |= FrameHeader.DWORD_RANDOM_BIT_A;
        }
        if (random.nextBoolean()) {
            flags |= FrameHeader.FLAG_DWORD_RANDOM_B;
        } else {
            dword |= FrameHeader.DWORD_RANDOM_BIT_B;
        }

        ByteBuf buf = Unpooled.buffer(FrameHeader.HEADER_LENGTH + body.length);
        buf.writeByte(flags);
        buf.writeShort(word);
        buf.writeInt((int) dword);
        buf.writeBytes(body);
        return buf;
    }

    /** MD5(body + secretKey), where the key is appended as raw UTF-8 bytes. */
    public static byte[] sign(byte[] body, String secretKey) {
        MessageDigest md5 = newMd5();
        md5.update(body);
        md5.update(secretKey.getBytes(StandardCharsets.UTF_8));
        return md5.digest();
    }

    /** Returns body followed by its 16-byte signature. */
    public static byte[] withSignature(byte[] body, String secretKey) {
        byte[] signature = sign(body, secretKey);
        byte[] signed = Arrays.copyOf(body, body.length + MD5_LENGTH);
        System.arraycopy(signature, 0, signed, body.length, MD5_LENGTH);
        return signed;
    }

    /** Checks that the last 16 bytes of {@code signedBody} equal MD5(rest + secretKey). */
    public static boolean verifySignature(byte[] signedBody, String secretKey) {
        if (signedBody.length < MD5_LENGTH) {
            return false;
        }
        int bodyLength = signedBody.length - MD5_LENGTH;
        byte[] expected = sign(Arrays.copyOf(signedBody, bodyLength), secretKey);
        byte[] actual = Arrays.copyOfRange(signedBody, bodyLength, signedBody.length);
        return MessageDigest.isEqual(expected, actual);
    }

    /** Returns the body without its trailing 16-byte signature. */
    public static byte[] stripSignature(byte[] signedBody) {
        if (signedBody.length < MD5_LENGTH) {
            throw new ProtocolException("Signed body is shorter than " + MD5_LENGTH + " bytes");
        }
        return Arrays.copyOf(signedBody, signedBody.length - MD5_LENGTH);
    }

    private static MessageDigest newMd5() {
        try {
            return MessageDigest.getInstance("MD5");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("MD5 is not available", e);
        }
    }
}
