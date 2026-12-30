package ru.wormix.bombix.server.protocol;

import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.ByteToMessageDecoder;

import java.util.List;
import java.util.logging.Logger;

/**
 * Reads 7-byte Bombix headers from the TLS/WebSocket byte stream, waits for the full body and
 * verifies the trailing MD5 signature of signed commands (Login, LoginByProfileStringId, Connect).
 */
public final class CommandDecoder extends ByteToMessageDecoder {
    private static final Logger LOG = Logger.getLogger(CommandDecoder.class.getName());
    private static final byte[] EMPTY = new byte[0];

    private final String secretKey;
    private final int maxBodyLength;

    public CommandDecoder(String secretKey, int maxBodyLength) {
        this.secretKey = secretKey;
        this.maxBodyLength = maxBodyLength;
    }

    @Override
    protected void decode(ChannelHandlerContext ctx, ByteBuf in, List<Object> out) {
        while (in.readableBytes() >= FrameHeader.HEADER_LENGTH) {
            in.markReaderIndex();
            FrameHeader header;
            try {
                header = FrameHeader.decode(in);
            } catch (ProtocolException e) {
                LOG.warning("Invalid frame header from " + ctx.channel().remoteAddress() + ": " + e.getMessage());
                ctx.close();
                return;
            }
            if (header.length() > maxBodyLength) {
                LOG.warning("Frame body too large (" + header.length() + " bytes) from " + ctx.channel().remoteAddress());
                ctx.close();
                return;
            }
            if (in.readableBytes() < header.length()) {
                LOG.fine("<- partial frame: commandId=" + header.commandId() + ", length=" + header.length()
                        + ", have=" + in.readableBytes());
                in.resetReaderIndex();
                return;
            }

            byte[] body = new byte[header.length()];
            in.readBytes(body);

            boolean signed = Command.isSignedRequest(header.commandId());
            boolean signatureValid = true;
            if (signed) {
                signatureValid = FrameCodec.verifySignature(body, secretKey);
            }
            LOG.info("<- frame: commandId=" + header.commandId() + " (" + Command.name(header.commandId())
                    + "), length=" + header.length()
                    + ", signature=" + (!signed ? "unsigned" : (signatureValid ? "OK" : "FAILED")));
            LOG.fine("   raw header: flags=0x" + Integer.toHexString(header.flags())
                    + ", word=0x" + Integer.toHexString(header.word())
                    + ", dword=0x" + Long.toHexString(header.dword()));

            byte[] payload = body;
            if (signed) {
                payload = signatureValid ? FrameCodec.stripSignature(body) : EMPTY;
            }
            out.add(new IncomingCommand(header.commandId(), payload, signed, signatureValid));
        }
    }
}
