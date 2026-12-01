package io.hyte.platform.sample;

import javax.sql.DataSource;

import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DefaultValue;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.MediaType;

import org.apache.camel.ProducerTemplate;

/**
 * CXF JAX-RS endpoint: accepts the request, sends it over Camel JMS (request/response, InOut) to the
 * broker-backed queue, and returns the payload for Jackson to marshal back to the caller.
 */
@Path("/sample")
public class SampleResource {

    /** The only classes the sample's ObjectMessages may deserialize to. */
    public static final java.util.List<String> TRUSTED_PACKAGES =
            java.util.List.of("io.hyte.platform.sample", "java.lang", "java.util", "java.time");

    /**
     * The sample's camel-jms component: request and payload travel as JMS ObjectMessages, which
     * Camel 4.23 disables by default; enabled here together with a trusted-package list on the
     * connection factory ({@link #TRUSTED_PACKAGES}, instead of ActiveMQ's trustAllPackages) and
     * the same allow-list as Camel's deserialization filter.
     */
    public static org.apache.camel.component.jms.JmsComponent jmsComponent(jakarta.jms.ConnectionFactory connectionFactory) {
        org.apache.camel.component.jms.JmsComponent jms =
                org.apache.camel.component.jms.JmsComponent.jmsComponentAutoAcknowledge(connectionFactory);
        jms.getConfiguration().setObjectMessageEnabled(true);
        // Camel's own check on the deserialized body (ActiveMQ's trusted packages guard the stream itself)
        jms.getConfiguration().setDeserializationFilter(
                "io.hyte.platform.sample.*;java.lang.*;java.util.*;java.time.*;!*");
        return jms;
    }

    /** Consumer-side endpoint: responder routes consume the plain request queue. */
    public static final String REQUEST_QUEUE = "jms:queue:sample.payload";

    private final ProducerTemplate producerTemplate;
    private final String requestEndpoint;
    private final DataSource dataSource;

    /**
     * @param replyQueue fixed reply queue for this requester -- camel's temporary-replyTo-queue
     *        machinery is disabled in favor of a hard-coded queue with an Exclusive reply
     *        consumer. Each requester context needs its OWN reply queue (Exclusive assumes a
     *        single consumer); the responder still replies via the standard JMSReplyTo header,
     *        which is what routes each reply back to the requester that asked.
     */
    public SampleResource(ProducerTemplate producerTemplate, String replyQueue) {
        this(producerTemplate, replyQueue, null);
    }

    /**
     * @param dataSource the container-managed DataSource for the {@code /sample/db} diagnostic
     *        endpoint; null when no in-container database is wired (JVM-side SampleServer).
     */
    public SampleResource(ProducerTemplate producerTemplate, String replyQueue, DataSource dataSource) {
        this.producerTemplate = producerTemplate;
        this.requestEndpoint = REQUEST_QUEUE + "?replyTo=" + replyQueue + "&replyToType=Exclusive";
        this.dataSource = dataSource;
    }

    @POST
    @Path("/payload")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    public SamplePayload payload(SampleRequest request) {
        return producerTemplate.requestBody(requestEndpoint, request, SamplePayload.class);
    }

    /**
     * Second execution path: inserts the note into {@value #NOTES_TABLE} through the container's
     * DataSource (a plain JDBC write; XA is deferred until a Jakarta transaction stack exists --
     * pax-transx 0.5.4 is javax-only). The integration tests read the row back over H2 AUTO_SERVER
     * and across restarts and crashes.
     */
    @POST
    @Path("/db/note")
    @Produces(MediaType.APPLICATION_JSON)
    public DbInfo dbNote(@QueryParam("content") String content) {
        requireDataSource();
        try (java.sql.Connection connection = dataSource.getConnection()) {
            try (java.sql.Statement ddl = connection.createStatement()) {
                ddl.execute("CREATE TABLE IF NOT EXISTS " + NOTES_TABLE
                        + "(ID IDENTITY PRIMARY KEY, CONTENT VARCHAR(1024) NOT NULL)");
            }
            try (java.sql.PreparedStatement insert =
                         connection.prepareStatement("INSERT INTO " + NOTES_TABLE + "(CONTENT) VALUES (?)")) {
                insert.setString(1, content);
                return new DbInfo(null, insert.executeUpdate());
            }
        } catch (java.sql.SQLException e) {
            throw new WebApplicationException(e, 500);
        }
    }

