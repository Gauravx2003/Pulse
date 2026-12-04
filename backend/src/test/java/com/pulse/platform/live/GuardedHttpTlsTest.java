package com.pulse.platform.live;

import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.HttpServerOptions;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.core.net.PfxOptions;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * A private CA's certificate trusted per tool (change tfs-live-connector, task 2.1, design.md decision 5), against an
 * HTTPS test server on 127.0.0.1 with a self-signed certificate made by the JDK's keytool:
 * <ul>
 *   <li>with the certificate configured as {@code live.tls.trust.tfs} the call passes;</li>
 *   <li>without it the call fails with {@code tls_untrusted};</li>
 *   <li>with a trusted certificate that does not name the host, it fails too: host-name checks stay on.</li>
 * </ul>
 */
class GuardedHttpTlsTest
{
    private static final String PASSWORD = "test-only";

    private static Vertx vertx;

    private static Path dir;

    private static HttpServer named;

    private static HttpServer misnamed;

    @BeforeAll
    static void start() throws Exception
    {
        vertx = Vertx.vertx();

        dir = Files.createTempDirectory("pulse-tls");

        // the server's certificate names 127.0.0.1; the other one names only a different host
        certificate("named", "dns:tfs.example.local,ip:127.0.0.1");
        certificate("misnamed", "dns:other.example.local");

        named = server("named");
        misnamed = server("misnamed");
    }

    @AfterAll
    static void stop() throws Exception
    {
        if (vertx != null)
        {
            vertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
        }
    }

    @Test
    void theConfiguredCertificateIsTrusted() throws Exception
    {
        JsonObject res = await(get(named, config("named")));

        assertEquals(200, res.getInteger("status"));

        assertEquals("ok", res.getJsonObject("body").getString("tls"));
    }

    @Test
    void withoutTheCertificateTheCallIsUntrusted()
    {
        assertTls(get(named, new JsonObject()));
    }

    @Test
    void aTrustedCertificateThatDoesNotNameTheHostStillFails()
    {
        assertTls(get(misnamed, config("misnamed")));
    }

    @Test
    void aMissingFileFailsAtTheFirstCall()
    {
        Throwable err = failure(GuardedHttp.create(vertx, "tfs", origins(named),
                new JsonObject().put(TlsTrust.CONFIG_PREFIX + "tfs", dir.resolve("absent.pem").toString())));

        LiveHttpException e = assertInstanceOf(LiveHttpException.class, err);

        assertEquals(LiveHttpException.TLS_UNTRUSTED, e.code());
    }

    @Test
    void theFileNamesTheToolItTrusts()
    {
        JsonObject config = new JsonObject().put(TlsTrust.CONFIG_PREFIX + "tfs", "/etc/pulse/tfs.pem");

        assertEquals("/etc/pulse/tfs.pem", TlsTrust.path(config, "tfs"));

        assertEquals(null, TlsTrust.path(config, "jira"), "only the tool it is configured for");
    }

    // ------------------------------------------------------------------ helpers

    private static Future<JsonObject> get(HttpServer server, JsonObject config)
    {
        return GuardedHttp.create(vertx, "tfs", origins(server), config).compose(http ->
                http.get("https://127.0.0.1:" + server.actualPort() + "/tls", new JsonObject())
                        .eventually(v ->
                        {
                            http.close();

                            return Future.succeededFuture();
                        }));
    }

    private static JsonArray origins(HttpServer server)
    {
        return new JsonArray().add(new JsonObject().put("scheme", "https").put("host", "127.0.0.1")
                .put("port", server.actualPort()));
    }

    private static JsonObject config(String name)
    {
        return new JsonObject().put(TlsTrust.CONFIG_PREFIX + "tfs", dir.resolve(name + ".pem").toString());
    }

    private static void assertTls(Future<JsonObject> call)
    {
        LiveHttpException e = assertInstanceOf(LiveHttpException.class, failure(call));

        assertEquals(LiveHttpException.TLS_UNTRUSTED, e.code(), e.getMessage());

        assertTrue(e.getMessage().contains("Certificate not trusted"), e.getMessage());
    }

    /** A key pair and self-signed certificate in {@code <name>.p12}, the certificate also in {@code <name>.pem}. */
    private static void certificate(String name, String san) throws Exception
    {
        String keytool = Path.of(System.getProperty("java.home"), "bin", "keytool").toString();

        String store = dir.resolve(name + ".p12").toString();

        run(List.of(keytool, "-genkeypair", "-alias", name, "-keyalg", "RSA", "-keysize", "2048", "-validity", "2",
                "-dname", "CN=" + name, "-ext", "SAN=" + san, "-keystore", store, "-storetype", "PKCS12",
                "-storepass", PASSWORD, "-keypass", PASSWORD));

        run(List.of(keytool, "-exportcert", "-rfc", "-alias", name, "-keystore", store, "-storepass", PASSWORD,
                "-file", dir.resolve(name + ".pem").toString()));
    }

    private static void run(List<String> command) throws Exception
    {
        Process p = new ProcessBuilder(command).redirectErrorStream(true).start();

        String out = new String(p.getInputStream().readAllBytes());

        if (!p.waitFor(60, TimeUnit.SECONDS) || p.exitValue() != 0)
        {
            fail("keytool failed: " + out);
        }
    }

    private static HttpServer server(String name) throws Exception
    {
        HttpServerOptions options = new HttpServerOptions().setSsl(true).setHost("127.0.0.1").setPort(0)
                .setKeyCertOptions(new PfxOptions().setPath(dir.resolve(name + ".p12").toString()).setPassword(PASSWORD));

        return await(vertx.createHttpServer(options)
                .requestHandler(req -> req.response().putHeader("content-type", "application/json").end("{\"tls\":\"ok\"}"))
                .listen());
    }

    private static <T> T await(Future<T> future) throws Exception
    {
        return future.toCompletionStage().toCompletableFuture().get(20, TimeUnit.SECONDS);
    }

    private static Throwable failure(Future<?> future)
    {
        try
        {
            future.toCompletionStage().toCompletableFuture().get(20, TimeUnit.SECONDS);
        }
        catch (ExecutionException e)
        {
            return e.getCause();
        }
        catch (Exception e)
        {
            return e;
        }

        return fail("expected a failure");
    }
}
