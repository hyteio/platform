/*
 * Licensed under the Apache License, Version 2.0.
 */
package io.hyte.platform.rest.internal;

import static org.junit.Assert.assertEquals;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Dictionary;
import java.util.Hashtable;
import java.util.List;

import jakarta.servlet.Servlet;
import org.junit.Test;
import org.osgi.framework.BundleContext;
import org.osgi.framework.Constants;
import org.osgi.framework.FrameworkUtil;
import org.osgi.framework.ServiceReference;
import org.osgi.framework.ServiceRegistration;
import org.osgi.service.servlet.runtime.HttpServiceRuntime;
import org.osgi.service.servlet.runtime.dto.DTOConstants;
import org.osgi.service.servlet.runtime.dto.FailedServletDTO;
import org.osgi.service.servlet.runtime.dto.RequestInfoDTO;
import org.osgi.service.servlet.runtime.dto.RuntimeDTO;
import org.osgi.service.servlet.runtime.dto.ServletContextDTO;
import org.osgi.service.servlet.runtime.dto.ServletDTO;

public class WhiteboardServletGuardTest {

    private static final long SERVLET_ID = 42;

    @Test
    public void boundWhenAContextServesTheServlet() {
        RuntimeDTO dto = runtime(context("default", SERVLET_ID));
        assertEquals(WhiteboardServletGuard.State.BOUND, WhiteboardServletGuard.state(dto, SERVLET_ID));
    }

    @Test
    public void lostWhenNoContextMatchedAlthoughTheDefaultContextExists() {
        // the pax-web 11.1.x race: the servlet resolved its contexts before the default context was
        // registered and was added after the Whiteboard re-evaluated its elements
        RuntimeDTO dto = runtime(context("default", 7));
        dto.failedServletDTOs = new FailedServletDTO[] {failed(SERVLET_ID, DTOConstants.FAILURE_REASON_NO_SERVLET_CONTEXT_MATCHING)};
        assertEquals(WhiteboardServletGuard.State.LOST, WhiteboardServletGuard.state(dto, SERVLET_ID));
    }

    @Test
    public void notLostBeforeTheDefaultContextExists() {
        RuntimeDTO dto = runtime();
        dto.failedServletDTOs = new FailedServletDTO[] {failed(SERVLET_ID, DTOConstants.FAILURE_REASON_NO_SERVLET_CONTEXT_MATCHING)};
        assertEquals(WhiteboardServletGuard.State.OTHER, WhiteboardServletGuard.state(dto, SERVLET_ID));
    }

    @Test
    public void notLostWhenFailedForAnotherReason() {
        // a re-registration does not cure a shadowed servlet
        RuntimeDTO dto = runtime(context("default"));
        dto.failedServletDTOs = new FailedServletDTO[] {failed(SERVLET_ID, DTOConstants.FAILURE_REASON_SHADOWED_BY_OTHER_SERVICE)};
        assertEquals(WhiteboardServletGuard.State.OTHER, WhiteboardServletGuard.state(dto, SERVLET_ID));
    }

    @Test
    public void notLostWhenAnotherServletFailed() {
        RuntimeDTO dto = runtime(context("default"));
        dto.failedServletDTOs = new FailedServletDTO[] {failed(7, DTOConstants.FAILURE_REASON_NO_SERVLET_CONTEXT_MATCHING)};
        assertEquals(WhiteboardServletGuard.State.OTHER, WhiteboardServletGuard.state(dto, SERVLET_ID));
    }

    @Test
    public void otherWhileNotYetProcessed() {
        assertEquals(WhiteboardServletGuard.State.OTHER, WhiteboardServletGuard.state(runtime(context("default")), SERVLET_ID));
        assertEquals(WhiteboardServletGuard.State.OTHER, WhiteboardServletGuard.state(new RuntimeDTO(), SERVLET_ID));
        assertEquals(WhiteboardServletGuard.State.OTHER, WhiteboardServletGuard.state(null, SERVLET_ID));
    }

    @Test
    public void reRegistersALostServletWithItsOwnPropertiesAndAFreshMarker() {
        FakeRegistration registration = new FakeRegistration();
        Dictionary<String, Object> properties = new Hashtable<>();
        properties.put("osgi.http.whiteboard.servlet.pattern", "/api/*");
        properties.put("osgi.http.whiteboard.servlet.name", "hyte-rest-hyte");
        WhiteboardServletGuard guard = guard(registration, properties);

        guard.check(new Object[] {runtimeService(lost())});
        guard.check(new Object[] {runtimeService(lost())});

        assertEquals(2, registration.updates.size());
        Dictionary<String, ?> first = registration.updates.get(0);
        assertEquals("/api/*", first.get("osgi.http.whiteboard.servlet.pattern"));
        assertEquals("hyte-rest-hyte", first.get("osgi.http.whiteboard.servlet.name"));
        assertEquals(1, first.get(WhiteboardServletGuard.REBIND_PROPERTY));
        assertEquals(2, registration.updates.get(1).get(WhiteboardServletGuard.REBIND_PROPERTY));
        assertEquals("the registration properties are not modified", 2, properties.size());
    }

