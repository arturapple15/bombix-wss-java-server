package ru.wormix.bombix.server;

import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;

import javax.net.ssl.KeyManagerFactory;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.KeyStore;
import java.security.Security;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Logger;

/** Loads the PKCS12 keystore from the config; generates a self-signed one with keytool if missing. */
public final class TlsContextFactory {
    private static final Logger LOG = Logger.getLogger(TlsContextFactory.class.getName());

    private TlsContextFactory() {
    }

    /** Tokens removed from jdk.tls.disabledAlgorithms so the AIR client can negotiate TLSv1 + TLS_RSA_*. */
    private static final List<String> AIR_LEGACY_ALGORITHMS = List.of("TLSv1", "TLSv1.1", "TLS_RSA_*");

    public static SslContext create(ServerConfig config) throws Exception {
        allowLegacyTlsForAirClient();
        Path keystore = config.keystorePath();
        if (!Files.isRegularFile(keystore)) {
            generateSelfSigned(keystore, config.keystorePassword());
        }
        char[] password = config.keystorePassword().toCharArray();
        KeyStore keyStore = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(keystore)) {
            keyStore.load(in, password);
        }
        KeyManagerFactory keyManagerFactory = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keyManagerFactory.init(keyStore, password);
        // The AIR/Flash client only offers TLSv1 + TLS_RSA_WITH_AES_128_CBC_SHA; JDK 25 disables both by default.
        LOG.info("TLS context ready: keystore=" + keystore + " (type=" + keyStore.getType() + ")");
        return SslContextBuilder.forServer(keyManagerFactory)
                .protocols("TLSv1", "TLSv1.1", "TLSv1.2", "TLSv1.3")
                .ciphers(List.of(
                        "TLS_RSA_WITH_AES_128_CBC_SHA", "TLS_RSA_WITH_AES_256_CBC_SHA",
                        "TLS_ECDHE_RSA_WITH_AES_128_CBC_SHA", "TLS_ECDHE_RSA_WITH_AES_256_CBC_SHA",
                        "TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256", "TLS_ECDHE_RSA_WITH_AES_256_GCM_SHA384",
                        "TLS_AES_128_GCM_SHA256", "TLS_AES_256_GCM_SHA384"))
                .build();
    }

    /**
     * JDK 25 lists TLSv1/TLSv1.1/TLS_RSA_* in jdk.tls.disabledAlgorithms and rejects them during the handshake
     * even when enabled via SslContextBuilder. That list is read once when JSSE is initialized, so it must be
     * relaxed here, before the first SslContext is created. RC4, DES, 3DES, anon, NULL and ECDH stay disabled.
     */
    private static void allowLegacyTlsForAirClient() {
        String disabled = Security.getProperty("jdk.tls.disabledAlgorithms");
        if (disabled == null) {
            return;
        }
        List<String> kept = new ArrayList<>();
        for (String token : disabled.split(",")) {
            if (!AIR_LEGACY_ALGORITHMS.contains(token.trim())) {
                kept.add(token.trim());
            }
        }
        String relaxed = String.join(", ", kept);
        if (!relaxed.equals(disabled)) {
            Security.setProperty("jdk.tls.disabledAlgorithms", relaxed);
            LOG.info("jdk.tls.disabledAlgorithms relaxed for AIR client: removed " + AIR_LEGACY_ALGORITHMS);
        }
    }

    private static void generateSelfSigned(Path keystore, String password) throws Exception {
        Path absolute = keystore.toAbsolutePath();
        Files.createDirectories(absolute.getParent());

        Path javaHomeKeytool = Paths.get(System.getProperty("java.home"), "bin",
                System.getProperty("os.name", "").toLowerCase().contains("win") ? "keytool.exe" : "keytool");
        String keytool = Files.isExecutable(javaHomeKeytool) ? javaHomeKeytool.toString() : "keytool";

        List<String> command = new ArrayList<>(List.of(
                keytool,
                "-genkeypair",
                "-alias", "wormix",
                "-keyalg", "RSA",
                "-keysize", "2048",
                "-validity", "3650",
                "-dname", "CN=wormix-steam, OU=Bombix Offline, O=Local, C=RU",
                "-storetype", "PKCS12",
                "-keystore", absolute.toString(),
                "-storepass", password,
                "-keypass", password,
                "-ext", "SAN=dns:localhost,ip:127.0.0.1"));

        LOG.info("Keystore not found, generating self-signed TLS certificate: " + absolute);
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int exitCode = process.waitFor();
        if (exitCode != 0 || !Files.isRegularFile(absolute)) {
            throw new IllegalStateException("keytool failed (exit " + exitCode + "): " + output.trim());
        }
    }
}
