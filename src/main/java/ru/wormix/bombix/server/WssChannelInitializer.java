package ru.wormix.bombix.server;

import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.socket.SocketChannel;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.handler.codec.http.websocketx.WebSocketServerProtocolConfig;
import io.netty.handler.codec.http.websocketx.WebSocketServerProtocolHandler;
import io.netty.handler.ssl.SslContext;
import ru.wormix.bombix.server.protocol.BinaryFrameDecoder;
import ru.wormix.bombix.server.protocol.CommandDecoder;
import ru.wormix.bombix.server.store.ClanStore;
import ru.wormix.bombix.server.store.ProfileStore;

/** TLS + HTTP + WebSocket + Bombix command pipeline. */
public final class WssChannelInitializer extends ChannelInitializer<SocketChannel> {
    public static final int MAX_FRAME_BYTES = 1024 * 1024;
    private static final int MAX_HTTP_CONTENT_BYTES = 64 * 1024;

    private final ServerConfig config;
    private final SslContext sslContext;
    private final ProfileStore profiles;
    private final ClanStore clans;

    public WssChannelInitializer(ServerConfig config, SslContext sslContext, ProfileStore profiles, ClanStore clans) {
        this.config = config;
        this.sslContext = sslContext;
        this.profiles = profiles;
        this.clans = clans;
    }

    @Override
    protected void initChannel(SocketChannel ch) {
        ChannelPipeline pipeline = ch.pipeline();
        pipeline.addLast("ssl", sslContext.newHandler(ch.alloc()));
        pipeline.addLast("http", new HttpServerCodec());
        pipeline.addLast("http-aggregator", new HttpObjectAggregator(MAX_HTTP_CONTENT_BYTES));

        WebSocketServerProtocolConfig wsConfig = WebSocketServerProtocolConfig.newBuilder()
                .websocketPath(config.websocketPath())
                .subprotocols(config.subprotocol())
                .checkStartsWith(false)
                .maxFramePayloadLength(MAX_FRAME_BYTES)
                .allowExtensions(false)
                .build();
        pipeline.addLast("websocket", new WebSocketServerProtocolHandler(wsConfig));
        pipeline.addLast("websocket-binary", new BinaryFrameDecoder());
        pipeline.addLast("command-decoder", new CommandDecoder(config.secretKey(), MAX_FRAME_BYTES));
        pipeline.addLast("session", new SessionHandler(config.secretKey(), profiles, clans));
    }
}