    @Test
    public void leavesABoundServletAlone() {
        FakeRegistration registration = new FakeRegistration();
        WhiteboardServletGuard guard = guard(registration, new Hashtable<>());

        guard.check(new Object[] {runtimeService(runtime(context("default", SERVLET_ID)))});

        assertEquals(0, registration.updates.size());
    }

    @Test
    public void stopsAfterMaxConsecutiveRebindsAndStartsOverOnceBound() {
        FakeRegistration registration = new FakeRegistration();
        WhiteboardServletGuard guard = guard(registration, new Hashtable<>());

        for (int i = 0; i < WhiteboardServletGuard.MAX_REBINDS + 3; i++) {
            guard.check(new Object[] {runtimeService(lost())});
        }
        assertEquals(WhiteboardServletGuard.MAX_REBINDS, registration.updates.size());

        guard.check(new Object[] {runtimeService(runtime(context("default", SERVLET_ID)))});
        guard.check(new Object[] {runtimeService(lost())});
        assertEquals(WhiteboardServletGuard.MAX_REBINDS + 1, registration.updates.size());
        assertEquals("every re-registration carries a new marker", WhiteboardServletGuard.MAX_REBINDS + 1,
                registration.updates.get(WhiteboardServletGuard.MAX_REBINDS).get(WhiteboardServletGuard.REBIND_PROPERTY));
    }

    @Test
    public void ignoresAnUnregisteredServlet() {
        FakeRegistration registration = new FakeRegistration();
        registration.unregistered = true;
        WhiteboardServletGuard guard = guard(registration, new Hashtable<>());

        guard.check(new Object[] {runtimeService(lost())});

        assertEquals(0, registration.updates.size());
    }

    private static RuntimeDTO lost() {
        RuntimeDTO dto = runtime(context("default"));
        dto.failedServletDTOs = new FailedServletDTO[] {failed(SERVLET_ID, DTOConstants.FAILURE_REASON_NO_SERVLET_CONTEXT_MATCHING)};
        return dto;
    }

    private static RuntimeDTO runtime(ServletContextDTO... contexts) {
        RuntimeDTO dto = new RuntimeDTO();
        dto.servletContextDTOs = contexts;
        dto.failedServletDTOs = new FailedServletDTO[0];
        return dto;
    }

    private static ServletContextDTO context(String name, long... servletIds) {
        ServletContextDTO context = new ServletContextDTO();
        context.name = name;
        context.servletDTOs = new ServletDTO[servletIds.length];
        for (int i = 0; i < servletIds.length; i++) {
            context.servletDTOs[i] = new ServletDTO();
            context.servletDTOs[i].serviceId = servletIds[i];
        }
        return context;
    }

    private static FailedServletDTO failed(long serviceId, int reason) {
        FailedServletDTO failed = new FailedServletDTO();
        failed.serviceId = serviceId;
        failed.failureReason = reason;
        return failed;
    }

    private static HttpServiceRuntime runtimeService(RuntimeDTO dto) {
        return new HttpServiceRuntime() {
            @Override
            public RuntimeDTO getRuntimeDTO() {
                return dto;
            }

            @Override
            public RequestInfoDTO calculateRequestInfoDTO(String path) {
                throw new UnsupportedOperationException();
            }
        };
    }

    private static WhiteboardServletGuard guard(FakeRegistration registration, Dictionary<String, ?> properties) {
        // the tracker is never opened: the tests drive check() directly
        BundleContext context = (BundleContext) Proxy.newProxyInstance(BundleContext.class.getClassLoader(),
                new Class<?>[] {BundleContext.class}, (proxy, method, args) -> {
                    if ("createFilter".equals(method.getName())) {
                        return FrameworkUtil.createFilter((String) args[0]);
                    }
                    throw new UnsupportedOperationException(method.getName());
                });
        return new WhiteboardServletGuard(context, registration.proxy(), properties, "test servlet");
    }

    /** A servlet registration that records setProperties calls. */
    private static final class FakeRegistration {

        final List<Dictionary<String, ?>> updates = new ArrayList<>();
        boolean unregistered;

        @SuppressWarnings("unchecked")
        ServiceRegistration<Servlet> proxy() {
            ServiceReference<Servlet> reference = (ServiceReference<Servlet>) Proxy.newProxyInstance(
                    ServiceReference.class.getClassLoader(), new Class<?>[] {ServiceReference.class},
                    (proxy, method, args) -> {
                        if ("getProperty".equals(method.getName()) && Constants.SERVICE_ID.equals(args[0])) {
                            return SERVLET_ID;
                        }
                        throw new UnsupportedOperationException(method.getName());
                    });
            return (ServiceRegistration<Servlet>) Proxy.newProxyInstance(ServiceRegistration.class.getClassLoader(),
                    new Class<?>[] {ServiceRegistration.class}, (proxy, method, args) -> {
                        if (unregistered) {
                            throw new IllegalStateException("unregistered");
                        }
                        switch (method.getName()) {
                            case "getReference":
                                return reference;
                            case "setProperties":
                                updates.add((Dictionary<String, ?>) args[0]);
                                return null;
                            default:
                                throw new UnsupportedOperationException(method.getName());
                        }
                    });
        }
    }
}