    public static final String NOTES_TABLE = "SAMPLE_NOTES";

    /**
     * Database diagnostics through the injected container-managed
     * DataSource -- reports the H2 version actually loaded IN-CONTAINER (the wrapped h2 bundle),
     * so integration tests can pin it against the platform's h2 version property.
     */
    @POST
    @Path("/db")
    @Produces(MediaType.APPLICATION_JSON)
    public DbInfo db() {
        if (dataSource == null) {
            throw new WebApplicationException("no in-container DataSource wired", 503);
        }
        try (java.sql.Connection connection = dataSource.getConnection();
             java.sql.Statement statement = connection.createStatement();
             java.sql.ResultSet resultSet = statement.executeQuery("SELECT H2VERSION()")) {
            resultSet.next();
            return new DbInfo(resultSet.getString(1));
        } catch (java.sql.SQLException e) {
            throw new WebApplicationException(e, 500);
        }
    }

    /**
     * Bulk-loads {@code rows} padded records into a dedicated table through the container's h2 --
     * fixture for the compaction-on-shutdown validation (grow the store, purge, then assert the
     * file shrinks across a clean close).
     */
    @POST
    @Path("/db/load")
    @Produces(MediaType.APPLICATION_JSON)
    public DbInfo dbLoad(@QueryParam("rows") @DefaultValue("10000") int rows) {
        requireDataSource();
        char[] pad = new char[4000];
        java.util.Arrays.fill(pad, 'x');
        String padding = new String(pad);
        try (java.sql.Connection connection = dataSource.getConnection()) {
            try (java.sql.Statement ddl = connection.createStatement()) {
                ddl.execute("CREATE TABLE IF NOT EXISTS BULK_DATA(ID IDENTITY PRIMARY KEY, CONTENT VARCHAR(4096))");
            }
            try (java.sql.PreparedStatement insert =
                         connection.prepareStatement("INSERT INTO BULK_DATA(CONTENT) VALUES (?)")) {
                for (int i = 1; i <= rows; i++) {
                    insert.setString(1, "bulk-" + i + "-" + padding);
                    insert.addBatch();
                    if (i % 1000 == 0) {
                        insert.executeBatch();
                    }
                }
                insert.executeBatch();
            }
            return new DbInfo(null, rows);
        } catch (java.sql.SQLException e) {
            throw new WebApplicationException(e, 500);
        }
    }

    /** Deletes every bulk-loaded record -- the space is reclaimed by h2's compaction on close. */
    @POST
    @Path("/db/purge")
    @Produces(MediaType.APPLICATION_JSON)
    public DbInfo dbPurge() {
        requireDataSource();
        try (java.sql.Connection connection = dataSource.getConnection();
             java.sql.Statement statement = connection.createStatement()) {
            long deleted = statement.executeUpdate("DELETE FROM BULK_DATA");
            return new DbInfo(null, deleted);
        } catch (java.sql.SQLException e) {
            throw new WebApplicationException(e, 500);
        }
    }

    /**
     * Compacts the database via {@code SHUTDOWN COMPACT} -- the h2 2.x mechanism that actually
     * reclaims deleted space (the MVStore is append-only: bulk deletes GROW the file, and a
     * normal close does not meaningfully compact). h2 reopens transparently on the next
     * connection.
     */
    @POST
    @Path("/db/compact")
    @Produces(MediaType.APPLICATION_JSON)
    public DbInfo dbCompact() {
        requireDataSource();
        try (java.sql.Connection connection = dataSource.getConnection();
             java.sql.Statement statement = connection.createStatement()) {
            statement.execute("SHUTDOWN COMPACT");
            return new DbInfo(null, 0);
        } catch (java.sql.SQLException e) {
            throw new WebApplicationException(e, 500);
        }
    }

    private void requireDataSource() {
        if (dataSource == null) {
            throw new WebApplicationException("no in-container DataSource wired", 503);
        }
    }
}
