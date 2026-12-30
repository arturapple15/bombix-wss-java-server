package ru.wormix.bombix.server.pvp;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import ru.wormix.bombix.server.protocol.CommandDecoder;
import ru.wormix.bombix.server.store.ClanStore;
import ru.wormix.bombix.server.store.ProfileStore;

import java.net.InetSocketAddress;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Plain-TCP PvP (battle) server: the Steam client connects to PVP=127.0.0.1:60802 (config.§_-O1V§.§_-qV§) without TLS
 * or WebSocket and speaks the same framed, MD5-signed protocol as the main WSS server. Used to start super-boss
 * fights (CreateBattleRequest -> BattleCreated -> ReadyForBattle -> StarPvptBattle -> PvpStartTurn).
 */
public final class PvpServer implements AutoCloseable {
    private static final Logger LOG = Logger.getLogger(PvpServer.class.getName());
    private static final int MAX_FRAME_BYTES = 1024 * 1024;

    private final String host;
    private final int port;
    private final String secretKey;
    private final ProfileStore profiles;
    private final ClanStore clans;
    private final PvpBattleManager battleManager;
    private EventLoopGroup bossGroup;
    private EventLoopGroup workerGroup;
    private Channel serverChannel;

    public PvpServer(String host, int port, String secretKey, ProfileStore profiles, ClanStore clans) {
        this.host = host;
        this.port = port;
        this.secretKey = secretKey;
        this.profiles = profiles;
        this.clans = clans;
        this.battleManager = new PvpBattleManager(profiles, clans);
    }

    /** Binds the PvP listening socket (port 0 = ephemeral) and returns the bind future. */
    public ChannelFuture start() {
        LOG.info("Binding PvP (battle) TCP server to " + host + ":" + port + " ...");
        bossGroup = new NioEventLoopGroup(1);
        workerGroup = new NioEventLoopGroup();
        ServerBootstrap bootstrap = new ServerBootstrap()
                .group(bossGroup, workerGroup)
                .channel(NioServerSocketChannel.class)
                .option(ChannelOption.SO_BACKLOG, 64)
                .childOption(ChannelOption.TCP_NODELAY, true)
                .childOption(ChannelOption.SO_KEEPALIVE, true)
                .childHandler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(SocketChannel ch) {
                        ch.pipeline().addLast("command-decoder", new CommandDecoder(secretKey, MAX_FRAME_BYTES));
                        ch.pipeline().addLast("pvp-session", new PvpSessionHandler(secretKey, profiles, clans, battleManager));
                    }
                });
        ChannelFuture future;
        try {
            future = bootstrap.bind(host, port).syncUninterruptibly();
        } catch (RuntimeException e) {
            LOG.log(Level.SEVERE, "PvP bind FAILED for " + host + ":" + port + " (port busy or access denied?)", e);
            throw e;
        }
        serverChannel = future.channel();
        LOG.info("PvP bind OK: localAddress=" + serverChannel.localAddress());
        return future;
    }

    /** Actual bound PvP port (useful when config pvp.port is 0). */
    public int port() {
        if (serverChannel == null) {
            throw new IllegalStateException("PvP server is not started");
        }
        return ((InetSocketAddress) serverChannel.localAddress()).getPort();
    }

    @Override
    public void close() {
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
