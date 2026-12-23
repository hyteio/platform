package io.hyte.platform.mq;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import jakarta.jms.Connection;
import jakarta.jms.MessageConsumer;
import jakarta.jms.MessageProducer;
import jakarta.jms.Queue;
import jakarta.jms.Session;
import jakarta.jms.TextMessage;

import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordedFrame;
import jdk.jfr.consumer.RecordingFile;

import org.apache.activemq.ActiveMQConnectionFactory;
import org.junit.Test;

import io.hyte.platform.sample.SampleFlowVerifier;

/**
 * Release gates on the ASSEMBLED product distributions, booted with their own boot lists:
 * <ul>
 *   <li><b>offline</b> ({@link #assertOfflineBoot}): everything the boot installs ships in the
 *       distribution; nothing is fetched, nothing fails, every bundle is Active, no forbidden spec
 *       bundle, no package exported twice;</li>
 *   <li><b>container JDK</b> ({@link #assertContainerJdk}): the distribution runs on the requested
 *       JDK ({@code hyte.it.java.home}; the CI matrix sets it per vendor and version);</li>
 *   <li><b>SecurityManager removal</b> ({@link #assertJaasOnCurrentJdk}): SSH and JMX (RBAC) logins
 *       work on JDK 25+, where Subject.getSubject throws (JEP 486);</li>
 *   <li><b>web server</b> ({@link #assertWebServer}): pax-web applied every Jetty file of
 *       etc/org.ops4j.pax.web.cfg and the security response headers are sent;</li>
 *   <li><b>JAXB</b> ({@link #assertJaxbLookup}): {@code JAXBContext.newInstance} works in a bundle that
 *       imports only the JAXB API;</li>
 *   <li><b>virtual threads</b> (hyte-mq): with the broker's virtual-thread task runner and Camel's
 *       virtual threads on, a JFR recording from JVM start must show virtual threads started and
 *       none pinned while the in-container flow and OpenWire clients carry traffic. Pins during
 *       start-up are reported, not failed: they come from first-use class loading, which JDK 25
 *       cannot unmount (JEP 491). No pin may last 20 ms or more anywhere.</li>
 * </ul>
 */
public class HYTEDistroGateIT extends DistroTestSupport {

    private static final String JFR_RECORDING = "hytevt";
    private static final Duration LONG_PIN = Duration.ofMillis(20);
    /** The stages of the distributions' featuresBoot: "(wrap)", then everything else. */
    private static final int BOOT_STAGES = 2;

    @Test
    public void hytemqOfflineJaasAndVirtualThreads() throws Exception {
        assumeSupportedJava();
        unpackDistro(Path.of(System.getProperty("hyte.gate.workdir")).resolve("mq"));

        int openwirePort = freePort();
        int rmiRegistryPort = freePort();
        int rmiServerPort = freePort();
        writeBrokerConfig("hyte-it",
                "            <transportConnector name=\"openwire\" uri=\"tcp://127.0.0.1:" + openwirePort + "\"/>",
                "virtualThreadTaskRunner=\"true\"");
        // the sample (in-container traffic) needs h2: appended after the boot list's (wrap) stage
        appendBootFeature("hyte-db");
        deploySampleBundle();
        deployJaxbProbeBundle();

        Path jfc = distroHome.resolve("etc/hyte-vt.jfc");
        copyTestResource("vt.jfc", jfc);
        Path recording = distroHome.resolve("data/hyte-vt.jfr");
        appendJavaOpts("-XX:StartFlightRecording=name=" + JFR_RECORDING + ",settings=" + jfc
                + ",filename=" + recording + ",dumponexit=true -Dcamel.threads.virtual.enabled=true");

        assertNoConflictingInstance();
        startDistro(Map.of(
                "ORG_APACHE_KARAF_MANAGEMENT_RMIREGISTRYPORT", String.valueOf(rmiRegistryPort),
                "ORG_APACHE_KARAF_MANAGEMENT_RMISERVERPORT", String.valueOf(rmiServerPort)));
        waitForOpenWire(openwirePort, 180_000);
        String base = "http://127.0.0.1:" + HTTP_PORT + "/api/sample-app";
        waitForInContainerFlow(base + "/sample/payload", 300_000);

        // warm-up: first use loads the request paths' classes
        String brokerUrl = "tcp://127.0.0.1:" + openwirePort;
        for (int i = 0; i < 20; i++) {
            SampleFlowVerifier.verify(base);
        }
        openWireRoundTrip(brokerUrl, "gate.warmup", 200);

        Instant windowStart = Instant.now();
        for (int i = 0; i < 100; i++) {
            SampleFlowVerifier.verify(base);
        }
        openWireRoundTrip(brokerUrl, "gate.steady", 2000);
        Instant windowEnd = Instant.now();

        assertContainerJdk();
        assertOfflineBoot();
        assertJaxbLookup(30_000);
        assertWebServer();
        assertJaasOnCurrentJdk(rmiRegistryPort, rmiServerPort);
        assertVirtualThreads(recording, windowStart, windowEnd);
    }

