package io.hyte.platform.mq;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import org.junit.Test;

import io.hyte.platform.sample.SampleFlowVerifier;
import io.hyte.platform.sample.SampleServer;

/**
 * Boots the ASSEMBLED hyte-mq distribution, provisions a minimal broker configuration into it (the
 * same post-install mechanism the HYTE console uses: an activemq xbean XML plus an
 * {@code org.apache.activemq.server-*.cfg} factory config), waits for the broker's OpenWire
 * transport, then runs the sample alignment flow (JAX-RS -> Camel -> JMS request/response -> Jackson)
 * in-container on hyte-cxf-jaxrs and camel-jms, and again from this JVM (CXF on Jetty) with the JMS leg
 * pointed at the distribution's broker over tcp://.
 */
public class HYTEMQDistroSampleIT extends DistroTestSupport {

    @Test
    public void sampleFlowAgainstAssembledDistribution() throws Exception {
        assumeSupportedJava();
        unpackDistro(Path.of(System.getProperty("hyte.mq.workdir")));

        int brokerPort = freePort();
        int httpPort = freePort();
        int rmiRegistryPort = freePort();
        int rmiServerPort = freePort();

        writeBrokerConfig("hyte-it",
                "            <transportConnector name=\"openwire\" uri=\"tcp://127.0.0.1:" + brokerPort + "\"/>",
                "useJmx=\"true\"");

        // in-container path: the h2 feature (hyte-db) for the sample's database; hyte-cxf-jaxrs,
        // camel-jms and the broker are already in the hyte-mq boot list
        Path featuresCfg = distroHome.resolve("etc/org.apache.karaf.features.cfg");
        // appended LAST: hyte-db installs h2 through wrap:, which needs the (wrap) stage that leads
        // the boot list to have run first (prepended, it races the wrap handler on Karaf 4.5)
        String cfg = Files.readString(featuresCfg, StandardCharsets.UTF_8);
        int boot = cfg.indexOf("featuresBoot = ");
        int end = cfg.indexOf("\n\n", boot);
        if (boot < 0 || end < 0) {
            throw new AssertionError("could not locate the featuresBoot block in " + featuresCfg);
        }
        Files.writeString(featuresCfg, cfg.substring(0, end) + ", \\\n    hyte-db" + cfg.substring(end),
                StandardCharsets.UTF_8);
        deploySampleBundle();

        // fail fast on a leftover instance holding the fixed ports, before we try to start ours
        assertNoConflictingInstance();

        // start the distribution and wait for the broker's OpenWire transport
        startDistro(java.util.Map.of(
                "ORG_APACHE_KARAF_MANAGEMENT_RMIREGISTRYPORT", String.valueOf(rmiRegistryPort),
                "ORG_APACHE_KARAF_MANAGEMENT_RMISERVERPORT", String.valueOf(rmiServerPort)));
        waitForOpenWire(brokerPort, 180_000);

        String brokerUrl = "tcp://127.0.0.1:" + brokerPort + "?wireFormat.maxInactivityDuration=0";

        // IN-CONTAINER endpoint: the deployed bundle's SCR component runs the Camel JMS route inside
        // Karaf (visible to camel:route-list) and hyte-cxf-jaxrs publishes its JAX-RS resource on the
        // platform bus (context /api); the identical verification runs against it. The component
        // activates after the broker, and hyte-cxf-jaxrs publishes once the resource registers, so wait
        // until the WHOLE in-container flow answers (a real POST returning 200) before running the
        // strict verification.
        String inContainer = "http://127.0.0.1:8181/api/sample-app";
        waitForInContainerFlow(inContainer + "/sample/payload", 300_000);
        SampleFlowVerifier.verify(inContainer);
        // the re-packed activemq-osgi (bundles/activemq-osgi) carries the ActiveMQ version
        assertBrokerVersion(rmiRegistryPort, rmiServerPort);
        // the distribution's default Jetty file list (etc/org.ops4j.pax.web.cfg) applied cleanly
        assertJettyConfigurationApplied(DEFAULT_JETTY_FILES);
        assertResponseHeaders(inContainer + "/sample/payload");
        assertLimitsAndAccessLog("/api/sample-app/sample/payload");

        // in-container JDBC write through the container's h2, read back from this JVM over AUTO_SERVER
        SampleFlowVerifier.writeNote(inContainer, "mq-note-1");
        waitForNote("mq-note-1", 120_000);

        // run the identical payload verification against the JVM-side stack (SampleServer), proving
        // the aligned libraries work outside karaf too (payload marshaling only)
        try (SampleServer server = new SampleServer(httpPort, brokerUrl)) {
            SampleFlowVerifier.verify(server.getBaseAddress());
        }
    }

