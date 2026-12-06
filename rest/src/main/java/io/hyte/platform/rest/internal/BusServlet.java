/*
 * Licensed under the Apache License, Version 2.0.
 */
package io.hyte.platform.rest.internal;

import org.apache.cxf.Bus;
import org.apache.cxf.transport.servlet.CXFNonSpringServlet;

/**
 * The CXF servlet of a {@link RestBus}. The bus and the destinations of its endpoints belong to
 * {@link RestBus} and {@link RestEndpoint}, not to the servlet: the HTTP Whiteboard may destroy and
 * re-initialize a servlet at any time (a re-registration, a web container restart), and
 * {@link CXFNonSpringServlet#destroy()} would shut the bus down and drop every published
 * destination, leaving the endpoints unreachable until their bus is rebuilt. A later
 * {@link #init(jakarta.servlet.ServletConfig) init} reuses the bus and its destination registry.
 */
final class BusServlet extends CXFNonSpringServlet {

    private static final long serialVersionUID = 1L;

    BusServlet(Bus bus) {
        setBus(bus);
    }

    @Override
    public void destroy() {
        // the bus outlives the servlet: RestBus shuts it down
    }
}
