/*
 * Licensed under the Apache License, Version 2.0.
 */
package io.hyte.cxf.bus;

import java.util.Arrays;
import java.util.Dictionary;
import java.util.HashSet;
import java.util.Hashtable;
import java.util.List;

import io.hyte.cxf.CxfConstants;
import io.hyte.cxf.transport.servlet.BusServlet;
import io.hyte.cxf.transport.servlet.WhiteboardServletGuard;
import jakarta.servlet.Servlet;
import jakarta.ws.rs.ext.RuntimeDelegate;
import org.apache.cxf.bus.extension.ExtensionManagerBus;
import org.apache.cxf.ext.logging.LoggingFeature;
import org.apache.cxf.feature.Feature;
import org.apache.cxf.jaxrs.impl.RuntimeDelegateImpl;
import org.apache.cxf.management.counters.CounterRepository;
import org.apache.cxf.management.jmx.InstrumentationManagerImpl;
import org.osgi.framework.BundleContext;
import org.osgi.framework.ServiceRegistration;
import org.osgi.service.component.annotations.Activate;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Deactivate;
import org.osgi.service.metatype.annotations.AttributeDefinition;
import org.osgi.service.metatype.annotations.Designate;
import org.osgi.service.metatype.annotations.ObjectClassDefinition;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The platform CXF bus: one bus for every HYTE JAX-RS endpoint (its configuration is not specific to
 * REST, since other CXF services can publish on it too), with JMX instrumentation and
 * switchable message logging, served by a CXF servlet registered through the Jakarta Servlet
 * Whiteboard at {@code context.path}. The bus is published as an {@link org.apache.cxf.Bus} service carrying
 * {@value CxfConstants#BUS}; endpoints bind to it. A configuration change rebuilds the bus and,
 * through their static reference, every endpoint on it. A {@link WhiteboardServletGuard} re-registers
 * the servlet if the Whiteboard loses it while the web container is coming up.
 */
@Component(configurationPid = CxfConstants.BUS_PID, service = {}, immediate = true)
@Designate(ocd = Bus.Config.class)
public class Bus {

    @ObjectClassDefinition(name = "HYTE CXF bus", description = "Platform CXF bus and servlet for HYTE web services")
    public @interface Config {

        @AttributeDefinition(description = "Bus id; endpoints select it with bus.target=(cxf.bus=<id>)")
        String bus_id() default "hyte";

        @AttributeDefinition(description = "Servlet context path all endpoint addresses are relative to")
        String context_path() default "/api";

        @AttributeDefinition(description = "Register CXF bus, endpoint and counter MBeans on the platform MBeanServer")
        boolean jmx_enabled() default true;

        @AttributeDefinition(description = "Log every request and response (CXF LoggingFeature)")
        boolean logging_enabled() default false;

        @AttributeDefinition(description = "Pretty-print logged XML/JSON payloads")
        boolean logging_pretty() default false;

        @AttributeDefinition(description = "HTTP headers whose values are masked in the message log")
        String[] logging_sensitive_headers() default {"Authorization", "Proxy-Authorization", "Cookie", "Set-Cookie"};

        @AttributeDefinition(description = "Cache-Control sent on every response of the bus unless the endpoint sets its own; empty sends none")
        String response_cache_control() default "no-store";

        @AttributeDefinition(description = "Hide the service list page at the context path")
        boolean service_list_hidden() default false;

        @AttributeDefinition(description = "Require a login (HTTP Basic) for the service list page")
        boolean service_list_authenticate() default true;

        @AttributeDefinition(description = "JAAS realm of the service list page login")
        String service_list_realm() default "karaf";

        @AttributeDefinition(description = "Title of the service list page")
        String service_list_title() default "HYTE - Service list";

        @AttributeDefinition(description = "Stylesheet of the service list page, as a path from the web root, e.g. branding/services.css; empty for the HYTE one")
        String service_list_stylesheet() default "";
    }

    private static final Logger LOG = LoggerFactory.getLogger(Bus.class);

    /** Whiteboard service property prefix of servlet init parameters. */
    private static final String INIT_PREFIX = "servlet.init.";

    private CxfExtensionTracker extensions;
    private ExtensionManagerBus bus;
    private ServiceRegistration<Servlet> servletRegistration;
    private WhiteboardServletGuard servletGuard;
    private ServiceRegistration<org.apache.cxf.Bus> busRegistration;

    @Activate
    void activate(BundleContext context, Config config) {
        try {
            start(context, config);
        } catch (RuntimeException | LinkageError e) {
            // SCR records the failure on the component but does not reliably log it; operators need it in the log
            LOG.error("HYTE CXF bus '{}' failed to start", config.bus_id(), e);
            deactivate();
            throw e;
        }
    }

    private void start(BundleContext context, Config config) {
        extensions = new CxfExtensionTracker(context);
        extensions.open();
        // CXF's JAX-RS runtime; the API's own lookup goes through the thread context class loader
        RuntimeDelegate.setInstance(new RuntimeDelegateImpl());

        ClassLoader previous = Thread.currentThread().getContextClassLoader();
        Thread.currentThread().setContextClassLoader(Bus.class.getClassLoader());
        try {
            bus = new ExtensionManagerBus(null, null, Bus.class.getClassLoader());
            bus.setId(config.bus_id());
            if (config.logging_enabled()) {
                LoggingFeature logging = new LoggingFeature();
                logging.setPrettyLogging(config.logging_pretty());
                // CXF logs every header verbatim by default, Basic credentials included
                logging.setSensitiveProtocolHeaderNames(new HashSet<>(Arrays.asList(config.logging_sensitive_headers())));
                bus.setFeatures(List.<Feature>of(logging));
            }
            bus.initialize();
            if (config.jmx_enabled()) {
                InstrumentationManagerImpl instrumentation = new InstrumentationManagerImpl();
                instrumentation.setBus(bus);
                instrumentation.setEnabled(true);
                instrumentation.setUsePlatformMBeanServer(true);
                instrumentation.init();
                new CounterRepository().setBus(bus);
            }
        } finally {
            Thread.currentThread().setContextClassLoader(previous);
        }

        BusServlet servlet = new BusServlet(bus, config.response_cache_control(),
                !config.service_list_hidden() && config.service_list_stylesheet().isBlank());
        String contextPath = normalize(config.context_path());
        Dictionary<String, Object> servletProps = new Hashtable<>();
        servletProps.put("osgi.http.whiteboard.servlet.pattern", contextPath + "/*");
        servletProps.put("osgi.http.whiteboard.servlet.name", "hyte-cxf-" + config.bus_id());
        servletProps.put("osgi.http.whiteboard.servlet.asyncSupported", Boolean.TRUE);
        serviceListParameters(config, servletProps);
        servletRegistration = context.registerService(Servlet.class, servlet, servletProps);
        servletGuard = new WhiteboardServletGuard(context, servletRegistration, servletProps,
                "HYTE CXF bus '" + config.bus_id() + "' servlet at " + contextPath + "/*");
        servletGuard.open();

        Dictionary<String, Object> busProps = new Hashtable<>();
        busProps.put(CxfConstants.BUS, config.bus_id());
        busProps.put("cxf.context.path", contextPath);
        busRegistration = context.registerService(org.apache.cxf.Bus.class, bus, busProps);
        LOG.info("HYTE CXF bus '{}' serving {}/* (jmx={}, logging={})", config.bus_id(), contextPath,
                config.jmx_enabled(), config.logging_enabled());
    }

    @Deactivate
    void deactivate() {
        unregister(busRegistration);
        if (servletGuard != null) {
            servletGuard.close();
        }
        unregister(servletRegistration);
        if (bus != null) {
            bus.shutdown(true);
        }
        if (extensions != null) {
            extensions.close();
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

    /** The service list settings are init parameters of the CXF servlet; without them the page is open. */
    static void serviceListParameters(Config config, Dictionary<String, Object> servletProps) {
        servletProps.put(INIT_PREFIX + "hide-service-list-page", Boolean.toString(config.service_list_hidden()));
        servletProps.put(INIT_PREFIX + "service-list-page-authenticate", Boolean.toString(config.service_list_authenticate()));
        servletProps.put(INIT_PREFIX + "service-list-page-authenticate-realm", config.service_list_realm());
        servletProps.put(INIT_PREFIX + "service-list-title", config.service_list_title());
        String stylesheet = config.service_list_stylesheet().trim();
        if (!stylesheet.isEmpty()) {
            // CXF puts a slash in front of it
            servletProps.put(INIT_PREFIX + "service-list-stylesheet", stylesheet.startsWith("/") ? stylesheet.substring(1) : stylesheet);
        }
    }

    static String normalize(String path) {
        String p = path == null ? "" : path.trim();
        if (p.isEmpty() || "/".equals(p)) {
            return "";
        }
        p = p.startsWith("/") ? p : "/" + p;
        return p.endsWith("/") ? p.substring(0, p.length() - 1) : p;
    }
}
