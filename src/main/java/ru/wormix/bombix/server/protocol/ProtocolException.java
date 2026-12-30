package ru.wormix.bombix.server.protocol;

/** Thrown when a frame header or command body violates the Bombix wire format. */
public class ProtocolException extends RuntimeException {
    public ProtocolException(String message) {
        super(message);
    }
}
