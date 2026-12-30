/*
 * Licensed under the Apache License, Version 2.0.
 */
package io.hyte.platform.rest.internal;

import static org.junit.Assert.assertEquals;

import java.lang.reflect.Proxy;
import java.util.Collections;
import java.util.Hashtable;
import java.util.Map;

import org.junit.Test;

public class RestBusTest {

    private static final String PREFIX = "servlet.init.";

    @Test
    public void serviceListRequiresALoginByDefault() {
        Hashtable<String, Object> props = new Hashtable<>();
        RestBus.serviceListParameters(config(Collections.emptyMap()), props);
        assertEquals("false", props.get(PREFIX + "hide-service-list-page"));
        assertEquals("true", props.get(PREFIX + "service-list-page-authenticate"));
        assertEquals("karaf", props.get(PREFIX + "service-list-page-authenticate-realm"));
    }

    @Test
    public void serviceListSettingsReachTheServlet() {
        Hashtable<String, Object> props = new Hashtable<>();
        RestBus.serviceListParameters(config(Map.of("service_list_hidden", true, "service_list_authenticate", false,
                "service_list_realm", "other")), props);
        assertEquals("true", props.get(PREFIX + "hide-service-list-page"));
        assertEquals("false", props.get(PREFIX + "service-list-page-authenticate"));
        assertEquals("other", props.get(PREFIX + "service-list-page-authenticate-realm"));
    }

    private static RestBus.Config config(Map<String, Object> values) {
        return (RestBus.Config) Proxy.newProxyInstance(RestBusTest.class.getClassLoader(),
                new Class<?>[] {RestBus.Config.class},
                (proxy, method, args) -> values.getOrDefault(method.getName(), method.getDefaultValue()));
    }
}
