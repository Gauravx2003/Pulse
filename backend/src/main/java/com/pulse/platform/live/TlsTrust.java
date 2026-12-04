package com.pulse.platform.live;

import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;

import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.Base64;
import java.util.Collection;
import java.util.Locale;

/**
 * A live connector's extra trusted certificates (change tfs-live-connector, task 2.1, design.md decision 5): an
 * Admin-provided PEM file, named per tool by {@code live.tls.trust.<tool>} in the config (or the environment variable
 * {@code PULSE_LIVE_TLS_TRUST_<TOOL>}), trusted next to the JVM's default certificate authorities. Host-name checks
 * stay on and nothing ever trusts all certificates: a private CA's server is reached only when its certificate is in
 * the file and names the host.
 *
 * <p>Loading reads a file and parses certificates, so it always runs in {@code executeBlocking}. The result is the
 * list of PEM blocks {@link GuardedHttp} builds its trust options from: the JVM defaults first, then the file's.
 */
public final class TlsTrust
{
    /** The config key prefix: {@code live.tls.trust.tfs} names the PEM file for the tool {@code tfs}. */
    public static final String CONFIG_PREFIX = "live.tls.trust.";

    /** The environment variable prefix: {@code PULSE_LIVE_TLS_TRUST_TFS}. */
    public static final String ENV_PREFIX = "PULSE_LIVE_TLS_TRUST_";

    private TlsTrust()
    {
    }

    /** The configured PEM path for {@code tool}, or null: the config first, then the environment. */
    public static String path(JsonObject config, String tool)
    {
        Object fromConfig = config == null ? null : config.getValue(CONFIG_PREFIX + tool);

        String raw = fromConfig != null ? fromConfig.toString()
                : System.getenv(ENV_PREFIX + tool.toUpperCase(Locale.ROOT).replaceAll("[^A-Z0-9]", "_"));

        return raw == null || raw.isBlank() ? null : raw.strip();
    }

    /**
     * The PEM blocks to trust for {@code tool}: null when no file is configured (the client keeps the JVM defaults),
     * else the JVM's default authorities followed by every certificate of the file. Fails when the file cannot be
     * read or holds no certificate, so a wrong path is found at the first call, not as a vague handshake failure.
     */
    public static Future<JsonArray> load(Vertx vertx, JsonObject config, String tool)
    {
        String path = path(config, tool);

        if (path == null)
        {
            return Future.succeededFuture(null);
        }

        return vertx.executeBlocking(() -> pems(Files.readAllBytes(Path.of(path))), false)
                .recover(err -> Future.failedFuture(LiveHttpException.refused(LiveHttpException.TLS_UNTRUSTED,
                        "The trusted certificate file for " + tool + " could not be read")));
    }

    /** The JVM default authorities and then the certificates of {@code file}, each as a PEM block. Blocking. */
    static JsonArray pems(byte[] file) throws Exception
    {
        CertificateFactory factory = CertificateFactory.getInstance("X.509");

        Collection<? extends Certificate> own = factory.generateCertificates(new ByteArrayInputStream(file));

        if (own.isEmpty())
        {
            throw new CertificateException("no certificate in the file");
        }

        JsonArray out = new JsonArray();

        for (X509Certificate ca : defaultAuthorities())
        {
            out.add(pem(ca));
        }

        for (Certificate c : own)
        {
            out.add(pem(c));
        }

        return out;
    }

    private static X509Certificate[] defaultAuthorities() throws Exception
    {
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());

        tmf.init((KeyStore) null);

        for (TrustManager tm : tmf.getTrustManagers())
        {
            if (tm instanceof X509TrustManager x509)
            {
                return x509.getAcceptedIssuers();
            }
        }

        return new X509Certificate[0];
    }

    private static String pem(Certificate c) throws CertificateException
    {
        return "-----BEGIN CERTIFICATE-----\n"
                + Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII)).encodeToString(c.getEncoded())
                + "\n-----END CERTIFICATE-----\n";
    }
}
