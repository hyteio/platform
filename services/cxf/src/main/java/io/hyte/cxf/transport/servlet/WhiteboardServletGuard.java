/*
 * Licensed under the Apache License, Version 2.0.
 */
package io.hyte.cxf.transport.servlet;

import java.util.Dictionary;
import java.util.Enumeration;
import java.util.Hashtable;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

import jakarta.servlet.Servlet;
import org.osgi.framework.BundleContext;
import org.osgi.framework.Constants;
import org.osgi.framework.ServiceReference;
import org.osgi.framework.ServiceRegistration;
import org.osgi.service.servlet.runtime.HttpServiceRuntime;
import org.osgi.service.servlet.runtime.dto.DTOConstants;
import org.osgi.service.servlet.runtime.dto.FailedServletDTO;
import org.osgi.service.servlet.runtime.dto.RuntimeDTO;
import org.osgi.service.servlet.runtime.dto.ServletContextDTO;
import org.osgi.service.servlet.runtime.dto.ServletDTO;
import org.osgi.util.tracker.ServiceTracker;
import org.osgi.util.tracker.ServiceTrackerCustomizer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Re-registers the bus servlet when the HTTP Whiteboard has lost it.
 *
 * <p>pax-web 11.1.x resolves a Whiteboard element's target contexts and adds the element in two
 * separate steps ({@code AbstractElementTracker.addingService}). If the web container arrives in
 * between (it marks the default context registered, then re-evaluates the elements it already
 * holds), the element is added afterwards with no context and is never evaluated again: pax-web
 * logs "No matching target context(s) ... Element may be re-registered later", the servlet stays
 * unmapped and its patterns answer Jetty 404s for the life of the container, while every endpoint
 * on the bus reports itself published. The runtime still reports the servlet as failed with
 * {@link DTOConstants#FAILURE_REASON_NO_SERVLET_CONTEXT_MATCHING} once the default context exists.
 * When that happens, changing the registration's properties makes the Whiteboard remove the
 * element and resolve its contexts again.
 *
 * <p>Each {@link HttpServiceRuntime} change (its {@code service.changecount}) schedules a check
 * {@link #SETTLE_MILLIS} later, so the brief moment of a normal registration never triggers a
 * re-registration. Re-registrations stop after {@link #MAX_REBINDS} in a row that do not bind the
 * servlet.
 */
public final class WhiteboardServletGuard implements ServiceTrackerCustomizer<HttpServiceRuntime, HttpServiceRuntime> {

    static final String DEFAULT_CONTEXT = "default";

    /** Service property bumped on every re-registration; carries no meaning for the Whiteboard. */
    static final String REBIND_PROPERTY = "cxf.whiteboard.rebind";

    static final long SETTLE_MILLIS = 1000;

    static final int MAX_REBINDS = 5;

    private static final Logger LOG = LoggerFactory.getLogger(WhiteboardServletGuard.class);

    private final BundleContext context;
    private final ServiceRegistration<Servlet> registration;
    private final Dictionary<String, ?> properties;
    private final String description;
    private final long settleMillis;
    private final ServiceTracker<HttpServiceRuntime, HttpServiceRuntime> runtimes;
    private final ScheduledExecutorService scheduler;

    private ScheduledFuture<?> pending;
    /** Consecutive re-registrations that have not (yet) bound the servlet. */
    private int rebinds;
    /** Every re-registration: the value of {@link #REBIND_PROPERTY}, so each one is a real change. */
    private int generation;
    private boolean closed;

    /**
     * @param properties the properties {@code registration} was registered with
     * @param description the servlet as named in log messages
     */
    public WhiteboardServletGuard(BundleContext context, ServiceRegistration<Servlet> registration,
            Dictionary<String, ?> properties, String description) {
        this(context, registration, properties, description, SETTLE_MILLIS);
    }

    WhiteboardServletGuard(BundleContext context, ServiceRegistration<Servlet> registration,
            Dictionary<String, ?> properties, String description, long settleMillis) {
        this.context = context;
        this.registration = registration;
        this.properties = properties;
        this.description = description;
        this.settleMillis = settleMillis;
        this.runtimes = new ServiceTracker<>(context, HttpServiceRuntime.class, this);
        this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread thread = new Thread(r, "HYTE CXF whiteboard guard");
            thread.setDaemon(true);
            return thread;
        });
    }

    public void open() {
        runtimes.open();
        schedule();
    }

    public void close() {
        synchronized (this) {
            closed = true;
            if (pending != null) {
                pending.cancel(false);
            }
        }
        runtimes.close();
        scheduler.shutdownNow();
    }

    @Override
    public HttpServiceRuntime addingService(ServiceReference<HttpServiceRuntime> reference) {
        HttpServiceRuntime runtime = context.getService(reference);
        schedule();
        return runtime;
    }

    @Override
    public void modifiedService(ServiceReference<HttpServiceRuntime> reference, HttpServiceRuntime runtime) {
        schedule();
    }

    @Override
    public void removedService(ServiceReference<HttpServiceRuntime> reference, HttpServiceRuntime runtime) {
        context.ungetService(reference);
    }

    /** (Re)starts the settle delay: the check runs once the runtime has been quiet for it. */
    private synchronized void schedule() {
        if (closed) {
            return;
        }
        if (pending != null) {
            pending.cancel(false);
        }
        pending = scheduler.schedule(this::checkTracked, settleMillis, TimeUnit.MILLISECONDS);
    }

    private void checkTracked() {
        try {
            check(runtimes.getServices());
        } catch (RuntimeException e) {
            LOG.warn("Cannot check the HTTP Whiteboard registration of {}", description, e);
        }
    }

    /** Checks the servlet against each runtime now; re-registers it if one has lost it. Package-private for tests. */
    void check(Object[] services) {
        if (services == null) {
            return;
        }
        long servletId;
        try {
            servletId = (Long) registration.getReference().getProperty(Constants.SERVICE_ID);
        } catch (IllegalStateException unregistered) {
            return;
        }
        for (Object service : services) {
            RuntimeDTO dto;
            try {
                dto = ((HttpServiceRuntime) service).getRuntimeDTO();
            } catch (RuntimeException e) {
                LOG.debug("Cannot read the HTTP Whiteboard runtime", e);
                continue;
            }
            switch (state(dto, servletId)) {
                case BOUND:
                    synchronized (this) {
                        rebinds = 0;
                    }
                    break;
                case LOST:
                    rebind();
                    break;
                default:
                    break;
            }
        }
    }

    enum State { BOUND, LOST, OTHER }

    /**
     * {@link State#BOUND} when a servlet context serves the servlet; {@link State#LOST} when the
     * runtime failed it for want of a matching context although the default context exists (the
     * pax-web race); otherwise {@link State#OTHER}: not yet processed, or failed for a reason a
     * re-registration does not cure.
     */
    static State state(RuntimeDTO dto, long servletId) {
        if (dto == null) {
            return State.OTHER;
        }
        boolean defaultContext = false;
        if (dto.servletContextDTOs != null) {
            for (ServletContextDTO context : dto.servletContextDTOs) {
                if (context.servletDTOs != null) {
                    for (ServletDTO servlet : context.servletDTOs) {
                        if (servlet.serviceId == servletId) {
                            return State.BOUND;
                        }
                    }
                }
                defaultContext |= DEFAULT_CONTEXT.equals(context.name);
            }
        }
        if (defaultContext && dto.failedServletDTOs != null) {
            for (FailedServletDTO failed : dto.failedServletDTOs) {
                if (failed.serviceId == servletId
                        && failed.failureReason == DTOConstants.FAILURE_REASON_NO_SERVLET_CONTEXT_MATCHING) {
                    return State.LOST;
                }
            }
        }
        return State.OTHER;
    }

    private void rebind() {
        int attempt;
        int value;
        synchronized (this) {
            if (closed || rebinds >= MAX_REBINDS) {
                return;
            }
            attempt = ++rebinds;
            value = ++generation;
        }
        Dictionary<String, Object> changed = new Hashtable<>();
        for (Enumeration<String> keys = properties.keys(); keys.hasMoreElements();) {
            String key = keys.nextElement();
            changed.put(key, properties.get(key));
        }
        changed.put(REBIND_PROPERTY, value);
        try {
            if (attempt < MAX_REBINDS) {
                LOG.warn("{} is registered but the HTTP Whiteboard matched no context for it although the default"
                        + " context exists; re-registering it (attempt {}/{})", description, attempt, MAX_REBINDS);
            } else {
                LOG.error("{} is registered but the HTTP Whiteboard matched no context for it although the default"
                        + " context exists; re-registering it a last time (attempt {}/{})", description, attempt,
                        MAX_REBINDS);
            }
            registration.setProperties(changed);
        } catch (IllegalStateException unregistered) {
            // the bus is stopping
        }
    }
}
