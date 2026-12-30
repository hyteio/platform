/*
 * Licensed under the Apache License, Version 2.0.
 */
package io.hyte.platform.rest;

/**
 * Service properties and configuration PIDs of the HYTE REST wiring.
 *
 * <p>A JAX-RS resource or provider is any OSGi service (registered under any interface or class);
 * an endpoint configuration selects its resources and providers with LDAP filters over service
 * properties, conventionally {@link #ENDPOINT} for resources and {@link #PROVIDER} for providers.
 */
public final class RestConstants {

    /** Factory PID: one JAX-RS endpoint per configuration. */
    public static final String ENDPOINT_PID = "io.hyte.platform.rest.endpoint";

    /** PID of the platform CXF bus and its servlet. Not specific to REST: any CXF service can publish on the bus. */
    public static final String BUS_PID = "io.hyte.cxf.bus";

    /** PID of the platform JAAS authentication filter provider. */
    public static final String JAAS_PROVIDER_PID = "io.hyte.platform.rest.provider.jaas";

    /** PID of the platform Jackson JSON provider. */
    public static final String JACKSON_PROVIDER_PID = "io.hyte.platform.rest.provider.jackson";

    /** Resource service property naming the endpoint the resource belongs to, e.g. {@code search}. */
    public static final String ENDPOINT = "hyte.rest.endpoint";

    /** Provider service property naming the provider, e.g. {@code jackson}, {@code jaas}, {@code jaas-optional}, {@code cors}. */
    public static final String PROVIDER = "hyte.rest.provider";

    /** Service property identifying the CXF bus an endpoint publishes on. */
    public static final String BUS = "hyte.rest.bus";

    private RestConstants() {
    }
}
