package ru.wormix.bombix.server;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.Logger;

/** Entry point: java -jar wormix-steam-server.jar [--config config.properties]. */
public final class ServerMain {
    static {
        System.setProperty("java.util.logging.SimpleFormatter.format", "%1$tF %1$tT %4$s %3$s: %5$s%6$s%n");
        // JUL FINE is what Netty's JdkLogger prints as DEBUG; ConsoleHandler must allow FINE as well.
        Logger root = Logger.getLogger("");
        for (Handler handler : root.getHandlers()) {
            handler.setLevel(Level.ALL);
        }
        root.setLevel(Level.INFO);
        Logger.getLogger("ru.wormix.bombix").setLevel(Level.FINE);
        Logger.getLogger("io.netty.handler.ssl").setLevel(Level.FINE);
        Logger.getLogger("io.netty.handler.codec.http.websocketx").setLevel(Level.FINE);
    }

    private static final Logger LOG = Logger.getLogger(ServerMain.class.getName());

    private ServerMain() {
    }

    public static void main(String[] args) throws Exception {
        Path configPath = resolveConfigPath(args);
        ServerConfig config = ServerConfig.load(configPath);
        LOG.info("Config: " + configPath.toAbsolutePath() + " (host=" + config.host() + ", port=" + config.port()
                + ", path=" + config.websocketPath() + ", subprotocol=" + config.subprotocol()
                + ", keystore=" + config.keystorePath() + ", players=" + config.playersDir() + ")");
        LOG.info("Netty DEBUG logging enabled for io.netty.handler.ssl and io.netty.handler.codec.http.websocketx");
        try (BombixServer server = new BombixServer(config)) {
            server.start();
            LOG.info("Wormix Steam (Bombix) WSS server is listening on wss://" + config.host() + ":" + server.port()
                    + config.websocketPath() + " (subprotocol: " + config.subprotocol() + ")");
            server.awaitClose();
        }
    }

    static Path resolveConfigPath(String[] args) {
        for (int i = 0; i < args.length; i++) {
            if ("--config".equals(args[i]) && i + 1 < args.length) {
                return Paths.get(args[i + 1]);
            }
            if (args[i].startsWith("--config=")) {
                return Paths.get(args[i].substring("--config=".length()));
            }
        }
        String sysProp = System.getProperty("wormix.config");
        if (sysProp != null && !sysProp.isBlank()) {
            return Paths.get(sysProp);
        }
        return Paths.get("config.properties");
    }
}
