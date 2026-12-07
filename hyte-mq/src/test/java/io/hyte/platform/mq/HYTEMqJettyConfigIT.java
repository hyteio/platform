package io.hyte.platform.mq;

import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.KeyStore;
import java.time.Duration;
import java.util.Map;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;

import org.junit.Test;

/**
 * Boots the assembled hyte-mq distribution with TLS enabled the way etc/org.ops4j.pax.web.cfg
 * documents it, plus the opt-in jetty-forwarded.xml and jetty-cross-origin.xml -- a PKCS12 keystore, the canonical Jetty jetty-ssl.xml, jetty-ssl-context.xml and
 * jetty-https.xml appended to org.ops4j.pax.web.config.files, the pax-web secure port equal to
 * jetty.ssl.port -- and checks the Jetty configuration end to end:
 * <ul>
 *   <li>pax-web applied every listed file (no "Problem parsing" warning),</li>
 *   <li>pax-web's HTTP connector uses the HttpConfiguration of jetty-http-config.xml (the
 *       jetty.httpConfig.* properties: no Server header, Jetty's Date header kept),</li>
 *   <li>the security headers of jetty-rewrite.xml + hyte-security-headers.xml are on both
 *       connectors, Strict-Transport-Security (jetty.ssl.stsMaxAgeSeconds) on HTTPS only,</li>
 *   <li>pax-web adopted the HTTPS connector jetty-ssl.xml defines, and it serves TLS with the
 *       keystore's certificate (verified by the client, not trusted blindly) and the same
 *       HttpConfiguration settings,</li>
 *   <li>jetty-cross-origin.xml, listed before jetty-rewrite.xml with one allowed origin: a pax-web
 *       WebSocket from that origin opens and still echoes after idling, one from another origin is
 *       refused with 400 (carrying the security headers), one without Origin (a non-browser client)
 *       opens, and a CORS preflight from the allowed origin is answered.</li>
 * </ul>
 */
public class HYTEMqJettyConfigIT extends DistroTestSupport {

    private static final String KEYSTORE_PASSWORD = "hyte-it-keystore";

    /** The one origin jetty.crossorigin.allowedOriginPatterns allows. */
    private static final String ALLOWED_ORIGIN = "https://app.example.com";

