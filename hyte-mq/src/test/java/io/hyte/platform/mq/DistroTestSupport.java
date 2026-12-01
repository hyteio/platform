package io.hyte.platform.mq;

import java.io.File;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;

import org.junit.After;

/**
 * Shared plumbing for integration tests that boot the ASSEMBLED hyte-mq distribution: tarball
 * unpack, broker provisioning (the post-install xbean + server-factory cfg mechanism the HYTE
 * console uses), sample-bundle hot deploy (with its hyte-rest endpoint configuration and, where the
 * distribution does not ship it, the h2 test fixture),
 * start/stop lifecycle with a pkill fallback, and the readiness/diagnostic helpers.
 */
abstract class DistroTestSupport {

    protected Path distroHome;

    /** This line builds and tests on JDK 25 (Karaf 4.5 removed the Subject.getSubject calls JDK 24+ rejects, JEP 486). */
    protected static final int MIN_SUPPORTED_JAVA = 25;

    protected void assumeSupportedJava() {
        int javaMajor = javaMajorVersion();
        if (javaMajor < MIN_SUPPORTED_JAVA) {
            System.err.println("WARNING: skipping " + getClass().getSimpleName() + " -- the build JVM is Java "
                    + javaMajor + "; the distribution integration tests run on Java " + MIN_SUPPORTED_JAVA + "+.");
        }
        org.junit.Assume.assumeTrue("build JVM Java " + javaMajor + " < " + MIN_SUPPORTED_JAVA,
                javaMajor >= MIN_SUPPORTED_JAVA);
    }

    protected void unpackDistro(Path workDir) throws Exception {
        unpackDistro(workDir, "hyte.mq.tarball");
    }

    protected void unpackDistro(Path workDir, String tarballSysprop) throws Exception {
        Path tarball = Path.of(System.getProperty(tarballSysprop));
        if (!Files.isRegularFile(tarball)) {
            throw new AssertionError("distribution tarball not found (run after package): " + tarball);
        }
        deleteRecursively(workDir);
        Files.createDirectories(workDir);
        run(workDir.toFile(), Map.of(), "tar", "-xzf", tarball.toString());
        try (var dirs = Files.list(workDir)) {
            distroHome = dirs.filter(Files::isDirectory).findFirst()
                    .orElseThrow(() -> new AssertionError("no distribution directory unpacked"));
        }
    }

    /** Provisions a broker post-install: xbean XML + org.apache.activemq.server-*.cfg factory config. */
    protected void writeBrokerConfig(String brokerName, String transportConnectors) throws IOException {
        String brokerXml = String.join("\n",
                "<beans xmlns=\"http://www.springframework.org/schema/beans\"",
                "       xmlns:xsi=\"http://www.w3.org/2001/XMLSchema-instance\"",
                "       xsi:schemaLocation=\"http://www.springframework.org/schema/beans http://www.springframework.org/schema/beans/spring-beans.xsd",
                "       http://activemq.apache.org/schema/core http://activemq.apache.org/schema/core/activemq-core.xsd\">",
                "    <broker xmlns=\"http://activemq.apache.org/schema/core\" brokerName=\"" + brokerName
                        + "\" persistent=\"false\" useJmx=\"false\">",
                "        <transportConnectors>",
                transportConnectors,
                "        </transportConnectors>",
                "    </broker>",
                "</beans>", "");
        Path brokerXmlPath = distroHome.resolve("etc/activemq-it.xml");
        Files.writeString(brokerXmlPath, brokerXml, StandardCharsets.UTF_8);
        Files.writeString(distroHome.resolve("etc/org.apache.activemq.server-it.cfg"),
                "broker-name=" + brokerName + "\nconfig=" + brokerXmlPath.toAbsolutePath() + "\n",
                StandardCharsets.UTF_8);
    }

    /**
     * Hot-deploys the sample bundle plus what it needs beyond the product feature set: the
     * hyte-rest endpoint configuration that publishes its JAX-RS resource at /api/sample-app, the h2
     * bundle as a local-repo test fixture (hyte-mq does not ship the hyte-db/h2 feature) and a clean
     * dataset.
     */
    protected void deploySampleBundle() throws Exception {
        deploySampleBundle(true);
    }

