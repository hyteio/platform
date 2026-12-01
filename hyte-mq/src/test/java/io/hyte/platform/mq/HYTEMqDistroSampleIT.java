package io.hyte.platform.mq;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.Test;

import io.hyte.platform.sample.SampleFlowVerifier;
import io.hyte.platform.sample.SampleServer;

/**
 * Boots the ASSEMBLED hyte-mq distribution, provisions a minimal broker configuration into it (the
 * same post-install mechanism the HYTE console uses: an activemq xbean XML plus an
 * {@code org.apache.activemq.server-*.cfg} factory config), waits for the broker's OpenWire
 * transport, then runs the sample alignment flow (JAX-RS -> Camel -> JMS request/response -> Jackson)
 * in-container on hyte-rest and camel-jms, and again from this JVM (CXF on Jetty) with the JMS leg
 * pointed at the distribution's broker over tcp://.
 */
public class HYTEMqDistroSampleIT extends DistroTestSupport {

    @Test
    public void sampleFlowAgainstAssembledDistribution() throws Exception {
        assumeSupportedJava();
        unpackDistro(Path.of(System.getProperty("hyte.mq.workdir")));

        int brokerPort = freePort();
        int httpPort = freePort();

        writeBrokerConfig("hyte-it",
                "            <transportConnector name=\"openwire\" uri=\"tcp://127.0.0.1:" + brokerPort + "\"/>");

        // in-container path: the h2 feature (hyte-db) for the sample's database; hyte-rest,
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
        startDistro(java.util.Map.of());
        waitForOpenWire(brokerPort, 180_000);

        String brokerUrl = "tcp://127.0.0.1:" + brokerPort + "?wireFormat.maxInactivityDuration=0";

        // IN-CONTAINER endpoint: the deployed bundle's SCR component runs the Camel JMS route inside
        // Karaf (visible to camel:route-list) and hyte-rest publishes its JAX-RS resource on the
        // platform bus (context /api); the identical verification runs against it. The component
        // activates after the broker, and hyte-rest publishes once the resource registers, so wait
        // until the WHOLE in-container flow answers (a real POST returning 200) before running the
        // strict verification.
        String inContainer = "http://127.0.0.1:8181/api/sample-app";
        waitForInContainerFlow(inContainer + "/sample/payload", 300_000);
        SampleFlowVerifier.verify(inContainer);

        // in-container JDBC write through the container's h2, read back from this JVM over AUTO_SERVER
        SampleFlowVerifier.writeNote(inContainer, "mq-note-1");
        waitForNote("mq-note-1", 120_000);

        // run the identical payload verification against the JVM-side stack (SampleServer), proving
        // the aligned libraries work outside karaf too (payload marshaling only)
        try (SampleServer server = new SampleServer(httpPort, brokerUrl)) {
            SampleFlowVerifier.verify(server.getBaseAddress());
        }
    }
}