    /**
     * The security headers reach both a REST bus response and a response outside any context, and the
     * bus's Cache-Control: no-store stays on the bus (outside it, static content may be cached).
     */
    private void assertResponseHeaders(String restUrl) throws Exception {
        HttpClient client = HttpClient.newHttpClient();
        HttpResponse<String> rest = client.send(HttpRequest.newBuilder(URI.create(restUrl))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"SampleRequest\":{\"note\":\"headers-probe\"}}"))
                .timeout(Duration.ofSeconds(30)).build(), HttpResponse.BodyHandlers.ofString());
        if (rest.statusCode() != 200) {
            throw new AssertionError("REST probe answered " + rest.statusCode() + ": " + rest.body());
        }
        assertSecurityHeaders("REST bus response", rest.headers());
        if (!rest.headers().allValues("Cache-Control").equals(List.of("no-store"))) {
            throw new AssertionError("REST bus response: expected Cache-Control: no-store, got "
                    + rest.headers().allValues("Cache-Control"));
        }

        HttpResponse<Void> outside = client.send(HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + HTTP_PORT + "/no-such-context/")).timeout(Duration.ofSeconds(30))
                .build(), HttpResponse.BodyHandlers.discarding());
        if (outside.statusCode() != 404) {
            throw new AssertionError("expected 404 outside every context, got " + outside.statusCode());
        }
        assertSecurityHeaders("response outside every context", outside.headers());
        if (outside.headers().allValues("Cache-Control").equals(List.of("no-store"))) {
            throw new AssertionError("the REST bus Cache-Control leaked outside its context path");
        }

        // the GzipHandler (hyte-jetty.xml): a client accepting gzip gets a gzip body that decodes to the JSON
        HttpResponse<byte[]> gzip = client.send(HttpRequest.newBuilder(URI.create(restUrl))
                .header("Content-Type", "application/json").header("Accept-Encoding", "gzip")
                .POST(HttpRequest.BodyPublishers.ofString("{\"SampleRequest\":{\"note\":\"gzip-probe\"}}"))
                .timeout(Duration.ofSeconds(30)).build(), HttpResponse.BodyHandlers.ofByteArray());
        if (!gzip.headers().allValues("Content-Encoding").equals(List.of("gzip"))) {
            throw new AssertionError("expected Content-Encoding: gzip, got " + gzip.headers().map());
        }
        try (java.util.zip.GZIPInputStream in = new java.util.zip.GZIPInputStream(
                new java.io.ByteArrayInputStream(gzip.body()))) {
            String json = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            if (!json.contains("gzip-probe")) {
                throw new AssertionError("gzip body does not decode to the sample response: " + json);
            }
        }
    }

    /**
     * The canonical limit files and the access log, on the default configuration: an oversized body
     * is refused up front (jetty-size-limit.xml), a trickling body is cut (jetty-min-data-rate.xml),
     * requests land in ${karaf.log}/*.request.log (jetty-requestlog.xml), and a client cannot set its
     * logged address with X-Forwarded-For (jetty-forwarded.xml is off by default).
     */
    private void assertLimitsAndAccessLog(String restPath) throws Exception {
        String oversized = rawHttp("POST " + restPath + " HTTP/1.1\r\nHost: 127.0.0.1\r\n"
                + "Content-Type: application/json\r\nContent-Length: 209715200\r\n\r\n", 30_000, 0);
        if (!oversized.contains(" 413")) {
            throw new AssertionError("a 200 MiB request body was not refused with 413: " + oversized);
        }

        // 1 byte a second against a 1024 bytes/s minimum: without the limit the server keeps waiting
        // for the rest of the 64-byte body; with it the read fails after the first pause
        byte[][] trickle = new byte[20][];
        java.util.Arrays.fill(trickle, new byte[] {' '});
        long start = System.currentTimeMillis();
        String slow = rawHttp("POST " + restPath + " HTTP/1.1\r\nHost: 127.0.0.1\r\n"
                + "Content-Type: application/json\r\nContent-Length: 64\r\n\r\n", 30_000, 1000, trickle);
        long took = System.currentTimeMillis() - start;
        if (slow.startsWith("HTTP/1.1 2") || slow.equals("TIMEOUT") || took > 15_000) {
            throw new AssertionError("a request body trickling at 1 byte/s was not cut by the minimum read rate: "
                    + slow + " after " + took + " ms");
        }

        String line = waitForAccessLogLine("\"POST " + restPath + " HTTP/1.1\" 200", 30_000);
        if (!line.startsWith("127.0.0.1 ")) {
            throw new AssertionError("unexpected access log line: " + line);
        }
        HttpClient.newHttpClient().send(HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + HTTP_PORT + "/no-such-context/xff-probe"))
                .header("X-Forwarded-For", "203.0.113.7").timeout(Duration.ofSeconds(30)).build(),
                HttpResponse.BodyHandlers.discarding());
        String xff = waitForAccessLogLine("/no-such-context/xff-probe", 30_000);
        if (!xff.startsWith("127.0.0.1 ")) {
            throw new AssertionError("X-Forwarded-For was honored without jetty-forwarded.xml: " + xff);
        }
    }
}
