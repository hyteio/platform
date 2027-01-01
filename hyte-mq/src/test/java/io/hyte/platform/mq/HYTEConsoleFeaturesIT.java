package io.hyte.platform.mq;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;

import org.junit.Test;

import io.hyte.platform.sample.SampleFlowVerifier;

/**
 * Boots the assembled hyte-mq distribution with the SAME staged karaf feature set the productized
 * hyte-mq (hyte-console) uses -- wrap, karaf core in two boot stages, then pax-url-wrap,
 * pax-web-http-war, pax-web-karaf and pax-web-jetty-websockets -- and validates:
 * <ul>
 *   <li>every console feature reports Started over the karaf management JMX FeaturesMBean,</li>
 *   <li>an ActiveMQ broker with a ws:// transport starts and completes a STOMP handshake over a
 *       real WebSocket connection (proving the jetty + jetty-websocket bundles are wired to the
 *       broker's ws transport),</li>
 *   <li>the broker's http:// transport serves its tunnel servlet (its own Jetty ee11 server and
 *       XStream wire format, from hyte-jetty-ee11 and hyte-activemq-broker, not pax-web),</li>
 *   <li>the sample endpoint (hyte-cxf-jaxrs, SCR-wired: no blueprint) answers on this feature set,</li>
 *   <li>a Jakarta WebSocket endpoint served through pax-web (Whiteboard) works through the default
 *       Jetty configuration of etc/org.ops4j.pax.web.cfg: from the server's own origin and, with the
 *       cross-origin module off by default, any other; an idle WebSocket outlives the minimum read
 *       rate window and still echoes.</li>
 * </ul>
 * NOTE: feature versions matter -- wrap and pax-url-wrap are versioned by pax-url,
 * pax-web-http-war by KARAF (it is a karaf standard wrapper feature), pax-web-karaf by pax-web,
 * and pax-web-jetty-websockets by the JETTY version of the pax-web features file.
 */
public class HYTEConsoleFeaturesIT extends DistroTestSupport {

