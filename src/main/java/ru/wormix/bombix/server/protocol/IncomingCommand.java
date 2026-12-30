package ru.wormix.bombix.server.protocol;

/**
 * Decoded client command. For a valid signed command {@code payload} is the body without the
 * trailing 16-byte MD5 signature; for an unsigned command it is the whole body.
 */
public record IncomingCommand(int id, byte[] payload, boolean signed, boolean signatureValid) {
}
