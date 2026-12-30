package ru.wormix.bombix.server;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.ssl.SslContext;
import ru.wormix.bombix.server.pvp.PvpServer;
import ru.wormix.bombix.server.store.ClanStore;
import ru.wormix.bombix.server.store.ProfileStore;

import java.net.InetSocketAddress;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;

/** Owns the Netty server lifecycle; reusable from tests. */
public final class BombixServer implements AutoCloseable {
    private static final Logger LOG = Logger.getLogger(BombixServer.class.getName());

    private final ServerConfig config;
    private final SslContext sslContext;
    private final ProfileStore profiles;
    private final ClanStore clans;
    private EventLoopGroup bossGroup;
    private EventLoopGroup workerGroup;
    private Channel serverChannel;
    private PvpServer pvpServer;

    public BombixServer(ServerConfig config) throws Exception {
        this.config = config;
        this.sslContext = TlsContextFactory.create(config);
        this.profiles = new ProfileStore(config.playersDir());
        this.clans = new ClanStore(config.clansDir());
    }

    /** Binds the listening socket and returns the bind future. */
    public ChannelFuture start() {
        LOG.info("Binding WSS server to " + config.host() + ":" + config.port() + " ...");
        bossGroup = new NioEventLoopGroup(1);
        workerGroup = new NioEventLoopGroup();
        ServerBootstrap bootstrap = new ServerBootstrap()
                .group(bossGroup, workerGroup)
                .channel(NioServerSocketChannel.class)
                .option(ChannelOption.SO_BACKLOG, 128)
                .childOption(ChannelOption.TCP_NODELAY, true)
                .childOption(ChannelOption.SO_KEEPALIVE, true)
                .childHandler(new WssChannelInitializer(config, sslContext, profiles, clans));
        ChannelFuture future;
        try {
            future = bootstrap.bind(config.host(), config.port()).syncUninterruptibly();
        } catch (RuntimeException e) {
            LOG.log(Level.SEVERE, "Bind FAILED for " + config.host() + ":" + config.port()
                    + " (port busy or access denied?)", e);
            throw e;
        }
        serverChannel = future.channel();
        LOG.info("Bind OK: localAddress=" + serverChannel.localAddress() + ", path=" + config.websocketPath());
        if (config.pvpPort() >= 0) {
            // PvP (battle) TCP server on pvp.port (default 60802): starts super-boss (heroic) fights.
            pvpServer = new PvpServer(config.host(), config.pvpPort(), config.secretKey(), profiles, clans);
            pvpServer.start();
        } else {
            LOG.info("PvP (battle) TCP server is disabled (pvp.port=" + config.pvpPort() + ")");
        }
        return future;
    }

    /** Actual bound PvP (battle) TCP port, or -1 when disabled. */
    public int pvpPort() {
        return pvpServer == null ? -1 : pvpServer.port();
    }

    /** Actual bound port (useful when config port is 0). */
    public int port() {
        if (serverChannel == null) {
            throw new IllegalStateException("Server is not started");
        }
        return ((InetSocketAddress) serverChannel.localAddress()).getPort();
    }

    /** Blocks until the listening channel is closed. */
    public void awaitClose() {
        if (serverChannel != null) {
            serverChannel.closeFuture().syncUninterruptibly();
        }
    }

    @Override
    public void close() {
        if (pvpServer != null) {
            pvpServer.close();
            pvpServer = null;
        }
        if (serverChannel != null) {
            serverChannel.close().syncUninterruptibly();
        }
        if (bossGroup != null) {
            bossGroup.shutdownGracefully(0, 100, TimeUnit.MILLISECONDS).syncUninterruptibly();
        }
        if (workerGroup != null) {
            workerGroup.shutdownGracefully(0, 100, TimeUnit.MILLISECONDS).syncUninterruptibly();
        }
    }
}