    @Test
    public void canonicalJettyFilesWithTls() throws Exception {
        assumeSupportedJava();
        unpackDistro(Path.of(System.getProperty("hyte.mq.jetty-workdir")));

        int openwirePort = freePort();
        int httpsPort = freePort();
        writeBrokerConfig("hyte-it",
                "            <transportConnector name=\"openwire\" uri=\"tcp://127.0.0.1:" + openwirePort + "\"/>");

        // step 1 of the cfg's TLS instructions: a keystore (with a SAN the client can verify)
        Path keystore = distroHome.resolve("etc/keystore.p12");
        run(distroHome.toFile(), Map.of(), jdkTool("keytool").toString(), "-genkeypair", "-alias", "hyte",
                "-keyalg", "EC", "-groupname", "secp256r1", "-validity", "2", "-dname", "CN=localhost",
                "-ext", "SAN=ip:127.0.0.1,dns:localhost", "-storetype", "PKCS12",
                "-keystore", keystore.toString(), "-storepass", KEYSTORE_PASSWORD);

        // pax-web WebSockets (not in the hyte-mq boot features) and the echo endpoint
        Path featuresCfg = distroHome.resolve("etc/org.apache.karaf.features.cfg");
        String features = Files.readString(featuresCfg, StandardCharsets.UTF_8);
        if (!features.contains("    hyte-activemq-broker\n")) {
            throw new AssertionError("featuresBoot no longer ends with hyte-activemq-broker:\n" + features);
        }
        Files.writeString(featuresCfg, features.replace("    hyte-activemq-broker\n", "    hyte-activemq-broker, \\\n"
                + "    pax-web-jetty-websockets/" + System.getProperty("hyte.jetty.version") + "\n"), StandardCharsets.UTF_8);
        deployWebSocketEchoBundle();

        // steps 2 and 3: the TLS files appended to the list, the documented properties set (a later
        // key in a .cfg overrides an earlier one, as editing the commented lines would);
        // jetty-cross-origin.xml just before jetty-rewrite.xml, one origin allowed (the cfg's escaping)
        Files.writeString(distroHome.resolve("etc/org.ops4j.pax.web.cfg"), String.join("\n",
                "",
                "org.ops4j.pax.web.config.files = " + jettyFileList(withCrossOrigin(DEFAULT_JETTY_FILES)) + ", "
                        + jettyFileList("jetty-forwarded.xml", "jetty-ssl.xml", "jetty-ssl-context.xml",
                                "jetty-https.xml"),
                "jetty.crossorigin.allowedOriginPatterns = " + ALLOWED_ORIGIN.replace(".", "\\\\."),
                "org.osgi.service.http.secure.enabled = true",
                "org.osgi.service.http.port.secure = " + httpsPort,
                "jetty.ssl.port = " + httpsPort,
                "jetty.ssl.stsMaxAgeSeconds = 31536000",
                "jetty.sslContext.keyStorePath = etc/keystore.p12",
                "jetty.sslContext.keyStoreType = PKCS12",
                "jetty.sslContext.keyStorePassword = " + KEYSTORE_PASSWORD,
                ""), StandardCharsets.UTF_8, StandardOpenOption.APPEND);

        assertNoConflictingInstance();
        startDistro(Map.of());
        waitForOpenWire(openwirePort, 180_000);

        // plain HTTP: pax-web's connector, configured by jetty-http-config.xml; no HSTS over HTTP
        HttpResponse<Void> http = waitForResponse(HttpClient.newHttpClient(),
                "http://127.0.0.1:" + HTTP_PORT + "/", 120_000);
        assertSecurityHeaders("http", http.headers());
        if (http.headers().firstValue("Strict-Transport-Security").isPresent()) {
            throw new AssertionError("http response carries Strict-Transport-Security: " + http.headers().map());
        }

        // HTTPS: the jetty-ssl.xml connector, the certificate verified against the keystore's
        HttpClient tls = HttpClient.newBuilder().sslContext(trusting(keystore)).build();
        HttpResponse<Void> https = waitForResponse(tls, "https://127.0.0.1:" + httpsPort + "/", 120_000);
        String protocol = https.sslSession().map(s -> s.getProtocol()).orElse("none");
        if (!protocol.startsWith("TLSv1.")) {
            throw new AssertionError("expected a TLS session on the https connector, got " + protocol);
        }
        assertSecurityHeaders("https", https.headers());
        // jetty.ssl.stsMaxAgeSeconds (jetty-ssl.xml's SecureRequestCustomizer), on HTTPS only
        java.util.List<String> sts = https.headers().allValues("Strict-Transport-Security");
        if (!sts.equals(java.util.List.of("max-age=31536000"))) {
            throw new AssertionError("https: expected Strict-Transport-Security: max-age=31536000, got " + sts);
        }

        assertJettyConfigurationApplied(withCrossOrigin(DEFAULT_JETTY_FILES));
        assertJettyConfigurationApplied("jetty-forwarded.xml", "jetty-ssl.xml", "jetty-ssl-context.xml",
                "jetty-https.xml");

        // jetty-cross-origin.xml: a non-browser client (no Origin) is not checked
        waitForWebSocketEcho(120_000);
        // the allowed origin: the WebSocket opens and an idle one still echoes
        assertWebSocketEchoAfterIdle(ALLOWED_ORIGIN, 5_000);
        // any other origin is refused before the application, the refusal still has the security
        // headers (the handler sits inside the RewriteHandler of jetty-rewrite.xml)
        HttpResponse<?> refused = refusedWebSocketHandshake("https://other.example");
        if (refused.statusCode() != 400) {
            throw new AssertionError("WebSocket from a non-allowed origin: expected 400, got " + refused.statusCode());
        }
        assertSecurityHeaders("refused WebSocket handshake", refused.headers());
        // a CORS preflight from the allowed origin is answered by the handler
        HttpResponse<Void> preflight = HttpClient.newHttpClient().send(HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + HTTP_PORT + "/api/cors-probe"))
                .method("OPTIONS", HttpRequest.BodyPublishers.noBody())
                .header("Origin", ALLOWED_ORIGIN).header("Access-Control-Request-Method", "POST")
                .timeout(Duration.ofSeconds(30)).build(), HttpResponse.BodyHandlers.discarding());
        if (!preflight.headers().allValues("Access-Control-Allow-Origin").equals(java.util.List.of(ALLOWED_ORIGIN))) {
            throw new AssertionError("CORS preflight from " + ALLOWED_ORIGIN + " not answered: "
                    + preflight.statusCode() + " " + preflight.headers().map());
        }

        // jetty-forwarded.xml enabled: the access log records the address the proxy forwarded
        HttpClient.newHttpClient().send(HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + HTTP_PORT + "/no-such-context/xff-probe"))
                .header("X-Forwarded-For", "203.0.113.7").timeout(Duration.ofSeconds(30)).build(),
                HttpResponse.BodyHandlers.discarding());
        String xff = waitForAccessLogLine("/no-such-context/xff-probe", 30_000);
        if (!xff.startsWith("203.0.113.7 ")) {
            throw new AssertionError("jetty-forwarded.xml did not apply X-Forwarded-For: " + xff);
        }
        String adopted = karafLogMatching(5, "Using configured");
        if (!adopted.contains(String.valueOf(httpsPort))) {
            throw new AssertionError("pax-web did not adopt the jetty-ssl.xml connector on port " + httpsPort
                    + ":\n" + adopted + "\nkaraf.log tail:\n" + karafLogTail(40));
        }
    }

    /** The file list with jetty-cross-origin.xml inserted just before jetty-rewrite.xml, as the cfg says. */
    private static String[] withCrossOrigin(String... files) {
        java.util.List<String> list = new java.util.ArrayList<>(java.util.List.of(files));
        list.add(list.indexOf("jetty-rewrite.xml"), "jetty-cross-origin.xml");
        return list.toArray(new String[0]);
    }

    /** Any HTTP answer (the root has no context: 404) once the connector accepts requests. */
    private HttpResponse<Void> waitForResponse(HttpClient client, String url, long timeoutMillis) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMillis;
        Exception last = null;
        while (System.currentTimeMillis() < deadline) {
            try {
                return client.send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(15)).build(),
                        HttpResponse.BodyHandlers.discarding());
            } catch (Exception e) {
                last = e;
                Thread.sleep(1000);
            }
        }
        throw new AssertionError("no response from " + url + "\nkaraf.log tail:\n" + karafLogTail(40), last);
    }

    /** An SSLContext trusting exactly the keystore's certificate. */
    private static SSLContext trusting(Path keystore) throws Exception {
        KeyStore store = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(keystore)) {
            store.load(in, KEYSTORE_PASSWORD.toCharArray());
        }
        KeyStore trust = KeyStore.getInstance("PKCS12");
        trust.load(null, null);
        trust.setCertificateEntry("hyte", store.getCertificate("hyte"));
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(trust);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, tmf.getTrustManagers(), null);
        return context;
    }
}
