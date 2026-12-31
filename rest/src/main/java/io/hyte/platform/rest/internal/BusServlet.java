/*
 * Licensed under the Apache License, Version 2.0.
 */
package io.hyte.platform.rest.internal;

import java.io.IOException;
import java.io.InputStream;

import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.apache.cxf.Bus;
import org.apache.cxf.transport.servlet.CXFNonSpringServlet;

/**
 * The CXF servlet of a {@link RestBus}. The bus and the destinations of its endpoints belong to
 * {@link RestBus} and {@link RestEndpoint}, not to the servlet: the HTTP Whiteboard may destroy and
 * re-initialize a servlet at any time (a re-registration, a web container restart), and
 * {@link CXFNonSpringServlet#destroy()} would shut the bus down and drop every published
 * destination, leaving the endpoints unreachable until their bus is rebuilt. A later
 * {@link #init(jakarta.servlet.ServletConfig) init} reuses the bus and its destination registry.
 *
 * <p>It also sets the bus's default {@code Cache-Control} (RestBus {@code response.cache.control},
 * {@code no-store}) before CXF handles the request: API responses carry data behind authentication
 * and must not be stored. An endpoint returning its own Cache-Control replaces it (CXF copies
 * response headers with setHeader).
 *
 * <p>The service list page links its stylesheet as {@code <context path>/?stylesheet=1}, which CXF
 * answers with its own; this servlet answers it with the HYTE one ({@value #STYLESHEET}), unless
 * another stylesheet is configured.
 */
final class BusServlet extends CXFNonSpringServlet {

    private static final long serialVersionUID = 1L;

    static final String STYLESHEET = "service-list.css";

    private final String cacheControl;
    private final boolean hyteStylesheet;

    BusServlet(Bus bus, String cacheControl, boolean hyteStylesheet) {
        setBus(bus);
        this.hyteStylesheet = hyteStylesheet;
        this.cacheControl = cacheControl == null ? "" : cacheControl.trim();
    }

    @Override
    protected void invoke(HttpServletRequest request, HttpServletResponse response) throws ServletException {
        if (!cacheControl.isEmpty()) {
            response.setHeader("Cache-Control", cacheControl);
        }
        if (hyteStylesheet && isStylesheetRequest(request)) {
            writeStylesheet(response);
            return;
        }
        super.invoke(request, response);
    }

    /** A GET of the service list page with the stylesheet parameter, not a request to an endpoint. */
    static boolean isStylesheetRequest(HttpServletRequest request) {
        String path = request.getPathInfo();
        return "GET".equals(request.getMethod()) && (path == null || "/".equals(path))
                && request.getParameter("stylesheet") != null;
    }

    static void writeStylesheet(HttpServletResponse response) throws ServletException {
        response.setContentType("text/css; charset=UTF-8");
        try (InputStream in = BusServlet.class.getResourceAsStream(STYLESHEET)) {
            in.transferTo(response.getOutputStream());
        } catch (IOException e) {
            throw new ServletException(e);
        }
    }

    @Override
    public void destroy() {
        // the bus outlives the servlet: RestBus shuts it down
    }
}
