package io.hyte.platform.mq;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import org.junit.Test;

/**
 * Boots the assembled hyte-mq distribution with the opt-in Jetty throttling and the HTTP to HTTPS
 * redirect enabled the way etc/org.ops4j.pax.web.cfg documents them:
 * <ul>
 *   <li>jetty-thread-limit.xml, jetty-qos.xml and jetty-accept-rate-limit.xml listed just before
 *       jetty-rewrite.xml, all applied (no "Problem parsing" warning), and requests still served;</li>
 *   <li>TLS (jetty-ssl.xml, jetty-ssl-context.xml, jetty-https.xml) with jetty-secure-redirect.xml
 *       after it: a plain HTTP request is redirected (302) to the same path and query on
 *       jetty.httpConfig.securePort, and HTTPS is served.</li>
 * </ul>
 */
public class HYTEMQJettyThrottleIT extends DistroTestSupport {

    private static final String[] THROTTLE_FILES = {"jetty-thread-limit.xml", "jetty-qos.xml",
            "jetty-accept-rate-limit.xml"};

    private static final String[] TLS_REDIRECT_FILES = {"jetty-ssl.xml", "jetty-ssl-context.xml", "jetty-https.xml",
            "jetty-secure-redirect.xml"};

    @Test
    public void throttlingAndSecureRedirect() throws Exception {
        assumeSupportedJava();
        unpackDistro(Path.of(System.getProperty("hyte.mq.jetty-throttle-workdir")));

        int openwirePort = freePort();
        int httpsPort = freePort();
        writeBrokerConfig("hyte-it",
                "            <transportConnector name=\"openwire\" uri=\"tcp://127.0.0.1:" + openwirePort + "\"/>");
        Path keystore = createTestKeystore();

        // the throttling files just before jetty-rewrite.xml, TLS then the redirect at the end; a later
        // key in a .cfg overrides an earlier one, as editing the commented lines would
        String[] files = beforeRewrite(DEFAULT_JETTY_FILES, THROTTLE_FILES);
        Files.writeString(distroHome.resolve("etc/org.ops4j.pax.web.cfg"), String.join("\n",
                "",
                "org.ops4j.pax.web.config.files = " + jettyFileList(files) + ", " + jettyFileList(TLS_REDIRECT_FILES),
                // the cfg's TLS step 3: jetty.httpConfig.securePort equal to jetty.ssl.port
                "jetty.httpConfig.securePort = " + httpsPort,
                "org.osgi.service.http.secure.enabled = true",
                "org.osgi.service.http.port.secure = " + httpsPort,
                "jetty.ssl.port = " + httpsPort,
                "jetty.sslContext.keyStorePath = etc/keystore.p12",
                "jetty.sslContext.keyStoreType = PKCS12",
                "jetty.sslContext.keyStorePassword = " + KEYSTORE_PASSWORD,
                ""), StandardCharsets.UTF_8, StandardOpenOption.APPEND);

        assertNoConflictingInstance();
        startDistro(Map.of());
        waitForOpenWire(openwirePort, 180_000);

        // HTTPS served (no context at the root: 404), with the security headers
        HttpClient tls = HttpClient.newBuilder().sslContext(trusting(keystore)).build();
        HttpResponse<Void> https = waitForResponse(tls, "https://127.0.0.1:" + httpsPort + "/", 120_000);
        assertSecurityHeaders("https", https.headers());

        // plain HTTP redirected to the same path and query on the secure port
        HttpResponse<Void> http = waitForResponse(HttpClient.newHttpClient(),
                "http://127.0.0.1:" + HTTP_PORT + "/no-such-context/page?probe=1", 60_000);
        String expected = "https://127.0.0.1:" + httpsPort + "/no-such-context/page?probe=1";
        if (http.statusCode() != 302 || !http.headers().allValues("Location").equals(List.of(expected))) {
            throw new AssertionError("http: expected 302 to " + expected + ", got " + http.statusCode() + " "
                    + http.headers().map());
        }

        assertJettyConfigurationApplied(files);
        assertJettyConfigurationApplied(TLS_REDIRECT_FILES);

        // concurrent requests through the throttling handlers (thread limit 10 per client): all served
        List<CompletableFuture<HttpResponse<Void>>> burst = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            burst.add(tls.sendAsync(request("https://127.0.0.1:" + httpsPort + "/no-such-context/r" + i),
                    HttpResponse.BodyHandlers.discarding()));
        }
        for (CompletableFuture<HttpResponse<Void>> pending : burst) {
            HttpResponse<Void> response = pending.get();
            if (response.statusCode() != 404) {
                throw new AssertionError("throttled request answered " + response.statusCode() + ", not 404");
            }
            assertSecurityHeaders("throttled request", response.headers());
        }
    }

    private static HttpRequest request(String url) {
        return HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(30)).build();
    }

    /** The file list with the extra files inserted just before jetty-rewrite.xml, as the cfg says. */
    private static String[] beforeRewrite(String[] files, String... extra) {
        List<String> list = new ArrayList<>(List.of(files));
        list.addAll(list.indexOf("jetty-rewrite.xml"), List.of(extra));
        return list.toArray(new String[0]);
    }
}
