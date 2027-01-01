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
 * console uses), sample-bundle hot deploy (with its hyte-cxf-jaxrs endpoint configuration and, where the
 * distribution does not ship it, the h2 test fixture),
 * start/stop lifecycle with a hard-kill fallback, the container JDK ({@code hyte.it.java.home}), unix
 * and Windows scripts, and the readiness/diagnostic helpers.
 */
abstract class DistroTestSupport {

    protected Path distroHome;

    /** This line builds and tests on JDK 25 (Karaf 4.5 removed the Subject.getSubject calls JDK 24+ rejects, JEP 486). */
    protected static final int MIN_SUPPORTED_JAVA = 25;

    /** Windows runs the win64 zip and its .bat scripts; everything else the unix tarball. */
    protected static final boolean WINDOWS =
            System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).startsWith("windows");

    /**
     * The JDK the DISTRIBUTION runs on: {@code hyte.it.java.home} when set (the CI matrix runs the
     * container on JDK N while Maven stays on the build JDK), else the JVM running the tests.
     */
    protected static Path containerJavaHome() {
        String configured = System.getProperty("hyte.it.java.home", "").trim();
        return Path.of(configured.isEmpty() ? System.getProperty("java.home") : configured);
    }

    /** A tool (jcmd, jstack) from the container's JDK, so it can attach to the container JVM. */
    protected static Path jdkTool(String tool) {
        return containerJavaHome().resolve("bin").resolve(WINDOWS ? tool + ".exe" : tool);
    }

    /** The container JDK's major version, from its {@code release} file (JAVA_VERSION="25.0.5"). */
    protected static int containerJavaMajor() throws IOException {
        Path release = containerJavaHome().resolve("release");
        if (!Files.isRegularFile(release)) {
            throw new AssertionError("not a JDK home (no release file): " + containerJavaHome());
        }
        for (String line : Files.readAllLines(release, StandardCharsets.UTF_8)) {
            if (line.startsWith("JAVA_VERSION=")) {
                String version = line.substring("JAVA_VERSION=".length()).replace("\"", "").trim();
                String[] parts = version.split("[.+-]");
                return Integer.parseInt(parts[0].equals("1") && parts.length > 1 ? parts[1] : parts[0]);
            }
        }
        throw new AssertionError("no JAVA_VERSION in " + release);
    }

    /**
     * Skips when the default container JDK (the test JVM) is older than {@code hyte.it.java.min}
     * (default {@value #MIN_SUPPORTED_JAVA}); FAILS when an explicitly requested
     * {@code hyte.it.java.home} is, so a mis-set CI matrix cell never passes by skipping.
     */
    protected void assumeSupportedJava() throws IOException {
        int min = Integer.getInteger("hyte.it.java.min", MIN_SUPPORTED_JAVA);
        int javaMajor = containerJavaMajor();
        if (javaMajor >= min) {
            return;
        }
        if (!System.getProperty("hyte.it.java.home", "").isBlank()) {
            throw new AssertionError("hyte.it.java.home " + containerJavaHome() + " is Java " + javaMajor
                    + "; the distribution integration tests need Java " + min + "+");
        }
        System.err.println("WARNING: skipping " + getClass().getSimpleName() + " -- the test JVM is Java "
                + javaMajor + "; the distribution integration tests run on Java " + min + "+.");
        org.junit.Assume.assumeTrue("container JDK Java " + javaMajor + " < " + min, false);
    }

    protected void unpackDistro(Path workDir) throws Exception {
        unpackDistro(workDir, "hyte.mq");
    }

    /**
     * @param distribution the system-property prefix of the distribution archives:
     *        {@code <distribution>.tarball} (unix) and {@code <distribution>.zip} (Windows)
     */
    protected void unpackDistro(Path workDir, String distribution) throws Exception {
        Path archive = Path.of(System.getProperty(distribution + (WINDOWS ? ".zip" : ".tarball")));
        if (!Files.isRegularFile(archive)) {
            throw new AssertionError("distribution archive not found (run after package): " + archive);
        }
        deleteRecursively(workDir);
        Files.createDirectories(workDir);
        if (WINDOWS) {
            unzip(archive, workDir);
        } else {
            run(workDir.toFile(), Map.of(), "tar", "-xzf", archive.toString());
        }
        try (var dirs = Files.list(workDir)) {
            distroHome = dirs.filter(Files::isDirectory).findFirst()
                    .orElseThrow(() -> new AssertionError("no distribution directory unpacked"));
        }
        installOfflineMavenConfig();
    }

    private static void unzip(Path archive, Path targetDir) throws IOException {
        Path root = targetDir.toAbsolutePath().normalize();
        try (java.util.zip.ZipInputStream zip = new java.util.zip.ZipInputStream(Files.newInputStream(archive))) {
            for (java.util.zip.ZipEntry entry; (entry = zip.getNextEntry()) != null; ) {
                Path target = root.resolve(entry.getName()).normalize();
                if (!target.startsWith(root)) {
                    throw new AssertionError("zip entry outside the target directory: " + entry.getName());
                }
                if (entry.isDirectory()) {
                    Files.createDirectories(target);
                } else {
                    Files.createDirectories(target.getParent());
                    Files.copy(zip, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
    }

    /** A distribution script: {@code bin/<name>} on unix, {@code bin\<name>.bat} through cmd.exe on Windows. */
    protected java.util.List<String> scriptCommand(String name, String... args) {
        java.util.List<String> command = new java.util.ArrayList<>();
        if (WINDOWS) {
            command.add("cmd.exe");
            command.add("/c");
        }
        command.add(distroHome.resolve("bin").resolve(WINDOWS ? name + ".bat" : name).toString());
        command.addAll(java.util.List.of(args));
        return command;
    }

    /**
     * Reports the JDK the running container is on, and asserts it is the requested one
     * ({@link #containerJavaHome}), so a CI matrix cell cannot pass on the wrong JDK.
     */
    protected void assertContainerJdk() throws Exception {
        String javaHome = karafClient("system:property java.home").trim();
        String version = karafClient("system:property java.version").trim();
        String vendor = karafClient("system:property java.vendor").trim();
        System.out.println("container JDK: " + vendor + " " + version + " (" + javaHome + ")");
        if (!Path.of(javaHome).toRealPath().equals(containerJavaHome().toRealPath())) {
            throw new AssertionError("the container runs on " + javaHome + ", not the requested JDK "
                    + containerJavaHome());
        }
    }

    /**
     * Every distribution IT boots OFFLINE: no remote repositories, an offline settings file and an
     * isolated local repository (data/mvn-local-repo-cache). A feature that needs an artifact the
     * distribution does not ship then fails the boot, instead of resolving quietly from ~/.m2 or the
     * network (see {@link #assertOfflineBoot}).
     */
    protected void installOfflineMavenConfig() throws IOException {
        copyTestResource("etc/org.ops4j.pax.url.mvn.cfg-offline", distroHome.resolve("etc/org.ops4j.pax.url.mvn.cfg"));
        copyTestResource("etc/settings.xml", distroHome.resolve("etc/settings.xml"));
    }

    /** Where the offline config points pax-url's local repository: anything here was fetched, not shipped. */
    protected static final String OFFLINE_LOCAL_REPO = "data/mvn-local-repo-cache";

    protected static void copyTestResource(String resource, Path target) throws IOException {
        try (java.io.InputStream in = DistroTestSupport.class.getClassLoader().getResourceAsStream(resource)) {
            if (in == null) {
                throw new AssertionError("test resource not found: " + resource);
            }
            Files.copy(in, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /**
     * Appends JVM options for the CONTAINER JVM only. They go into bin/setenv, which bin/client
     * sources too, so they are guarded to bin/karaf (a client JVM would otherwise start its own JFR
     * recording onto the container's file).
     */
    protected void appendJavaOpts(String options) throws IOException {
        if (WINDOWS) {
            // KARAF_SCRIPT carries its quotes ("start.bat"); start.bat launches karaf.bat, which
            // inherits it, so the container JVM sees start.bat or karaf.bat
            Files.writeString(distroHome.resolve("bin/setenv.bat"),
                    "\r\nset HYTE_IT_SCRIPT=%KARAF_SCRIPT:\"=%\r\n"
                            + "if /I \"%HYTE_IT_SCRIPT%\" == \"start.bat\" set \"EXTRA_JAVA_OPTS=%EXTRA_JAVA_OPTS% " + options + "\"\r\n"
                            + "if /I \"%HYTE_IT_SCRIPT%\" == \"karaf.bat\" set \"EXTRA_JAVA_OPTS=%EXTRA_JAVA_OPTS% " + options + "\"\r\n",
                    StandardCharsets.UTF_8, java.nio.file.StandardOpenOption.APPEND);
            return;
        }
        Files.writeString(distroHome.resolve("bin/setenv"),
                "\nif [ \"$(basename \"$0\")\" = \"karaf\" ]; then\n"
                        + "    export EXTRA_JAVA_OPTS=\"$EXTRA_JAVA_OPTS " + options + "\"\nfi\n",
                StandardCharsets.UTF_8, java.nio.file.StandardOpenOption.APPEND);
    }

    /**
     * Runs a karaf shell command over SSH with bin/client as the distribution's default admin user
     * (the HYTE users.properties overlay) and returns its output.
     */
    protected String karafClient(String command) throws Exception {
        ProcessBuilder builder = new ProcessBuilder(scriptCommand("client",
                "-a", String.valueOf(SSH_PORT), "-u", "admin", "-p", "admin", "-r", "15", "-d", "2", command))
                .directory(distroHome.toFile());
        builder.environment().put("JAVA_HOME", containerJavaHome().toString());
        // isolated user.home: the SSH client otherwise reads the developer's ~/.ssh/config (and
        // known_hosts), and fails on what it cannot parse (e.g. "Match" sections)
        Path clientHome = Files.createDirectories(distroHome.resolve("data/it-client-home"));
        builder.environment().put("KARAF_OPTS", "-Duser.home=" + clientHome);
        // stdout is the command's output; stderr carries client-side noise (host-key and JDK
        // native-access warnings) and is kept only for the failure message
        Path stderr = clientHome.resolve("stderr.txt");
        builder.redirectError(stderr.toFile());
        Process client = builder.start();
        String output = new String(client.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (!client.waitFor(120, java.util.concurrent.TimeUnit.SECONDS) || client.exitValue() != 0) {
            throw new AssertionError("bin/client '" + command + "' failed:\n" + head(output)
                    + "\nstderr:\n" + head(Files.readString(stderr, StandardCharsets.UTF_8)));
        }
        // while SSH is not up yet, the client reports each retry (-r) on stdout, before the command's output
        return output.replaceAll("(?m)^retrying \\(attempt \\d+\\) \\.\\.\\.\\R", "");
    }

    /** Provisions a broker post-install: xbean XML + org.apache.activemq.server-*.cfg factory config. */
    protected void writeBrokerConfig(String brokerName, String transportConnectors) throws IOException {
        writeBrokerConfig(brokerName, transportConnectors, "");
    }

    /**
     * @param brokerAttributes extra {@code <broker>} attributes, e.g. {@code virtualThreadTaskRunner="true"}.
     *        The broker has no MBeans unless they include {@code useJmx="true"}; it then registers them
     *        in Karaf's MBean server, without a connector of its own.
     */
    protected void writeBrokerConfig(String brokerName, String transportConnectors, String brokerAttributes)
            throws IOException {
        boolean jmx = brokerAttributes.contains("useJmx=\"true\"");
        String brokerXml = String.join("\n",
                "<beans xmlns=\"http://www.springframework.org/schema/beans\"",
                "       xmlns:xsi=\"http://www.w3.org/2001/XMLSchema-instance\"",
                "       xsi:schemaLocation=\"http://www.springframework.org/schema/beans http://www.springframework.org/schema/beans/spring-beans.xsd",
                "       http://activemq.apache.org/schema/core http://activemq.apache.org/schema/core/activemq-core.xsd\">",
                "    <broker xmlns=\"http://activemq.apache.org/schema/core\" brokerName=\"" + brokerName
                        + "\" persistent=\"false\" " + (jmx ? "" : "useJmx=\"false\" ") + brokerAttributes + ">",
                jmx ? "        <managementContext><managementContext createConnector=\"false\"/></managementContext>" : "",
                "        <transportConnectors>",
                transportConnectors,
                "        </transportConnectors>",
                "    </broker>",
                "</beans>", "");
        Path brokerXmlPath = distroHome.resolve("etc/activemq-it.xml");
        Files.writeString(brokerXmlPath, brokerXml, StandardCharsets.UTF_8);
        Files.writeString(distroHome.resolve("etc/org.apache.activemq.server-it.cfg"),
                // forward slashes: a .cfg is a properties file, where '\' escapes
                "broker-name=" + brokerName + "\nconfig="
                        + brokerXmlPath.toAbsolutePath().toString().replace('\\', '/') + "\n",
                StandardCharsets.UTF_8);
    }

    /**
     * Hot-deploys the sample bundle plus what it needs beyond the product feature set: the
     * hyte-cxf-jaxrs endpoint configuration that publishes its JAX-RS resource at /api/sample-app, the h2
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
        Files.writeString(distroHome.resolve("etc/io.hyte.cxf.jaxrs.endpoint-sample.cfg"), String.join("\n",
                "address = /sample-app",
                "resources.target = (cxf.jaxrs.endpoint=sample)",
                "providers.target = (cxf.jaxrs.provider=sample-jackson)", ""), StandardCharsets.UTF_8);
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
                        + " are shared across runs). Stop it before retrying"
                        + (WINDOWS ? "." : ", e.g.:  pkill -9 -f karaf.base"));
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
        run(distroHome.toFile(), extraEnv, scriptCommand("start"));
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
     * Polls until the full in-container flow (hyte-cxf-jaxrs endpoint + Camel route + JMS + broker) answers
     * 200. Each probe is bounded (a not-yet-started route makes the JAX-RS resource block on the
     * camel-jms request timeout, ~20s server-side), and the status transition history plus the
     * karaf.log and hyte.log ERROR lines ride in the failure for CI diagnosis.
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
                + "\nkaraf.log/hyte.log ERRORs:\n" + karafLogErrors(15)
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
            java.util.Optional<ProcessHandle> karaf = karafProcess();
            if (karaf.isEmpty()) {
                return "(karaf process not found for jstack)";
            }
            String pid = String.valueOf(karaf.get().pid());
            ProcessBuilder builder = new ProcessBuilder(jdkTool("jstack").toString(), "-l", pid);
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

    /** Bundles that ship Jakarta APIs under forbidden coordinates (see the parent pom's Jakarta API set). */
    private static final java.util.regex.Pattern FORBIDDEN_SPEC = java.util.regex.Pattern.compile(
            "geronimo[./]specs|servicemix[./]specs|jetty\\.toolchain|mvn:javax\\.|com\\.sun\\.(activation|mail)|javax-");

    /**
     * Asserts the running distribution booted fully offline and clean: no ERROR lines (karaf.log and
     * hyte.log), no artifact resolution or download failure, nothing fetched into the isolated local
     * repository, every bundle Active (fragments Resolved), no forbidden spec bundle installed, and
     * no package exported twice.
     */
    protected void assertOfflineBoot() throws Exception {
        java.util.List<String> log = new java.util.ArrayList<>(Files.readAllLines(distroHome.resolve("data/log/karaf.log")));
        log.addAll(hyteLogLines());
        java.util.List<String> problems = new java.util.ArrayList<>();
        log.stream().filter(l -> l.contains("| ERROR |")).limit(10).forEach(l -> problems.add("ERROR: " + head(l)));
        log.stream().filter(l -> l.contains("Error resolving artifact") || l.contains("Could not download")
                || l.contains("Unable to resolve")).limit(10).forEach(l -> problems.add("RESOLUTION: " + head(l)));
        Path fetched = distroHome.resolve(OFFLINE_LOCAL_REPO);
        if (Files.isDirectory(fetched)) {
            try (var files = Files.walk(fetched)) {
                files.filter(Files::isRegularFile).limit(10)
                        .forEach(f -> problems.add("FETCHED (not shipped): " + fetched.relativize(f)));
            }
        }
        for (String line : karafClient("bundle:list -t 0 --no-format").split("\n")) {
            String[] cols = line.split("\t");
            if (cols.length < 2 || !cols[0].trim().matches("\\d+")) {
                continue;
            }
            String state = cols[1].trim();
            // fragments never go Active: karaf lists them Resolved with their hosts
            boolean fragment = state.equals("Resolved") && line.contains("Hosts:");
            if (!state.equals("Active") && !fragment) {
                problems.add("BUNDLE " + state + ": " + line.trim());
            }
        }
        for (String line : karafClient("bundle:list -t 0 -l --no-format").split("\n")) {
            if (FORBIDDEN_SPEC.matcher(line).find()) {
                problems.add("FORBIDDEN SPEC: " + line.trim());
            }
        }
        for (String line : karafClient("package:exports -d --no-format").split("\n")) {
            String trimmed = line.trim();
            // the karaf features extension fragment re-exports its host's package by design
            if (!trimmed.isEmpty() && !trimmed.startsWith("org.apache.karaf.features.extension")) {
                problems.add("DUPLICATE EXPORT: " + trimmed);
            }
        }
        if (!problems.isEmpty()) {
            throw new AssertionError("offline boot of " + distroHome.getFileName() + " is not clean:\n  "
                    + String.join("\n  ", problems) + "\nkaraf.log tail:\n" + karafLogTail(30));
        }
    }

    /**
     * The SecurityManager was removed in JDK 24 (JEP 486): Subject.getSubject throws, and Karaf 4.4
     * failed its SSH login, JMX RBAC and secured shell on it. Asserts both login paths work and no
     * such failure was logged.
     */
    protected void assertJaasOnCurrentJdk(int rmiRegistryPort, int rmiServerPort) throws Exception {
        String whoami = karafClient("jaas:whoami");
        if (!whoami.contains("admin")) {
            throw new AssertionError("SSH login: jaas:whoami did not report admin:\n" + head(whoami));
        }
        assertFeaturesStarted(rmiRegistryPort, rmiServerPort, Set.of("jaas", "management", "ssh"));
        for (String file : new String[] {"karaf.log", "hyte.log"}) {
            Path path = distroHome.resolve("data/log/" + file);
            if (Files.isRegularFile(path)) {
                for (String line : Files.readAllLines(path)) {
                    if (line.contains("getSubject") || line.contains("UnsupportedOperationException")) {
                        throw new AssertionError("SecurityManager-era failure logged in " + file + ": " + head(line));
                    }
                }
            }
        }
    }

    /**
     * pax-web applied the Jetty XML files listed in etc/org.ops4j.pax.web.cfg, every one of them: pax-web
     * logs a file that fails (an unknown class, a bad property) as a WARN and boots without it, so a
     * dead setting would otherwise go unnoticed.
     */
    protected void assertJettyConfigurationApplied(String... files) throws IOException {
        String log = Files.readString(distroHome.resolve("data/log/karaf.log"));
        String processing = karafLogMatching(1, "Processing Jetty configuration from files");
        for (String file : files) {
            if (!processing.contains("etc/jetty/" + file)) {
                throw new AssertionError("pax-web did not process etc/jetty/" + file + ": " + processing);
            }
        }
        if (log.contains("Problem parsing")) {
            throw new AssertionError("pax-web could not apply a Jetty configuration file:\n"
                    + karafLogMatching(5, "Problem parsing"));
        }
    }

    /** The Jetty XML files etc/org.ops4j.pax.web.cfg lists by default, in order. */
    protected static final String[] DEFAULT_JETTY_FILES = {"jetty-http-config.xml", "hyte-jetty.xml",
            "jetty-network-connection-limit.xml", "jetty-size-limit.xml", "jetty-min-data-rate.xml", "jetty-rewrite.xml", "hyte-security-headers.xml",
            "jetty-requestlog.xml"};

    /** org.ops4j.pax.web.config.files for the given etc/jetty files, in order. */
    protected static String jettyFileList(String... files) {
        StringBuilder list = new StringBuilder();
        for (String file : files) {
            list.append(list.length() == 0 ? "" : ", ").append("${karaf.etc}/jetty/").append(file);
        }
        return list.toString();
    }

    /**
     * The access log line (jetty-requestlog.xml, ${karaf.log}/yyyy_mm_dd.request.log) of the request
     * whose request line contains the needle, waiting for the asynchronous writer.
     */
    protected String waitForAccessLogLine(String needle, long timeoutMillis) throws Exception {
        Path logDir = distroHome.resolve("data/log");
        long deadline = System.currentTimeMillis() + timeoutMillis;
        while (true) {
            try (java.util.stream.Stream<Path> logs = Files.list(logDir)) {
                for (Path log : (Iterable<Path>) logs.filter(f -> f.getFileName().toString().endsWith(".request.log"))::iterator) {
                    for (String line : Files.readAllLines(log, StandardCharsets.UTF_8)) {
                        if (line.contains(needle)) {
                            return line;
                        }
                    }
                }
            }
            if (System.currentTimeMillis() > deadline) {
                try (java.util.stream.Stream<Path> logs = Files.list(logDir)) {
                    throw new AssertionError("no access log line containing " + needle + " in " + logDir + ": "
                            + logs.map(f -> f.getFileName().toString()).toList());
                }
            }
            Thread.sleep(500);
        }
    }

    /**
     * Writes the raw HTTP/1.1 request head to the HTTP connector, then each body chunk after the given
     * pause, and returns the response status line, or "EOF" when the server closes the connection
     * without one (or "TIMEOUT" when nothing comes back within the read timeout).
     */
    protected static String rawHttp(String head, int readTimeoutMillis, long pauseMillis, byte[]... chunks)
            throws Exception {
        try (Socket socket = new Socket("127.0.0.1", HTTP_PORT)) {
            socket.setSoTimeout(readTimeoutMillis);
            java.io.OutputStream out = socket.getOutputStream();
            out.write(head.getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
            try {
                for (byte[] chunk : chunks) {
                    Thread.sleep(pauseMillis);
                    out.write(chunk);
                    out.flush();
                }
            } catch (IOException closed) {
                // the server gave up on the request; its answer (if any) is still readable
            }
            java.io.BufferedReader in = new java.io.BufferedReader(
                    new java.io.InputStreamReader(socket.getInputStream(), StandardCharsets.ISO_8859_1));
            try {
                String status = in.readLine();
                return status == null ? "EOF" : status;
            } catch (java.net.SocketTimeoutException e) {
                return "TIMEOUT";
            } catch (IOException reset) {
                return "EOF";
            }
        }
    }

    /** The headers etc/jetty/hyte-security-headers.xml sets on every response, with their values. */
    protected static final Map<String, String> SECURITY_HEADERS = securityHeaders();

    private static Map<String, String> securityHeaders() {
        Map<String, String> headers = new java.util.LinkedHashMap<>();
        headers.put("X-Content-Type-Options", "nosniff");
        headers.put("X-Frame-Options", "SAMEORIGIN");
        headers.put("Content-Security-Policy", "frame-ancestors 'self'; object-src 'none'; base-uri 'self'");
        headers.put("Referrer-Policy", "strict-origin-when-cross-origin");
        headers.put("Cross-Origin-Opener-Policy", "same-origin");
        headers.put("Cross-Origin-Resource-Policy", "same-site");
        return java.util.Collections.unmodifiableMap(headers);
    }

    /**
     * A response carries the HYTE security headers with their exact values, a Date header (Jetty's
     * default), and none of the headers the platform deliberately does not send.
     */
    protected static void assertSecurityHeaders(String what, java.net.http.HttpHeaders headers) {
        for (Map.Entry<String, String> expected : SECURITY_HEADERS.entrySet()) {
            java.util.List<String> values = headers.allValues(expected.getKey());
            if (!values.equals(java.util.List.of(expected.getValue()))) {
                throw new AssertionError(what + ": expected " + expected.getKey() + ": " + expected.getValue()
                        + ", got " + values + " in " + headers.map());
            }
        }
        if (headers.firstValue("Date").isEmpty()) {
            throw new AssertionError(what + ": no Date header (RFC 9110; Jetty's default) in " + headers.map());
        }
        for (String absent : new String[] {"Server", "X-Powered-By", "X-XSS-Protection", "Permissions-Policy",
                "Cross-Origin-Embedder-Policy"}) {
            if (headers.firstValue(absent).isPresent()) {
                throw new AssertionError(what + ": unexpected " + absent + " header in " + headers.map());
            }
        }
    }

    /**
     * Hot-deploys a bundle serving {@link io.hyte.platform.mq.websocket.EchoEndpoint} through pax-web:
     * built here from the compiled test class, with a Declarative Services component registering the
     * endpoint as a Whiteboard WebSocket service (org.ops4j.pax.web.http.whiteboard.websocket=true).
     * Needs the pax-web-jetty-websockets feature.
     */
    protected void deployWebSocketEchoBundle() throws IOException {
        deployComponentBundle("websocket-echo", "jakarta.websocket,jakarta.websocket.server",
                "  <service><provide interface=\"java.lang.Object\"/></service>\n"
                        + "  <property name=\"org.ops4j.pax.web.http.whiteboard.websocket\" type=\"Boolean\" value=\"true\"/>\n",
                io.hyte.platform.mq.websocket.EchoEndpoint.class);
    }

    /** Hot-deploys {@link io.hyte.platform.mq.jaxb.JaxbProbe}, for {@link #assertJaxbLookup}. */
    protected void deployJaxbProbeBundle() throws IOException {
        deployComponentBundle("jaxb-probe", "jakarta.xml.bind,jakarta.xml.bind.annotation", "",
                io.hyte.platform.mq.jaxb.JaxbProbe.class, io.hyte.platform.mq.jaxb.JaxbProbe.Item.class);
    }

    /**
     * A bundle that imports only the JAXB API gets a working JAXBContext: jakarta.xml.bind-api finds the
     * runtime through osgi-resource-locator, which etc/startup.properties starts before it. Needs
     * {@link #deployJaxbProbeBundle}.
     */
    protected void assertJaxbLookup(long timeoutMillis) throws Exception {
        Path result = distroHome.resolve("data").resolve(io.hyte.platform.mq.jaxb.JaxbProbe.RESULT);
        long deadline = System.currentTimeMillis() + timeoutMillis;
        while (!Files.isRegularFile(result)) {
            if (System.currentTimeMillis() > deadline) {
                throw new AssertionError("the JAXB probe bundle never ran\nkaraf.log tail:\n" + karafLogTail(40));
            }
            Thread.sleep(500);
        }
        java.util.List<String> attempts = Files.readAllLines(result);
        if (attempts.size() != io.hyte.platform.mq.jaxb.JaxbProbe.ATTEMPTS
                || !attempts.stream().allMatch(l -> l.startsWith(io.hyte.platform.mq.jaxb.JaxbProbe.OK))) {
            throw new AssertionError("JAXBContext.newInstance does not work in a bundle:\n  "
                    + String.join("\n  ", attempts));
        }
    }

    /**
     * Hot-deploys a bundle built here from compiled test classes: the first class is an immediate
     * Declarative Services component, described further by {@code componentXml}.
     */
    private void deployComponentBundle(String name, String importPackage, String componentXml, Class<?>... classes)
            throws IOException {
        java.util.jar.Manifest manifest = new java.util.jar.Manifest();
        java.util.jar.Attributes main = manifest.getMainAttributes();
        main.put(java.util.jar.Attributes.Name.MANIFEST_VERSION, "1.0");
        main.putValue("Bundle-ManifestVersion", "2");
        main.putValue("Bundle-SymbolicName", "io.hyte.platform.it." + name);
        main.putValue("Bundle-Version", "1.0.0");
        main.putValue("Import-Package", importPackage);
        main.putValue("Service-Component", "OSGI-INF/component.xml");
        String component = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                + "<scr:component xmlns:scr=\"http://www.osgi.org/xmlns/scr/v1.3.0\" name=\"hyte-it-" + name
                + "\" immediate=\"true\">\n"
                + "  <implementation class=\"" + classes[0].getName() + "\"/>\n"
                + componentXml
                + "</scr:component>\n";
        Path jar = Files.createDirectories(distroHome.resolve("deploy")).resolve(name + ".jar");
        try (java.util.jar.JarOutputStream out = new java.util.jar.JarOutputStream(Files.newOutputStream(jar), manifest)) {
            for (Class<?> type : classes) {
                String classEntry = type.getName().replace('.', '/') + ".class";
                out.putNextEntry(new java.util.jar.JarEntry(classEntry));
                try (java.io.InputStream classBytes = type.getClassLoader().getResourceAsStream(classEntry)) {
                    classBytes.transferTo(out);
                }
                out.closeEntry();
            }
            out.putNextEntry(new java.util.jar.JarEntry("OSGI-INF/component.xml"));
            out.write(component.getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
        }
    }

    /** The echo endpoint's ws:// URL on pax-web's HTTP connector. */
    protected static final String WEBSOCKET_ECHO_URL =
            "ws://127.0.0.1:" + HTTP_PORT + io.hyte.platform.mq.websocket.EchoEndpoint.PATH;

    /** Waits until the echo endpoint is registered: a handshake without Origin no longer gets 404. */
    protected void waitForWebSocketEcho(long timeoutMillis) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMillis;
        int status = -1;
        while (System.currentTimeMillis() < deadline) {
            status = webSocketHandshakeStatus(null);
            if (status == 101) {
                return;
            }
            Thread.sleep(1000);
        }
        throw new AssertionError("the pax-web WebSocket echo endpoint never answered the handshake at "
                + WEBSOCKET_ECHO_URL + " (last status " + status + ")\nkaraf.log tail:\n" + karafLogTail(40));
    }

    /**
     * Status of a WebSocket handshake to the echo endpoint with the given Origin header (none when
     * null): 101 when the WebSocket opened (then closed again), else the HTTP status that refused it.
     */
    protected static int webSocketHandshakeStatus(String origin) throws Exception {
        try {
            java.net.http.WebSocket ws = webSocketBuilder(origin)
                    .buildAsync(URI_ECHO, new java.net.http.WebSocket.Listener() { })
                    .get(15, java.util.concurrent.TimeUnit.SECONDS);
            ws.abort();
            return 101;
        } catch (java.util.concurrent.ExecutionException e) {
            if (e.getCause() instanceof java.net.http.WebSocketHandshakeException refused) {
                return refused.getResponse().statusCode();
            }
            return -1;
        }
    }

    /** The HTTP response that refused a WebSocket handshake with the given Origin. */
    protected static java.net.http.HttpResponse<?> refusedWebSocketHandshake(String origin) throws Exception {
        try {
            webSocketBuilder(origin).buildAsync(URI_ECHO, new java.net.http.WebSocket.Listener() { })
                    .get(15, java.util.concurrent.TimeUnit.SECONDS).abort();
        } catch (java.util.concurrent.ExecutionException e) {
            if (e.getCause() instanceof java.net.http.WebSocketHandshakeException refused) {
                return refused.getResponse();
            }
            throw e;
        }
        throw new AssertionError("WebSocket handshake with Origin " + origin + " was accepted");
    }

    /**
     * Opens a WebSocket to the echo endpoint with the given Origin header (none when null), leaves it
     * idle for idleMillis -- longer than the minimum-data-rate window, so an idle browser connection
     * is shown to survive the Jetty limits -- then checks a message still echoes, and closes it.
     */
    protected void assertWebSocketEchoAfterIdle(String origin, long idleMillis) throws Exception {
        java.util.concurrent.CompletableFuture<String> echoed = new java.util.concurrent.CompletableFuture<>();
        java.net.http.WebSocket ws = webSocketBuilder(origin).buildAsync(URI_ECHO, new java.net.http.WebSocket.Listener() {
            private final StringBuilder buffer = new StringBuilder();

            @Override
            public java.util.concurrent.CompletionStage<?> onText(java.net.http.WebSocket socket, CharSequence data,
                    boolean last) {
                buffer.append(data);
                if (last) {
                    echoed.complete(buffer.toString());
                }
                socket.request(1);
                return null;
            }

            @Override
            public java.util.concurrent.CompletionStage<?> onClose(java.net.http.WebSocket socket, int code, String reason) {
                echoed.completeExceptionally(new AssertionError("closed by the server: " + code + " " + reason));
                return null;
            }

            @Override
            public void onError(java.net.http.WebSocket socket, Throwable error) {
                echoed.completeExceptionally(error);
            }
        }).get(15, java.util.concurrent.TimeUnit.SECONDS);
        try {
            Thread.sleep(idleMillis);
            String message = "hyte-it-" + System.nanoTime();
            ws.sendText(message, true).get(15, java.util.concurrent.TimeUnit.SECONDS);
            String answer = echoed.get(15, java.util.concurrent.TimeUnit.SECONDS);
            if (!answer.equals(message)) {
                throw new AssertionError("WebSocket echo (Origin " + origin + ") answered " + answer + ", sent " + message);
            }
        } catch (java.util.concurrent.ExecutionException e) {
            throw new AssertionError("WebSocket (Origin " + origin + ") failed after " + idleMillis + " ms idle"
                    + "\nkaraf.log tail:\n" + karafLogTail(20), e.getCause());
        } finally {
            ws.abort();
        }
    }

    private static final java.net.URI URI_ECHO = java.net.URI.create(WEBSOCKET_ECHO_URL);

    private static java.net.http.WebSocket.Builder webSocketBuilder(String origin) {
        java.net.http.WebSocket.Builder builder = java.net.http.HttpClient.newHttpClient().newWebSocketBuilder()
                .connectTimeout(java.time.Duration.ofSeconds(10));
        return origin == null ? builder : builder.header("Origin", origin);
    }

    /** Password of the test keystore {@link #createTestKeystore()} writes. */
    protected static final String KEYSTORE_PASSWORD = "hyte-it-keystore";

    /**
     * Step 1 of the cfg's TLS instructions: etc/keystore.p12 with a self-signed EC key (alias hyte)
     * and a SAN the client can verify for 127.0.0.1 and localhost.
     */
    protected Path createTestKeystore() throws Exception {
        Path keystore = distroHome.resolve("etc/keystore.p12");
        run(distroHome.toFile(), Map.of(), jdkTool("keytool").toString(), "-genkeypair", "-alias", "hyte",
                "-keyalg", "EC", "-groupname", "secp256r1", "-validity", "2", "-dname", "CN=localhost",
                "-ext", "SAN=ip:127.0.0.1,dns:localhost", "-storetype", "PKCS12",
                "-keystore", keystore.toString(), "-storepass", KEYSTORE_PASSWORD);
        return keystore;
    }

    /** An SSLContext trusting exactly the test keystore's certificate. */
    protected static javax.net.ssl.SSLContext trusting(Path keystore) throws Exception {
        java.security.KeyStore store = java.security.KeyStore.getInstance("PKCS12");
        try (java.io.InputStream in = Files.newInputStream(keystore)) {
            store.load(in, KEYSTORE_PASSWORD.toCharArray());
        }
        java.security.KeyStore trust = java.security.KeyStore.getInstance("PKCS12");
        trust.load(null, null);
        trust.setCertificateEntry("hyte", store.getCertificate("hyte"));
        javax.net.ssl.TrustManagerFactory tmf =
                javax.net.ssl.TrustManagerFactory.getInstance(javax.net.ssl.TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(trust);
        javax.net.ssl.SSLContext context = javax.net.ssl.SSLContext.getInstance("TLS");
        context.init(null, tmf.getTrustManagers(), null);
        return context;
    }

    /** Any HTTP answer (a URL outside every context: 404) once the connector accepts requests. */
    protected java.net.http.HttpResponse<Void> waitForResponse(java.net.http.HttpClient client, String url,
            long timeoutMillis) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMillis;
        Exception last = null;
        while (System.currentTimeMillis() < deadline) {
            try {
                return client.send(java.net.http.HttpRequest.newBuilder(java.net.URI.create(url))
                        .timeout(java.time.Duration.ofSeconds(15)).build(),
                        java.net.http.HttpResponse.BodyHandlers.discarding());
            } catch (Exception e) {
                last = e;
                Thread.sleep(1000);
            }
        }
        throw new AssertionError("no response from " + url + "\nkaraf.log tail:\n" + karafLogTail(40), last);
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

    /**
     * The first ERROR lines (stack frames excluded) of karaf.log and of hyte.log, for failure
     * diagnostics. io.hyte.* loggers write only to hyte.log (additivity off), everything else to
     * karaf.log; each log gets its own {@code maxLines} so a noisy karaf.log cannot crowd out the
     * platform's own errors. hyte.log rolls over on every container start, so the rolled files of
     * the test's earlier boots are scanned too (karaf.log already spans every boot).
     */
    protected String karafLogErrors(int maxLines) {
        java.util.List<String> errors = new java.util.ArrayList<>();
        try {
            errorLines(Files.readAllLines(distroHome.resolve("data/log/karaf.log")), "karaf.log", maxLines, errors);
        } catch (Exception e) {
            errors.add("(karaf.log unreadable: " + e + ")");
        }
        try {
            errorLines(hyteLogLines(), "hyte.log", maxLines, errors);
        } catch (Exception e) {
            errors.add("(hyte.log unreadable: " + e + ")");
        }
        return errors.isEmpty() ? "(none)" : String.join("\n", errors);
    }

    private static void errorLines(java.util.List<String> lines, String file, int maxLines, java.util.List<String> into) {
        lines.stream().filter(l -> l.contains("| ERROR |")).limit(maxLines).forEach(l -> into.add("[" + file + "] " + l));
    }

    /** A rolled hyte.log of an earlier boot: hyte-{yyyyMMdd}.{index}.log.gz, the higher index the newer. */
    private static final java.util.regex.Pattern ROLLED_HYTE_LOG =
            java.util.regex.Pattern.compile("hyte-(\\d{8})\\.(\\d+)\\.log\\.gz");

    /**
     * Every hyte.log line the container wrote in this test, oldest first: the rolled files of earlier
     * boots, then the current hyte.log. Empty when the distribution logs nothing to hyte.log.
     */
    protected java.util.List<String> hyteLogLines() throws IOException {
        Path logDir = distroHome.resolve("data/log");
        java.util.List<String> lines = new java.util.ArrayList<>();
        if (!Files.isDirectory(logDir)) {
            return lines;
        }
        java.util.List<Path> rolled;
        try (var files = Files.list(logDir)) {
            rolled = files.filter(f -> ROLLED_HYTE_LOG.matcher(f.getFileName().toString()).matches())
                    .sorted(java.util.Comparator.comparing((Path f) -> rolledKey(f, 1))
                            .thenComparingLong(f -> Long.parseLong(rolledKey(f, 2))))
                    .collect(java.util.stream.Collectors.toList());
        }
        for (Path file : rolled) {
            try (java.io.BufferedReader reader = new java.io.BufferedReader(new java.io.InputStreamReader(
                    new java.util.zip.GZIPInputStream(Files.newInputStream(file)), StandardCharsets.UTF_8))) {
                reader.lines().forEach(lines::add);
            } catch (IOException e) {
                lines.add("(" + file.getFileName() + " unreadable: " + e + ")");
            }
        }
        Path current = logDir.resolve("hyte.log");
        if (Files.isRegularFile(current)) {
            lines.addAll(Files.readAllLines(current));
        }
        return lines;
    }

    private static String rolledKey(Path rolledLog, int group) {
        java.util.regex.Matcher matcher = ROLLED_HYTE_LOG.matcher(rolledLog.getFileName().toString());
        matcher.matches();
        return matcher.group(group);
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
            run(distroHome.toFile(), Map.of(), scriptCommand("stop"));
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

    /** Hard-kills the container (kill -9 / TerminateProcess) -- crash-recovery scenarios call this directly. */
    protected void killContainer() {
        try {
            karafProcess().ifPresent(ProcessHandle::destroyForcibly);
            for (int i = 0; i < 10 && isKarafRunning(); i++) {
                Thread.sleep(500);
            }
        } catch (Exception ignored) {
            // best effort
        }
    }

    protected boolean isKarafRunning() {
        return karafProcess().isPresent();
    }

    /**
     * The live container process: karaf.pid first (matching the command line on macOS is
     * unreliable for karaf's very long java command line, which once let consecutive ITs overlap
     * their containers), else a process whose command line names this distribution. A pid whose
     * live process visibly is not this distribution's java (a reused pid after a kill) is ignored.
     */
    protected java.util.Optional<ProcessHandle> karafProcess() {
        String home = distroHome.toString();
        String pid = karafPid();
        if (!pid.isEmpty()) {
            try {
                java.util.Optional<ProcessHandle> byPid = ProcessHandle.of(Long.parseLong(pid))
                        .filter(ProcessHandle::isAlive)
                        .filter(p -> p.info().commandLine().map(c -> c.contains(home) || c.contains("karaf"))
                                .orElse(true));
                if (byPid.isPresent()) {
                    return byPid;
                }
            } catch (NumberFormatException ignored) {
                // a half-written pid file: fall through to the command-line match
            }
        }
        long self = ProcessHandle.current().pid();
        return ProcessHandle.allProcesses()
                .filter(p -> p.pid() != self && p.isAlive())
                .filter(p -> p.info().commandLine().map(c -> c.contains(home) && c.contains("karaf")).orElse(false))
                .findFirst();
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
        run(workingDir, extraEnv, java.util.List.of(command));
    }

    /** Runs a command with JAVA_HOME = the container JDK ({@link #containerJavaHome}). */
    protected static void run(File workingDir, Map<String, String> extraEnv, java.util.List<String> command)
            throws Exception {
        ProcessBuilder builder = new ProcessBuilder(command).directory(workingDir).inheritIO();
        builder.environment().put("JAVA_HOME", containerJavaHome().toString());
        builder.environment().putAll(extraEnv);
        int exit = builder.start().waitFor();
        if (exit != 0) {
            throw new AssertionError("command failed (" + exit + "): " + String.join(" ", command));
        }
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

    /** Asserts that the broker MBean reports a version (Implementation-Version of the activemq-osgi bundle). */
    protected void assertBrokerVersion(int rmiRegistryPort, int rmiServerPort) throws Exception {
        javax.management.remote.JMXServiceURL serviceUrl = new javax.management.remote.JMXServiceURL("service:jmx:rmi://127.0.0.1:" + rmiServerPort
                + "/jndi/rmi://127.0.0.1:" + rmiRegistryPort + "/karaf-root");
        Map<String, Object> env = Map.of(javax.management.remote.JMXConnector.CREDENTIALS, new String[] {"admin", "admin"});
        try (javax.management.remote.JMXConnector connector = javax.management.remote.JMXConnectorFactory.connect(serviceUrl, env)) {
            javax.management.MBeanServerConnection connection = connector.getMBeanServerConnection();
            Set<javax.management.ObjectName> brokers = connection.queryNames(
                    new javax.management.ObjectName("org.apache.activemq:type=Broker,brokerName=*"), null);
            if (brokers.size() != 1) {
                throw new AssertionError("expected one broker MBean: " + brokers);
            }
            Object version = connection.getAttribute(brokers.iterator().next(), "BrokerVersion");
            if (version == null || !version.toString().matches("\\d+\\.\\d+\\..*")) {
                throw new AssertionError("the broker MBean reports BrokerVersion=" + version);
            }
        }
    }

    protected static void deleteRecursively(Path path) throws IOException {
        if (Files.exists(path)) {
            try (var walk = Files.walk(path)) {
                walk.sorted(java.util.Comparator.reverseOrder()).map(Path::toFile).forEach(File::delete);
            }
        }
    }
}