    @Test
    public void consoleFeatureSetBootsWithWsBroker() throws Exception {
        assumeSupportedJava();
        unpackDistro(Path.of(System.getProperty("hyte.mq.console-workdir")));

        int openwirePort = freePort();
        int wsPort = freePort();
        int httpPort = freePort();
        int rmiRegistryPort = freePort();
        int rmiServerPort = freePort();

        // broker name must stay "hyte-it": the sample's SCR wiring attaches over vm://hyte-it?create=false
        writeBrokerConfig("hyte-it",
                "            <transportConnector name=\"openwire\" uri=\"tcp://127.0.0.1:" + openwirePort + "\"/>\n"
              + "            <transportConnector name=\"websocket\" uri=\"ws://127.0.0.1:" + wsPort + "\"/>\n"
              + "            <transportConnector name=\"http\" uri=\"http://127.0.0.1:" + httpPort + "\"/>");

        String karaf = System.getProperty("hyte.karaf.version");
        String paxWeb = System.getProperty("hyte.pax-web.version");
        String paxUrl = System.getProperty("hyte.pax-url.version");
        String jetty = System.getProperty("hyte.pax-web.jetty.version");

        // the hyte-console staged boot (two karaf-core stages, then the pax web/url features),
        // followed by the hyte product features the sample bundle and broker need
        String consoleBoot = String.join("\n",
                "featuresBoot = \\",
                // Karaf 4.5's framework feature installs txw2 through wrap:, so the wrap URL handler
                // must be its own first stage (as hyte-runtime boots it); in a later stage the whole
                // first stage fails with "Unknown protocol: wrap"
                "    (wrap/" + paxUrl + "), \\",
                "    (instance/" + karaf + ", \\",
                "    package/" + karaf + ", \\",
                "    log/" + karaf + ", \\",
                "    ssh/" + karaf + ", \\",
                "    framework/" + karaf + ", \\",
                "    system/" + karaf + ", \\",
                "    eventadmin/" + karaf + ", \\",
                "    feature/" + karaf + ", \\",
                "    shell/" + karaf + ", \\",
                "    shell-compat/" + karaf + ", \\",
                "    service/" + karaf + ", \\",
                "    jaas/" + karaf + ", \\",
                "    jndi/" + karaf + "), \\",
                "    (deployer/" + karaf + ", \\",
                "    jaas-deployer/" + karaf + ", \\",
                "    diagnostic/" + karaf + ", \\",
                "    bundle/" + karaf + ", \\",
                "    config/" + karaf + ", \\",
                "    aries-blueprint/" + karaf + ", \\",
                "    jasypt-encryption/" + karaf + ", \\",
                "    scr/" + karaf + ", \\",
                "    management/" + karaf + "), \\",
                "    pax-url-wrap/" + paxUrl + ", \\",
                "    pax-web-http-war/" + karaf + ", \\",
                "    pax-web-karaf/" + paxWeb + ", \\",
                "    pax-web-jetty-websockets/" + jetty + ", \\",
                "    hyte-db, hyte-model, hyte-activemq-client, camel-jms, hyte-cxf-jaxrs, \\",
                "    hyte-activemq-broker");
        replaceFeaturesBoot(consoleBoot);

        deploySampleBundle();
        deployWebSocketEchoBundle();
        assertNoConflictingInstance();
        startDistro(Map.of(
                "ORG_APACHE_KARAF_MANAGEMENT_RMIREGISTRYPORT", String.valueOf(rmiRegistryPort),
                "ORG_APACHE_KARAF_MANAGEMENT_RMISERVERPORT", String.valueOf(rmiServerPort)));
        waitForOpenWire(openwirePort, 180_000);

        // jetty + websocket wiring: full STOMP handshake over the broker's ws:// transport
        String connectedFrame = stompHandshakeOverWebSocket("ws://127.0.0.1:" + wsPort + "/", 120_000);
        if (!connectedFrame.startsWith("CONNECTED")) {
            throw new AssertionError("STOMP over ws:// did not answer CONNECTED, got:\n" + head(connectedFrame)
                    + "\nkaraf.log tail:\n" + karafLogTail(40));
        }

        // the broker's http:// transport: its own Jetty ee11 server and XStream wire format
        assertHttpTransportServlet("http://127.0.0.1:" + httpPort + "/", 120_000);

        // hyte-cxf-jaxrs sample endpoint on the console feature set (identical marshaling verification)
        waitForInContainerFlow("http://127.0.0.1:8181/api/sample-app/sample/payload", 300_000);
        SampleFlowVerifier.verify("http://127.0.0.1:8181/api/sample-app");

        // a pax-web WebSocket through the default Jetty configuration (cross-origin module off)
        waitForWebSocketEcho(120_000);
        assertWebSocketEchoAfterIdle("http://127.0.0.1:" + HTTP_PORT, 5_000);
        assertWebSocketEchoAfterIdle("https://other.example", 0);

        // every console feature must report Started on the karaf FeaturesMBean
        assertFeaturesStarted(rmiRegistryPort, rmiServerPort, Set.of(
                "instance", "package", "log", "ssh", "framework", "system", "eventadmin", "feature",
                "shell", "shell-compat", "service", "jaas", "jndi",
                "deployer", "jaas-deployer", "diagnostic", "wrap", "bundle", "config",
                "aries-blueprint", "jasypt-encryption", "scr", "management",
                "pax-url-wrap", "pax-web-http-war", "pax-web-karaf", "pax-web-jetty-websockets",
                "hyte-activemq-broker", "hyte-cxf-jaxrs", "camel-jms", "hyte-model", "hyte-db"));

        // jasypt-encryption (Karaf) and hyte-activemq-broker both need jasypt: one bundle provides it
        assertSingleExporter("org.jasypt.encryption.pbe");
    }