    /** @param h2Fixture false when the distribution ships h2 natively (hyte-db) */
    protected void deploySampleBundle(boolean h2Fixture) throws Exception {
        Files.copy(Path.of(System.getProperty("hyte.sample.jar")),
                Files.createDirectories(distroHome.resolve("deploy")).resolve("sample.jar"));
        Files.writeString(distroHome.resolve("etc/io.hyte.platform.rest.endpoint-sample.cfg"), String.join("\n",
                "address = /sample-app",
                "resources.target = (hyte.rest.endpoint=sample)",
                "providers.target = (hyte.rest.provider=sample-jackson)", ""), StandardCharsets.UTF_8);
        if (h2Fixture) {
            String h2Version = System.getProperty("hyte.h2.version");
            Path h2Dir = Files.createDirectories(distroHome.resolve("local-repo/com/h2database/h2/" + h2Version));
            Files.copy(Path.of(System.getProperty("hyte.h2.jar")), h2Dir.resolve("h2-" + h2Version + ".jar"));
        }
        deleteRecursively(distroHome.resolve(SAMPLE_DB_DIR));
    }

    /** The sample's file database under the container (SampleContainer's default jdbcUrl). */
    protected static final String SAMPLE_DB_DIR = "data/it-db";

    protected String sampleJdbcUrl() {
        return "jdbc:h2:file:" + distroHome.resolve(SAMPLE_DB_DIR + "/sampledb") + ";AUTO_SERVER=TRUE";
    }

