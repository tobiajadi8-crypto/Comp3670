package server;

import java.io.IOException;
import java.io.InputStream;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.util.Arrays;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;

/** Supplies the listener for the HTTP or HTTPS mode of the same server. */
final class TlsServerSocket {
    private TlsServerSocket() {}

    static ServerSocket open(ServerConfig config) throws IOException {
        String keystorePath = config.getString("tls_keystore", "");
        if (keystorePath.isEmpty()) {
            return new ServerSocket();
        }

        String configuredPassword = System.getenv("COMP3670_TLS_PASSWORD");
        if (configuredPassword == null || configuredPassword.isEmpty()) {
            throw new IOException("Set COMP3670_TLS_PASSWORD to the PKCS#12 keystore password");
        }
        char[] password = configuredPassword.toCharArray();
        try (InputStream in = Files.newInputStream(Path.of(keystorePath))) {
            KeyStore keys = KeyStore.getInstance("PKCS12");
            keys.load(in, password);
            KeyManagerFactory keyManagers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            keyManagers.init(keys, password);
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(keyManagers.getKeyManagers(), null, null);
            SSLServerSocket listener = (SSLServerSocket) context.getServerSocketFactory().createServerSocket();
            listener.setEnabledProtocols(new String[] {"TLSv1.3", "TLSv1.2"});
            return listener;
        } catch (GeneralSecurityException e) {
            throw new IOException("Cannot initialize TLS from " + keystorePath, e);
        } finally {
            Arrays.fill(password, '\0');
        }
    }
}
