package ru.wormix.bombix.server.protocol;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FrameCodecTest {
    private static final String KEY = "test-secret-key";

    @Test
    void signatureIsMd5OfBodyPlusKeyAndIsAppended() throws Exception {
        byte[] body = "hello".getBytes(StandardCharsets.UTF_8);
        byte[] signed = FrameCodec.withSignature(body, KEY);

        assertEquals(body.length + FrameCodec.MD5_LENGTH, signed.length);
        MessageDigest md5 = MessageDigest.getInstance("MD5");
        md5.update(body);
        md5.update(KEY.getBytes(StandardCharsets.UTF_8));
        byte[] expected = md5.digest();
        byte[] actual = new byte[16];
        System.arraycopy(signed, body.length, actual, 0, 16);

        assertArrayEquals(expected, actual);
        assertTrue(FrameCodec.verifySignature(signed, KEY));
        assertArrayEquals(body, FrameCodec.stripSignature(signed));
    }

    @Test
    void signatureOfEmptyBodyIsRawMd5() throws Exception {
        byte[] signed = FrameCodec.withSignature(new byte[0], "k");
        assertEquals(16, signed.length);
        assertArrayEquals(MessageDigest.getInstance("MD5").digest("k".getBytes(StandardCharsets.UTF_8)), signed);
        assertTrue(FrameCodec.verifySignature(signed, "k"));
        assertEquals(0, FrameCodec.stripSignature(signed).length);
    }

    @Test
    void signatureCheckFailsForTamperedBodyKeyOrShortInput() {
        byte[] signed = FrameCodec.withSignature(new byte[]{1, 2, 3}, KEY);

        assertFalse(FrameCodec.verifySignature(signed, "other-key"));
        assertFalse(FrameCodec.verifySignature(new byte[15], KEY));
        assertFalse(FrameCodec.verifySignature(new byte[0], KEY));
        assertFalse(FrameCodec.verifySignature(new byte[16], KEY));

        byte[] tamperedBody = signed.clone();
        tamperedBody[0] ^= 0x01;
        assertFalse(FrameCodec.verifySignature(tamperedBody, KEY));

        byte[] tamperedSignature = signed.clone();
        tamperedSignature[tamperedSignature.length - 1] ^= 0x01;
        assertFalse(FrameCodec.verifySignature(tamperedSignature, KEY));
    }
}
