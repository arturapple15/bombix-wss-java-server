package ru.wormix.bombix.server;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Properties;

/** Immutable server settings loaded from config.properties. */
public final class ServerConfig {
    public static final String DEFAULT_WS_PATH = "/wormix-steam-1.0/wss/";
    public static final String DEFAULT_SUBPROTOCOL = "wormix-steam-1.0";
    /** PvP (battle) TCP port: the Steam client connects to 127.0.0.1:60802 (config.§_-O1V§.§_-qV§). 0 = ephemeral, &lt;0 = off. */
    public static final int DEFAULT_PVP_PORT = 60802;
    private static final String PLACEHOLDER_PREFIX = "CHANGE_ME";

    private final String host;
    private final int port;
    private final String secretKey;
    private final Path keystorePath;
    private final String keystorePassword;
    private final String websocketPath;
    private final String subprotocol;
    private final Path playersDir;
    private final Path clansDir;
    private final int pvpPort;

    private ServerConfig(String host, int port, String secretKey, Path keystorePath, String keystorePassword,
                         String websocketPath, String subprotocol, Path playersDir, Path clansDir, int pvpPort) {
        this.host = host;
        this.port = port;
        this.secretKey = secretKey;
        this.keystorePath = keystorePath;
        this.keystorePassword = keystorePassword;
        this.websocketPath = websocketPath;
        this.subprotocol = subprotocol;
        this.playersDir = playersDir;
        this.clansDir = clansDir;
        this.pvpPort = pvpPort;
    }

    public static ServerConfig load(Path file) throws IOException {
        if (!Files.isRegularFile(file)) {
            throw new IOException("Config file not found: " + file.toAbsolutePath()
                    + " (copy config.properties.example to config.properties and set secretKey)");
        }
        Properties props = new Properties();
        try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            props.load(reader);
        }

        String host = props.getProperty("host", "0.0.0.0").trim();
        int port = parseInt(props, "port", "9443", 0, 65535);
        int pvpPort = parseInt(props, "pvp.port", String.valueOf(DEFAULT_PVP_PORT), -1, 65535);

        String secretKey = props.getProperty("secretKey", "").trim();
        if (secretKey.isEmpty() || secretKey.startsWith(PLACEHOLDER_PREFIX)) {
            throw new IllegalArgumentException("secretKey is not set in " + file.toAbsolutePath()
                    + " (copy config.properties.example to config.properties and fill in the real key)");
        }

        Path keystore = Paths.get(props.getProperty("tls.keystore", "certs/wormix.p12").trim());
        if (!keystore.isAbsolute()) {
            Path baseDir = file.toAbsolutePath().getParent();
            keystore = baseDir.resolve(keystore).normalize();
        }
        String keystorePassword = props.getProperty("tls.keystorePassword", "changeit").trim();
        if (keystorePassword.length() < 6) {
            throw new IllegalArgumentException("tls.keystorePassword must be at least 6 characters (keytool requirement)");
        }

        String websocketPath = props.getProperty("websocket.path", DEFAULT_WS_PATH).trim();
        if (websocketPath.isEmpty()) {
            websocketPath = DEFAULT_WS_PATH;
        }
        if (!websocketPath.startsWith("/")) {
            websocketPath = "/" + websocketPath;
        }
        if (!websocketPath.endsWith("/")) {
            websocketPath = websocketPath + "/";
        }
        String subprotocol = props.getProperty("websocket.subprotocol", DEFAULT_SUBPROTOCOL).trim();

        Path playersDir = Paths.get(props.getProperty("players.dir", "players").trim());
        if (!playersDir.isAbsolute()) {
            playersDir = file.toAbsolutePath().getParent().resolve(playersDir).normalize();
        }

        Path clansDir = Paths.get(props.getProperty("clans.dir", "clans").trim());
        if (!clansDir.isAbsolute()) {
            clansDir = file.toAbsolutePath().getParent().resolve(clansDir).normalize();
        }

        return new ServerConfig(host, port, secretKey, keystore, keystorePassword, websocketPath, subprotocol,
                playersDir.toAbsolutePath().normalize(), clansDir.toAbsolutePath().normalize(), pvpPort);
    }

    private static int parseInt(Properties props, String key, String defaultValue, int min, int max) {
        String raw = props.getProperty(key, defaultValue).trim();
        int value;
        try {
            value = Integer.parseInt(raw);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Property " + key + " is not a number: " + raw);
        }
        if (value < min || value > max) {
            throw new IllegalArgumentException("Property " + key + " out of range [" + min + ".." + max + "]: " + value);
        }
        return value;
    }

    public String host() {
        return host;
    }

    public int port() {
        return port;
    }

    public String secretKey() {
        return secretKey;
    }

    public Path keystorePath() {
        return keystorePath;
    }

    public String keystorePassword() {
        return keystorePassword;
    }

    public String websocketPath() {
        return websocketPath;
    }

    public String subprotocol() {
        return subprotocol;
    }

    /** Directory with players/&lt;profileId&gt;.json saves (players.dir, relative to the config file). */
    public Path playersDir() {
        return playersDir;
    }

    /** Directory with clans/&lt;clanId&gt;.json saves (clans.dir, relative to the config file). */
    public Path clansDir() {
        return clansDir;
    }

    /** PvP battle TCP port (pvp.port, default 60802; 0 = ephemeral, negative = PvP server off). */
    public int pvpPort() {
        return pvpPort;
    }
}