    /** Polls the sample's notes table (over H2 AUTO_SERVER) until the row is present exactly once. */
    protected void waitForNote(String content, long timeoutMillis) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMillis;
        Exception lastError = null;
        int lastCount = -1;
        while (System.currentTimeMillis() < deadline) {
            try {
                lastCount = countNotes(content);
                lastError = null;
                if (lastCount == 1) {
                    return;
                }
            } catch (Exception e) {
                // table/db not queryable yet (still starting, or a real fault): keep polling, keep the cause
                lastError = e;
            }
            Thread.sleep(1000);
        }
        throw new AssertionError("note '" + content + "' never appeared in " + sampleJdbcUrl()
                + (lastError != null ? "\nlast query error: " + lastError : "\nlast row count: " + lastCount)
                + "\nkaraf.log tail:\n" + karafLogTail(40));
    }

    protected int countNotes(String content) throws Exception {
        try (java.sql.Connection jdbc = java.sql.DriverManager.getConnection(sampleJdbcUrl());
             java.sql.PreparedStatement select = jdbc.prepareStatement(
                     "SELECT COUNT(*) FROM " + io.hyte.platform.sample.SampleResource.NOTES_TABLE + " WHERE CONTENT = ?")) {
            select.setString(1, content);
            try (java.sql.ResultSet resultSet = select.executeQuery()) {
                resultSet.next();
                return resultSet.getInt(1);
            }
        }
    }

    /** The distribution's FIXED ports: pax-web HTTP (in-container endpoint) and karaf SSH. */
    protected static final int HTTP_PORT = 8181;
    protected static final int SSH_PORT = 8101;

    /**
     * Fails fast if a distribution's fixed ports are already bound -- almost always a leftover
     * karaf from a prior run that did not shut down (the container binds HTTP 8181 / SSH 8101 at
     * fixed ports, so an orphan silently poisons this run: the new container can't bind, and
     * requests hit the stale instance while assertions read this run's separate data). Call before
     * the first {@link #startDistro} so the diagnosis is the actual cause, not a downstream timeout.
     */
    protected void assertNoConflictingInstance() {
        for (int port : new int[] {HTTP_PORT, SSH_PORT}) {
            if (isPortBound(port)) {
                throw new AssertionError("port " + port + " is already in use before the distribution starts"
                        + " -- a previous karaf instance is almost certainly still running (fixed ports 8181/8101"
                        + " are shared across runs). Stop it before retrying, e.g.:  pkill -9 -f karaf.base");
            }
        }
    }

    /** True if something is listening on the loopback port (a free port refuses the connect). */
    private static boolean isPortBound(int port) {
        try (Socket probe = new Socket()) {
            probe.connect(new java.net.InetSocketAddress("127.0.0.1", port), 1000);
            return true; // connect succeeded -> something is listening
        } catch (Exception e) {
            return false; // connection refused / no listener
        }
    }

    protected void startDistro(Map<String, String> extraEnv) throws Exception {
        run(distroHome.toFile(), extraEnv, distroHome.resolve("bin/start").toString());
    }

    /** OpenWire brokers send a WireFormatInfo frame immediately on connect. */
    protected void waitForOpenWire(int port, long timeoutMillis) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMillis;
        Exception last = null;
        while (System.currentTimeMillis() < deadline) {
            try (Socket socket = new Socket("127.0.0.1", port)) {
                socket.setSoTimeout(5000);
                if (socket.getInputStream().read() >= 0) {
                    return;
                }
            } catch (Exception e) {
                last = e;
            }
            Thread.sleep(1000);
        }
        throw new AssertionError("broker OpenWire transport never came up on port " + port
                + "\nkaraf.log/hyte.log ERRORs:\n" + karafLogErrors(15)
                + "\nboot feature failure:\n" + karafLogMatching(12, "Caused by", "Unable to resolve",
                        "Error downloading", "Unknown protocol", "Error locking")
                + "\nkaraf.log tail:\n" + karafLogTail(40), last);
    }

    /**
     * Polls until the full in-container flow (hyte-rest endpoint + Camel route + JMS + broker) answers
     * 200. Each probe is bounded (a not-yet-started route makes the JAX-RS resource block on the
     * camel-jms request timeout, ~20s server-side), and the status transition history plus the
     * karaf.log ERROR lines ride in the failure for CI diagnosis.
     */
    protected void waitForInContainerFlow(String url, long timeoutMillis) throws Exception {
        long start = System.currentTimeMillis();
        long deadline = start + timeoutMillis;
        int lastCode = Integer.MIN_VALUE;
        String lastBody = "";
        StringBuilder history = new StringBuilder();
        while (System.currentTimeMillis() < deadline) {
            int code;
            try {
                java.net.HttpURLConnection connection =
                        (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
                connection.setConnectTimeout(10_000);
                connection.setReadTimeout(30_000);
                connection.setRequestMethod("POST");
                connection.setRequestProperty("Content-Type", "application/json");
                connection.setDoOutput(true);
                try (java.io.OutputStream out = connection.getOutputStream()) {
                    out.write("{\"SampleRequest\":{\"note\":\"readiness-probe\"}}".getBytes(StandardCharsets.UTF_8));
                }
                code = connection.getResponseCode();
                if (code == 200) {
                    return;
                }
                java.io.InputStream err = connection.getErrorStream();
                lastBody = err == null ? "" : new String(err.readAllBytes(), StandardCharsets.UTF_8);
            } catch (Exception e) {
                code = -1;
                lastBody = String.valueOf(e);
            }
            if (code != lastCode) {
                history.append('+').append((System.currentTimeMillis() - start) / 1000).append("s=")
                        .append(code == -1 ? "io-error" : String.valueOf(code)).append(' ');
                lastCode = code;
            }
            Thread.sleep(1000);
        }
        throw new AssertionError("in-container flow never became ready at " + url
                + "\nprobe status history: " + history
                + "\nlast status: " + lastCode + "\nlast body: " + head(lastBody)
                + "\nkaraf.log ERRORs:\n" + karafLogErrors(15)
                + "\nkaraf.log JMS/listener recovery WARNs:\n"
                + karafLogMatching(15, "trying to recover", "Could not refresh", "Setup of JMS message listener",
                        "temporary destination", "recovery")
                + "\nkaraf JVM threads (JMS/broker/camel):\n" + karafThreadDump()
                + "\nkaraf.log tail:\n" + karafLogTail(60));
    }

    /**
     * Thread-dumps the karaf JVM (jstack) at failure time: a reply consumer that hangs silently --
     * no listener-recovery WARNs -- can only be diagnosed from its thread stack. The full dump is
     * saved next to karaf.log (for CI artifact archiving); the assertion carries just the
     * JMS/broker/camel-related thread stacks.
     */
    protected String karafThreadDump() {
        try {
            String pid = karafPid();
            if (pid.isEmpty()) {
                Process pgrep = new ProcessBuilder("pgrep", "-f", distroHome.toString()).start();
                pid = new String(pgrep.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim()
                        .lines().findFirst().orElse("");
                pgrep.waitFor();
            }
            if (pid.isEmpty()) {
                return "(karaf process not found for jstack)";
            }
            Path jstack = Path.of(System.getProperty("java.home"), "bin", "jstack");
            ProcessBuilder builder = new ProcessBuilder(jstack.toString(), "-l", pid);
            builder.redirectErrorStream(true);
            Process dumper = builder.start();
            String dump = new String(dumper.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            if (dumper.waitFor() != 0) {
                return "(jstack failed for pid " + pid + ": " + dump.substring(0, Math.min(dump.length(), 500)) + ")";
            }
            Path dumpFile = distroHome.resolve("data/log/threaddump-" + System.currentTimeMillis() + ".txt");
            Files.writeString(dumpFile, dump, StandardCharsets.UTF_8);

            // pull out only the threads that can explain a stuck JMS reply path
            StringBuilder relevant = new StringBuilder("(full dump: " + dumpFile + ")\n");
            for (String block : dump.split("\n\n")) {
                String header = block.lines().findFirst().orElse("");
                if (header.startsWith("\"") && (block.contains("JmsConsumer") || block.contains("ReplyManager")
                        || block.contains("activemq") || block.contains("ActiveMQ") || block.contains("camel")
                        || block.contains("VMTransport") || block.contains("listenerContainer")
                        || block.contains("DefaultMessageListenerContainer"))) {
                    relevant.append(block).append("\n\n");
                    if (relevant.length() > 12_000) {
                        relevant.append("(truncated; see full dump file)");
                        break;
                    }
                }
            }
            return relevant.toString();
        } catch (Exception e) {
            return "(thread dump unavailable: " + e + ")";
        }
    }

    /** The first karaf.log lines containing any of the needles (case-sensitive), for diagnostics. */
    protected String karafLogMatching(int maxLines, String... needles) {
        try {
            java.util.List<String> hits = new java.util.ArrayList<>();
            for (String line : Files.readAllLines(distroHome.resolve("data/log/karaf.log"))) {
                for (String needle : needles) {
                    if (line.contains(needle)) {
                        hits.add(line);
                        break;
                    }
                }
                if (hits.size() >= maxLines) {
                    break;
                }
            }
            return hits.isEmpty() ? "(none)" : String.join("\n", hits);
        } catch (Exception e) {
            return "(karaf.log unreadable: " + e + ")";
        }
    }

    /** The first ERROR lines from karaf.log (stack frames excluded), for failure diagnostics. */
    protected String karafLogErrors(int maxLines) {
        try {
            java.util.List<String> errors = new java.util.ArrayList<>();
            // io.hyte.* loggers write to hyte.log, everything else to karaf.log
            java.util.List<String> lines = new java.util.ArrayList<>(Files.readAllLines(distroHome.resolve("data/log/karaf.log")));
            Path hyteLog = distroHome.resolve("data/log/hyte.log");
            if (Files.isRegularFile(hyteLog)) {
                lines.addAll(Files.readAllLines(hyteLog));
            }
            for (String line : lines) {
                if (line.contains("| ERROR |") && errors.size() < maxLines) {
                    errors.add(line);
                }
            }
            return errors.isEmpty() ? "(none)" : String.join("\n", errors);
        } catch (Exception e) {
            return "(karaf.log unreadable: " + e + ")";
        }
    }

    protected String karafLogTail(int lines) {
        try {
            java.util.List<String> all = Files.readAllLines(distroHome.resolve("data/log/karaf.log"));
            return String.join("\n", all.subList(Math.max(0, all.size() - lines), all.size()));
        } catch (Exception e) {
            return "(karaf.log unreadable: " + e + ")";
        }
    }

    protected static String head(String s) {
        return s == null ? "" : s.substring(0, Math.min(s.length(), 500));
    }

    @After
    public void stopDistro() {
        if (distroHome == null) {
            return;
        }
        shutdownContainer();
        try {
            deleteRecursively(distroHome.resolve(SAMPLE_DB_DIR)); // clean dataset at shutdown too
        } catch (IOException ignored) {
            // best effort
        }
    }

    /** Stops the container WITHOUT touching its data -- restart scenarios call this mid-test. */
    protected void shutdownContainer() {
        if (!isKarafRunning()) {
            return; // already down (a test may end with the container stopped)
        }
        try {
            run(distroHome.toFile(), Map.of(), distroHome.resolve("bin/stop").toString());
            for (int i = 0; i < 30 && isKarafRunning(); i++) {
                Thread.sleep(1000);
            }
        } catch (Exception e) {
            // fall through to the hard kill below
        }
        if (isKarafRunning()) {
            killContainer();
        }
    }

    /** Hard-kills the container (kill -9) -- crash-recovery scenarios call this directly. */
    protected void killContainer() {
        try {
            String pid = karafPid();
            if (!pid.isEmpty()) {
                new ProcessBuilder("kill", "-9", pid).start().waitFor();
            } else {
                new ProcessBuilder("pkill", "-9", "-f", distroHome.toString()).start().waitFor();
            }
            for (int i = 0; i < 10 && isKarafRunning(); i++) {
                Thread.sleep(500);
            }
        } catch (Exception ignored) {
            // best effort
        }
    }

    /**
     * Process liveness via karaf.pid + kill -0: pgrep/pkill -f does not reliably match karaf's
     * very long java command line on macOS, which let consecutive ITs overlap their containers.
     */
    protected boolean isKarafRunning() {
        try {
            String pid = karafPid();
            if (!pid.isEmpty()) {
                return new ProcessBuilder("kill", "-0", pid).start().waitFor() == 0;
            }
            Process p = new ProcessBuilder("pgrep", "-f", distroHome.toString()).start();
            return p.waitFor() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    protected String karafPid() {
        try {
            Path pidFile = distroHome.resolve("karaf.pid");
            return Files.isRegularFile(pidFile)
                    ? Files.readString(pidFile, StandardCharsets.UTF_8).trim() : "";
        } catch (Exception e) {
            return "";
        }
    }

    protected static void run(File workingDir, Map<String, String> extraEnv, String... command) throws Exception {
        ProcessBuilder builder = new ProcessBuilder(command).directory(workingDir).inheritIO();
        builder.environment().put("JAVA_HOME", System.getProperty("java.home"));
        builder.environment().putAll(extraEnv);
        int exit = builder.start().waitFor();
        if (exit != 0) {
            throw new AssertionError("command failed (" + exit + "): " + String.join(" ", command));
        }
    }

    /** Parses java.specification.version ("11", "21", "25", legacy "1.8") to the major version. */
    protected static int javaMajorVersion() {
        String spec = System.getProperty("java.specification.version", "11");
        return Integer.parseInt(spec.startsWith("1.") ? spec.substring(2) : spec);
    }

    protected static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    /** Asserts the given features report Installed=true on the karaf FeaturesMBean. */
    protected void assertFeaturesStarted(int rmiRegistryPort, int rmiServerPort, Set<String> required)
            throws Exception {
        javax.management.remote.JMXServiceURL serviceUrl = new javax.management.remote.JMXServiceURL("service:jmx:rmi://127.0.0.1:" + rmiServerPort
                + "/jndi/rmi://127.0.0.1:" + rmiRegistryPort + "/karaf-root");
        Map<String, Object> env = Map.of(javax.management.remote.JMXConnector.CREDENTIALS, new String[] {"admin", "admin"});
        long deadline = System.currentTimeMillis() + 120_000;
        Exception last = null;
        while (System.currentTimeMillis() < deadline) {
            try (javax.management.remote.JMXConnector connector = javax.management.remote.JMXConnectorFactory.connect(serviceUrl, env)) {
                javax.management.MBeanServerConnection connection = connector.getMBeanServerConnection();
                javax.management.openmbean.TabularData features = (javax.management.openmbean.TabularData) connection.getAttribute(
                        new javax.management.ObjectName("org.apache.karaf:type=feature,name=root"), "Features");
                java.util.Set<String> installed = new java.util.HashSet<>();
                for (Object row : features.values()) {
                    javax.management.openmbean.CompositeData feature = (javax.management.openmbean.CompositeData) row;
                    if (Boolean.TRUE.equals(feature.get("Installed"))) {
                        installed.add(String.valueOf(feature.get("Name")));
                    }
                }
                java.util.Set<String> missing = new java.util.TreeSet<>(required);
                missing.removeAll(installed);
                if (missing.isEmpty()) {
                    return;
                }
                throw new AssertionError("console features not Started: " + missing
                        + "\nkaraf.log tail:\n" + karafLogTail(40));
            } catch (AssertionError e) {
                throw e;
            } catch (Exception e) {
                last = e; // JMX connector may mount slightly after the broker -- keep polling
            }
            Thread.sleep(2000);
        }
        throw new AssertionError("karaf JMX FeaturesMBean never became reachable at " + serviceUrl, last);
    }

    protected static void deleteRecursively(Path path) throws IOException {
        if (Files.exists(path)) {
            try (var walk = Files.walk(path)) {
                walk.sorted(java.util.Comparator.reverseOrder()).map(Path::toFile).forEach(File::delete);
            }
        }
    }
}
