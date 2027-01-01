/*
 * Licensed under the Apache License, Version 2.0.
 */
package io.hyte.cxf.jaxrs.security;

import java.util.Dictionary;
import java.util.Hashtable;

import io.hyte.cxf.CxfConstants;
import jakarta.ws.rs.container.ContainerRequestFilter;
import org.apache.cxf.jaxrs.security.JAASAuthenticationFilter;
import org.osgi.framework.BundleContext;
import org.osgi.framework.Constants;
import org.osgi.framework.ServiceRegistration;
import org.osgi.service.component.annotations.Activate;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Deactivate;
import org.osgi.service.metatype.annotations.AttributeDefinition;
import org.osgi.service.metatype.annotations.Designate;
import org.osgi.service.metatype.annotations.ObjectClassDefinition;

/**
 * Publishes CXF's {@link JAASAuthenticationFilter} (HTTP Basic against a JAAS realm) as a provider
 * service with {@code cxf.jaxrs.provider=jaas}. Endpoints opt in through their providers.target.
 *
 * <p>The same login is also published as {@code cxf.jaxrs.provider=jaas-optional}
 * ({@link OptionalJaasAuthenticationFilter}), for services that decide themselves which operations
 * need an authenticated user. An endpoint selects one of the two.
 */
@Component(configurationPid = CxfConstants.JAAS_PROVIDER_PID, service = {}, immediate = true)
@Designate(ocd = JaasAuthenticationProvider.Config.class)
public class JaasAuthenticationProvider {

    @ObjectClassDefinition(name = "HYTE CXF JAAS authentication", description = "HTTP Basic authentication against a JAAS realm")
    public @interface Config {

        @AttributeDefinition(description = "JAAS login context (realm) name")
        String contextName() default "karaf";

        @AttributeDefinition(description = "Realm reported in WWW-Authenticate")
        String realmName() default "karaf";

        @AttributeDefinition(description = "Principal class identifying roles. Retained for the CXF "
                + "authentication step; the published SecurityContext classifies roles by Karaf "
                + "principal type (see RoleSecurityContext), so this no longer affects role checks.")
        String roleClassifier() default "org.apache.karaf.jaas.boot.principal.RolePrincipal";

        @AttributeDefinition(description = "How roleClassifier is matched: classname or prefix. "
                + "See roleClassifier: no longer affects the published SecurityContext.")
        String roleClassifierType() default "classname";

        @AttributeDefinition(name = "service.ranking", description = "Provider order; authentication should run first")
        int service_ranking() default 1000;
    }

    private ServiceRegistration<ContainerRequestFilter> registration;
    private ServiceRegistration<ContainerRequestFilter> optionalRegistration;

    @Activate
    void activate(BundleContext context, Config config) {
        registration = register(context, config, new JaasAuthenticationFilter(), "jaas");
        optionalRegistration = register(context, config, new OptionalJaasAuthenticationFilter(), "jaas-optional");
    }

    private static ServiceRegistration<ContainerRequestFilter> register(BundleContext context, Config config,
            JAASAuthenticationFilter filter, String provider) {
        filter.setContextName(config.contextName());
        filter.setRealmName(config.realmName());
        filter.setRoleClassifier(config.roleClassifier());
        filter.setRoleClassifierType(config.roleClassifierType());
        Dictionary<String, Object> props = new Hashtable<>();
        props.put(CxfConstants.PROVIDER, provider);
        props.put(Constants.SERVICE_RANKING, config.service_ranking());
        return context.registerService(ContainerRequestFilter.class, filter, props);
    }

    @Deactivate
    void deactivate() {
        if (registration != null) {
            registration.unregister();
        }
        if (optionalRegistration != null) {
            optionalRegistration.unregister();
        }
    }
}