    /** package:exports -d only reports the same package at the same version; this counts any version. */
    private void assertSingleExporter(String packageName) throws Exception {
        String exports = karafClient("package:exports --no-format");
        List<String> exporters = exports.lines()
                .filter(line -> line.split("\t")[0].trim().equals(packageName)).toList();
        if (exporters.size() != 1) {
            throw new AssertionError(packageName + " must have one exporter, found " + exporters.size() + ":\n  "
                    + String.join("\n  ", exporters) + "\npackage:exports:\n" + head(exports));
        }
    }

    /** Replaces the distro's whole featuresBoot block (up to the blank line ending it). */
    private void replaceFeaturesBoot(String newBlock) throws Exception {
        Path featuresCfg = distroHome.resolve("etc/org.apache.karaf.features.cfg");
        String cfg = Files.readString(featuresCfg, StandardCharsets.UTF_8);
        int start = cfg.indexOf("featuresBoot = ");
        int end = cfg.indexOf("\n\n", start);
        if (start < 0 || end < 0) {
            throw new AssertionError("could not locate the featuresBoot block in " + featuresCfg);
        }
        Files.writeString(featuresCfg, cfg.substring(0, start) + newBlock + cfg.substring(end),
                StandardCharsets.UTF_8);
    }

    /**
     * Sends OPTIONS to the broker's http transport until its tunnel servlet answers: the servlet
     * adds "Accepts-Encoding: gzip", so a 200 with that header comes from ActiveMQ's own Jetty
     * server, which mounts only after the transport created its (XStream) wire format.
     */
    private void assertHttpTransportServlet(String url, long timeoutMillis) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMillis;
        HttpClient client = HttpClient.newHttpClient();
        String last = "no response";
        while (System.currentTimeMillis() < deadline) {
            try {
                HttpResponse<Void> response = client.send(
                        HttpRequest.newBuilder(URI.create(url))
                                .method("OPTIONS", HttpRequest.BodyPublishers.noBody())
                                .timeout(java.time.Duration.ofSeconds(15))
                                .build(),
                        HttpResponse.BodyHandlers.discarding());
                if (response.statusCode() == 200
                        && response.headers().firstValue("Accepts-Encoding").isPresent()) {
                    return;
                }
                last = "HTTP " + response.statusCode() + " " + response.headers().map();
            } catch (Exception e) {
                last = e.toString();
            }
            Thread.sleep(1000);
        }
        throw new AssertionError("broker http:// transport servlet never answered at " + url + ": " + last
                + "\nkaraf.log tail:\n" + karafLogTail(40));
    }

    /**
     * Opens a real WebSocket to the broker's ws transport with the STOMP subprotocol, sends a
     * STOMP CONNECT frame, and returns the first frame the broker answers (CONNECTED on success).
     * Retries while the ws connector is still mounting.
     */
    private String stompHandshakeOverWebSocket(String wsUrl, long timeoutMillis) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMillis;
        Exception last = null;
        HttpClient client = HttpClient.newHttpClient();
        while (System.currentTimeMillis() < deadline) {
            CompletableFuture<String> firstFrame = new CompletableFuture<>();
            try {
                WebSocket webSocket = client.newWebSocketBuilder()
                        .subprotocols("v12.stomp", "stomp")
                        .buildAsync(URI.create(wsUrl), new WebSocket.Listener() {
                            private final StringBuilder buffer = new StringBuilder();

                            @Override
                            public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean lastPart) {
                                buffer.append(data);
                                if (lastPart) {
                                    firstFrame.complete(buffer.toString());
                                }
                                ws.request(1);
                                return null;
                            }
                        })
                        .get(15, TimeUnit.SECONDS);
                try {
                    webSocket.sendText("CONNECT\naccept-version:1.2\nhost:localhost\n\n\0", true)
                            .get(15, TimeUnit.SECONDS);
                    return firstFrame.get(30, TimeUnit.SECONDS);
                } finally {
                    webSocket.abort();
                }
            } catch (Exception e) {
                last = e;
            }
            Thread.sleep(1000);
        }
        throw new AssertionError("broker ws:// transport never completed a STOMP handshake at " + wsUrl
                + "\nkaraf.log tail:\n" + karafLogTail(40), last);
    }

}