    @Test
    public void hytedbOfflineAndJaas() throws Exception {
        assumeSupportedJava();
        unpackDistro(Path.of(System.getProperty("hyte.gate.workdir")).resolve("db"), "hyte.db");
        int rmiRegistryPort = freePort();
        int rmiServerPort = freePort();
        deployJaxbProbeBundle();
        assertNoConflictingInstance();
        startDistro(Map.of(
                "ORG_APACHE_KARAF_MANAGEMENT_RMIREGISTRYPORT", String.valueOf(rmiRegistryPort),
                "ORG_APACHE_KARAF_MANAGEMENT_RMISERVERPORT", String.valueOf(rmiServerPort)));
        waitForBootFeatures(180_000);
        assertContainerJdk();
        assertOfflineBoot();
        assertJaxbLookup(30_000);
        assertWebServer();
        assertJaasOnCurrentJdk(rmiRegistryPort, rmiServerPort);
    }

    /** The default Jetty files are all applied, and a response carries the security headers. */
    private void assertWebServer() throws Exception {
        assertJettyConfigurationApplied(DEFAULT_JETTY_FILES);
        HttpResponse<Void> response = HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + HTTP_PORT + "/"))
                        .timeout(Duration.ofSeconds(30)).build(),
                HttpResponse.BodyHandlers.discarding());
        assertSecurityHeaders("web server", response.headers());
    }

    /** Appends a feature as the last entry of the distribution's featuresBoot block. */
    private void appendBootFeature(String feature) throws Exception {
        Path featuresCfg = distroHome.resolve("etc/org.apache.karaf.features.cfg");
        String cfg = Files.readString(featuresCfg, StandardCharsets.UTF_8);
        int boot = cfg.indexOf("featuresBoot = ");
        int end = cfg.indexOf("\n\n", boot);
        if (boot < 0 || end < 0) {
            throw new AssertionError("could not locate the featuresBoot block in " + featuresCfg);
        }
        Files.writeString(featuresCfg, cfg.substring(0, end) + ", \\\n    " + feature + cfg.substring(end),
                StandardCharsets.UTF_8);
    }

    /**
     * Waits for the boot features to finish: karaf logs "Done." from the features service after each stage
     * of featuresBoot, which are "(wrap)" and then everything else.
     */
    private void waitForBootFeatures(long timeoutMillis) throws Exception {
        Path log = distroHome.resolve("data/log/karaf.log");
        long deadline = System.currentTimeMillis() + timeoutMillis;
        while (System.currentTimeMillis() < deadline) {
            if (Files.isRegularFile(log) && Files.readAllLines(log).stream()
                    .filter(l -> l.contains("FeaturesServiceImpl") && l.contains("Done.")).count() >= BOOT_STAGES) {
                Thread.sleep(5000); // let the last bundles of the boot start
                return;
            }
            Thread.sleep(1000);
        }
        throw new AssertionError("boot features never completed\nkaraf.log tail:\n" + karafLogTail(40));
    }

    /** Sends and receives {@code messages} text messages over OpenWire (broker virtual-thread task runner). */
    private static void openWireRoundTrip(String brokerUrl, String queueName, int messages) throws Exception {
        try (Connection connection = new ActiveMQConnectionFactory(brokerUrl).createConnection()) {
            connection.start();
            Session session = connection.createSession(false, Session.AUTO_ACKNOWLEDGE);
            Queue queue = session.createQueue(queueName);
            MessageProducer producer = session.createProducer(queue);
            MessageConsumer consumer = session.createConsumer(queue);
            for (int i = 0; i < messages; i++) {
                producer.send(session.createTextMessage("m" + i));
            }
            for (int i = 0; i < messages; i++) {
                TextMessage received = (TextMessage) consumer.receive(10_000);
                if (received == null || !("m" + i).equals(received.getText())) {
                    throw new AssertionError("OpenWire round trip on " + queueName + " lost message " + i);
                }
            }
        }
    }

    private void assertVirtualThreads(Path recording, Instant windowStart, Instant windowEnd) throws Exception {
        Path dump = recording.resolveSibling("hyte-vt-dump.jfr");
        ProcessBuilder jcmd = new ProcessBuilder(jdkTool("jcmd").toString(),
                karafPid(), "JFR.dump", "name=" + JFR_RECORDING, "filename=" + dump).redirectErrorStream(true);
        Process process = jcmd.start();
        String jcmdOutput = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (process.waitFor() != 0 || !Files.isRegularFile(dump)) {
            throw new AssertionError("JFR.dump failed: " + head(jcmdOutput));
        }
        long started = 0;
        List<RecordedEvent> pins = new ArrayList<>();
        for (RecordedEvent event : RecordingFile.readAllEvents(dump)) {
            String type = event.getEventType().getName();
            if ("jdk.VirtualThreadStart".equals(type)) {
                started++;
            } else if ("jdk.VirtualThreadPinned".equals(type)) {
                pins.add(event);
            }
        }
        List<RecordedEvent> steady = pins.stream()
                .filter(e -> !e.getStartTime().isBefore(windowStart) && !e.getStartTime().isAfter(windowEnd)).toList();
        List<RecordedEvent> longPins = pins.stream().filter(e -> e.getDuration().compareTo(LONG_PIN) >= 0).toList();
        System.out.println("virtual threads: " + started + " started; " + pins.size() + " pinned in all ("
                + steady.size() + " in the " + Duration.between(windowStart, windowEnd).toMillis()
                + " ms steady-state window, " + longPins.size() + " >= " + LONG_PIN.toMillis() + " ms)");
        if (started == 0) {
            throw new AssertionError("no virtual thread started: the broker/Camel virtual-thread settings did not take effect");
        }
        if (!steady.isEmpty() || !longPins.isEmpty()) {
            StringBuilder detail = new StringBuilder();
            for (RecordedEvent e : (steady.isEmpty() ? longPins : steady).subList(0, Math.min(5, steady.isEmpty() ? longPins.size() : steady.size()))) {
                detail.append("\n  ").append(e.getDuration().toNanos() / 1000).append(" us ")
                        .append(e.getString("pinnedReason")).append(" / ").append(e.getString("blockingOperation"));
                if (e.getStackTrace() != null) {
                    for (RecordedFrame frame : e.getStackTrace().getFrames().subList(0, Math.min(6, e.getStackTrace().getFrames().size()))) {
                        detail.append("\n      at ").append(frame.getMethod().getType().getName()).append('.')
                                .append(frame.getMethod().getName());
                    }
                }
            }
            throw new AssertionError("pinned virtual threads: " + steady.size() + " during steady-state traffic, "
                    + longPins.size() + " lasting >= " + LONG_PIN.toMillis() + " ms" + detail);
        }
    }
}
