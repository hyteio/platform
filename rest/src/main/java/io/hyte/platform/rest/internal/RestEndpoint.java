/*
 * Licensed under the Apache License, Version 2.0.
 */
package io.hyte.platform.rest.internal;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;
import java.util.TreeMap;

import javax.xml.namespace.QName;

import io.hyte.platform.rest.RestConstants;
import org.apache.cxf.Bus;
import org.apache.cxf.endpoint.Server;
import org.apache.cxf.jaxrs.JAXRSServerFactoryBean;
import org.osgi.framework.BundleContext;
import org.osgi.framework.Constants;
import org.osgi.framework.Filter;
import org.osgi.framework.InvalidSyntaxException;
import org.osgi.framework.ServiceReference;
import org.osgi.service.component.annotations.Activate;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.ConfigurationPolicy;
import org.osgi.service.component.annotations.Deactivate;
import org.osgi.service.component.annotations.Reference;
import org.osgi.service.metatype.annotations.AttributeDefinition;
import org.osgi.service.metatype.annotations.Designate;
import org.osgi.service.metatype.annotations.ObjectClassDefinition;
import org.osgi.util.tracker.ServiceTracker;
import org.osgi.util.tracker.ServiceTrackerCustomizer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * One JAX-RS endpoint per factory configuration of {@value RestConstants#ENDPOINT_PID}.
 *
 * <p>Resources and providers are OSGi services of any type, selected by the {@code resources.target}
 * and {@code providers.target} LDAP filters. The endpoint is published once at least
 * {@code resources.minimum} resources are present, and republished whenever a selected resource
 * or provider comes, goes or changes ranking. Providers are installed in descending
 * {@code service.ranking} order (then ascending {@code service.id}). A configuration change
 * recreates the endpoint; {@code bus.target} selects a bus other than {@code (hyte.rest.bus=hyte)}.
 */
@Component(configurationPid = RestConstants.ENDPOINT_PID, configurationPolicy = ConfigurationPolicy.REQUIRE, service = {})
@Designate(ocd = RestEndpoint.Config.class, factory = true)
public class RestEndpoint {

    @ObjectClassDefinition(name = "HYTE REST endpoint", description = "A JAX-RS endpoint on the platform CXF bus")
    public @interface Config {

        @AttributeDefinition(description = "Address relative to the bus context path, e.g. /v5/search")
        String address();

        @AttributeDefinition(description = "LDAP filter selecting the resource services, e.g. (hyte.rest.endpoint=search)")
        String resources_target();

        @AttributeDefinition(description = "Number of resources that must be present before the endpoint is published")
        int resources_minimum() default 1;

        @AttributeDefinition(description = "LDAP filter selecting the provider services, e.g. (|(hyte.rest.provider=cors)(hyte.rest.provider=jackson)); empty for none")
        String providers_target() default "";

        @AttributeDefinition(description = "Endpoint service QName, e.g. {urn:example:rest}SearchService; empty for the CXF default")
        String serviceName() default "";

        @AttributeDefinition(description = "Maximum multipart attachment size in bytes; negative for the CXF default")
        long attachment_max_size() default -1;

    }

    private static final Logger LOG = LoggerFactory.getLogger(RestEndpoint.class);

    /** Highest ranking first, then lowest service id: ServiceReference's own order, reversed. */
    private static final Comparator<ServiceReference<?>> RANKING = Comparator.reverseOrder();

    private final Object lock = new Object();
    private final Map<ServiceReference<?>, Object> resources = new TreeMap<>(RANKING);
    private final Map<ServiceReference<?>, Object> providers = new TreeMap<>(RANKING);

    /** Static: a new bus (bus configuration change) recreates the endpoint. Override with bus.target. */
    @Reference(name = "bus", target = "(" + RestConstants.BUS + "=hyte)")
    private Bus bus;

    private BundleContext context;
    private Config config;
    private ServiceTracker<Object, Object> resourceTracker;
    private ServiceTracker<Object, Object> providerTracker;
    private Server server;
    private boolean active;

    @Activate
    void activate(BundleContext bundleContext, Config cfg) throws InvalidSyntaxException {
        if (cfg.address() == null || cfg.address().isBlank()) {
            throw new IllegalArgumentException(RestConstants.ENDPOINT_PID + ": 'address' is required");
        }
        if (cfg.resources_target() == null || cfg.resources_target().isBlank()) {
            throw new IllegalArgumentException(RestConstants.ENDPOINT_PID + " " + cfg.address() + ": 'resources.target' is required");
        }
        this.context = bundleContext;
        this.config = cfg;
        synchronized (lock) {
            active = true;
        }
        resourceTracker = track(cfg.resources_target(), resources);
        if (!cfg.providers_target().isBlank()) {
            providerTracker = track(cfg.providers_target(), providers);
        }
        resourceTracker.open(true);
        if (providerTracker != null) {
            providerTracker.open(true);
        }
        synchronized (lock) {
            republish("activated");
        }
    }

    @Deactivate
    void deactivate() {
        synchronized (lock) {
            active = false;
            unpublish();
        }
        if (providerTracker != null) {
            providerTracker.close();
        }
        if (resourceTracker != null) {
            resourceTracker.close();
        }
    }

    private ServiceTracker<Object, Object> track(String target, Map<ServiceReference<?>, Object> into)
            throws InvalidSyntaxException {
        Filter filter = context.createFilter(target);
        return new ServiceTracker<>(context, filter, new ServiceTrackerCustomizer<Object, Object>() {
            @Override
            public Object addingService(ServiceReference<Object> reference) {
                Object service = context.getService(reference);
                if (service == null) {
                    return null;
                }
                synchronized (lock) {
                    into.put(reference, service);
                    republish("added " + describe(reference));
                }
                return service;
            }

            @Override
            public void modifiedService(ServiceReference<Object> reference, Object service) {
                synchronized (lock) {
                    // re-insert: the ranking (and so the order) may have changed
                    into.values().remove(service);
                    into.put(reference, service);
                    republish("modified " + describe(reference));
                }
            }

            @Override
            public void removedService(ServiceReference<Object> reference, Object service) {
                synchronized (lock) {
                    into.values().remove(service);
                    republish("removed " + describe(reference));
                }
                context.ungetService(reference);
            }
        });
    }

    /** Must hold {@link #lock}. */
    private void republish(String reason) {
        unpublish();
        if (!active) {
            return;
        }
        if (resources.size() < config.resources_minimum()) {
            LOG.info("REST endpoint {} waiting: {}/{} resources ({})", config.address(), resources.size(),
                    config.resources_minimum(), reason);
            return;
        }
        JAXRSServerFactoryBean factory = new JAXRSServerFactoryBean();
        factory.setBus(bus);
        factory.setAddress(config.address());
        factory.setServiceBeans(new ArrayList<>(resources.values()));
        factory.setProviders(new ArrayList<>(providers.values()));
        if (!config.serviceName().isBlank()) {
            factory.setServiceName(QName.valueOf(config.serviceName()));
        }
        if (config.attachment_max_size() >= 0) {
            Map<String, Object> props = new HashMap<>();
            props.put("attachment-max-size", config.attachment_max_size());
            factory.setProperties(props);
        }
        ClassLoader previous = Thread.currentThread().getContextClassLoader();
        Thread.currentThread().setContextClassLoader(RestEndpoint.class.getClassLoader());
        try {
            server = factory.create();
            LOG.info("REST endpoint {} published: {} resource(s), {} provider(s) ({})", config.address(),
                    resources.size(), providers.size(), reason);
        } catch (RuntimeException e) {
            server = null;
            LOG.error("REST endpoint {} failed to publish ({})", config.address(), reason, e);
        } finally {
            Thread.currentThread().setContextClassLoader(previous);
        }
    }

    /** Must hold {@link #lock}. */
    private void unpublish() {
        if (server != null) {
            try {
                server.destroy();
            } catch (RuntimeException e) {
                LOG.warn("REST endpoint {} did not stop cleanly", config.address(), e);
            }
            server = null;
        }
    }

    private static String describe(ServiceReference<?> reference) {
        Object name = reference.getProperty("component.name");
        if (name == null) {
            name = String.join(",", (String[]) reference.getProperty(Constants.OBJECTCLASS));
        }
        return name + " [" + reference.getProperty(Constants.SERVICE_ID) + "]";
    }
}
