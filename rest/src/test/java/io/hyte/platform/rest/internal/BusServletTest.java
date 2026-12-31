/*
 * Licensed under the Apache License, Version 2.0.
 */
package io.hyte.platform.rest.internal;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.Test;

public class BusServletTest {

    @Test
    public void onlyTheServiceListPageHasTheStylesheet() {
        assertTrue(BusServlet.isStylesheetRequest(request("GET", "/", "1")));
        assertTrue(BusServlet.isStylesheetRequest(request("GET", null, "1")));
        assertFalse(BusServlet.isStylesheetRequest(request("GET", "/", null)));
        assertFalse(BusServlet.isStylesheetRequest(request("GET", "/v5/health", "1")));
        assertFalse(BusServlet.isStylesheetRequest(request("POST", "/", "1")));
    }

    @Test
    public void theStylesheetIsSentAsCss() throws Exception {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        Map<String, Object> sent = new HashMap<>();
        BusServlet.writeStylesheet(proxy(HttpServletResponse.class, (p, method, args) -> {
            if ("setContentType".equals(method.getName())) {
                sent.put("type", args[0]);
            }
            return "getOutputStream".equals(method.getName()) ? output(body) : null;
        }));
        assertEquals("text/css; charset=UTF-8", sent.get("type"));
        assertTrue(body.toString(StandardCharsets.UTF_8).contains(".heading {"));
    }

    private static HttpServletRequest request(String method, String path, String stylesheet) {
        return proxy(HttpServletRequest.class, (p, m, args) -> {
            switch (m.getName()) {
            case "getMethod":
                return method;
            case "getPathInfo":
                return path;
            case "getParameter":
                return "stylesheet".equals(args[0]) ? stylesheet : null;
            default:
                return null;
            }
        });
    }

    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(BusServletTest.class.getClassLoader(), new Class<?>[] {type}, handler));
    }

    private static ServletOutputStream output(ByteArrayOutputStream body) {
        return new ServletOutputStream() {
            @Override
            public void write(int b) {
                body.write(b);
            }

            @Override
            public boolean isReady() {
                return true;
            }

            @Override
            public void setWriteListener(WriteListener listener) {
                // blocking output only
            }
        };
    }
}
