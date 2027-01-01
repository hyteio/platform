package io.hyte.platform.sample.container;

import java.util.Dictionary;
import java.util.Hashtable;

import jakarta.ws.rs.ext.MessageBodyReader;
import jakarta.ws.rs.ext.MessageBodyWriter;

import org.apache.activemq.ActiveMQConnectionFactory;
import org.apache.activemq.broker.BrokerService;
import org.apache.camel.ProducerTemplate;
import org.apache.camel.builder.RouteBuilder;
import org.apache.camel.karaf.core.OsgiCamelContextPublisher;
import org.apache.camel.karaf.core.OsgiDefaultCamelContext;
import org.h2.jdbcx.JdbcDataSource;
import org.osgi.framework.BundleContext;
import org.osgi.framework.ServiceRegistration;
import org.osgi.service.component.annotations.Activate;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Deactivate;
import org.osgi.service.component.annotations.Reference;
import org.osgi.service.metatype.annotations.AttributeDefinition;
import org.osgi.service.metatype.annotations.Designate;
import org.osgi.service.metatype.annotations.ObjectClassDefinition;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.jakarta.rs.json.JacksonJsonProvider;

import io.hyte.platform.sample.HYTEJackson;
import io.hyte.platform.sample.SampleResource;
import io.hyte.platform.sample.SampleResponder;

/**
 * The sample's in-container execution path, wired with Declarative Services (CXF 4 has no
 * blueprint support, and camel-blueprint is not part of the platform):
 * <ul>
 *   <li>a CamelContext with the camel-jms responder route on {@code sample.payload}, published as an
 *       OSGi service so {@code camel:context-list} and {@code camel:route-list} see it,</li>
 *   <li>an H2 DataSource on the container's h2 bundle (hyte-db) for the {@code /sample/db} paths,</li>
 *   <li>the JAX-RS resource and a HYTE-configured Jackson provider, registered as services that
 *       hyte-cxf-jaxrs publishes through an {@code io.hyte.cxf.jaxrs.endpoint} configuration whose
 *       targets are {@code (cxf.jaxrs.endpoint=sample)} and {@code (cxf.jaxrs.provider=sample-jackson)}.</li>
 * </ul>
 * The static {@link BrokerService} reference holds activation until activemq-osgi has registered the
 * fully started broker, so the first {@code vm://...?create=false} attach cannot race broker start.
 */
@Component(immediate = true, configurationPid = "io.hyte.platform.sample", service = {})
@Designate(ocd = SampleContainer.Config.class)
public class SampleContainer {

    @ObjectClassDefinition(name = "HYTE sample", description = "In-container wiring of the platform alignment sample")
    public @interface Config {

        @AttributeDefinition(description = "Broker URL of the in-container broker")
        String brokerUrl() default "vm://hyte-it?create=false";

        @AttributeDefinition(description = "JDBC URL; ${karaf.data} is replaced with the container's data directory")
        String jdbcUrl() default "jdbc:h2:file:${karaf.data}/it-db/sampledb;AUTO_SERVER=TRUE";
    }

    public static final String ENDPOINT = "sample";
    public static final String PROVIDER = "sample-jackson";

    private static final Logger LOG = LoggerFactory.getLogger(SampleContainer.class);

    @Reference
    private BrokerService broker;

    private OsgiDefaultCamelContext camel;
    private ProducerTemplate producerTemplate;
    private ServiceRegistration<SampleResource> resourceRegistration;
    private ServiceRegistration<?> providerRegistration;

    @Activate
    void activate(BundleContext context, Config config) throws Exception {
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL(config.jdbcUrl().replace("${karaf.data}", System.getProperty("karaf.data", "data")));

        ActiveMQConnectionFactory connectionFactory = new ActiveMQConnectionFactory(config.brokerUrl());
        // the payload travels as an ObjectMessage: deserialize only the sample's own types
        connectionFactory.setTrustedPackages(SampleResource.TRUSTED_PACKAGES);

        camel = new OsgiDefaultCamelContext(context);
        camel.getCamelContextExtension().setName("sample-camel");
        // ObjectMessage payloads are this bundle's classes
        camel.setApplicationContextClassLoader(SampleContainer.class.getClassLoader());
        camel.getManagementStrategy().addEventNotifier(new OsgiCamelContextPublisher(context));
        camel.addComponent("jms", SampleResource.jmsComponent(connectionFactory));
        SampleResponder responder = new SampleResponder();
        camel.addRoutes(new RouteBuilder() {
            @Override
            public void configure() {
                from(SampleResource.REQUEST_QUEUE).routeId("sample-payload-responder").bean(responder, "respond");
            }
        });
        camel.start();
        producerTemplate = camel.createProducerTemplate();

        // fixed reply queue (Exclusive) per requester; the JVM-side SampleServer uses its own
        SampleResource resource = new SampleResource(producerTemplate, "sample.payload.reply.container", dataSource);
        Dictionary<String, Object> resourceProps = new Hashtable<>();
        resourceProps.put("cxf.jaxrs.endpoint", ENDPOINT);
        resourceRegistration = context.registerService(SampleResource.class, resource, resourceProps);

        Dictionary<String, Object> providerProps = new Hashtable<>();
        providerProps.put("cxf.jaxrs.provider", PROVIDER);
        providerRegistration = context.registerService(
                new String[] {MessageBodyReader.class.getName(), MessageBodyWriter.class.getName()},
                new JacksonJsonProvider(HYTEJackson.newObjectMapper()), providerProps);
        LOG.info("HYTE sample wired: broker {}, database {}", config.brokerUrl(), dataSource.getURL());
    }

    @Deactivate
    void deactivate() throws Exception {
        unregister(providerRegistration);
        unregister(resourceRegistration);
        if (producerTemplate != null) {
            producerTemplate.stop();
        }
        if (camel != null) {
            camel.stop();
        }
    }

    private static void unregister(ServiceRegistration<?> registration) {
        if (registration != null) {
            try {
                registration.unregister();
            } catch (IllegalStateException alreadyGone) {
                // bundle stopping
            }
        }
    }
}
