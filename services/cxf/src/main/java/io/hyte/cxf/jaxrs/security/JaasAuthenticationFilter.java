/*
 * Licensed under the Apache License, Version 2.0.
 */
package io.hyte.cxf.jaxrs.security;

import java.security.Principal;

import javax.security.auth.Subject;

import io.hyte.cxf.security.RoleSecurityContext;
import jakarta.ws.rs.container.ContainerRequestContext;
import org.apache.cxf.jaxrs.security.JAASAuthenticationFilter;
import org.apache.cxf.jaxrs.utils.JAXRSUtils;
import org.apache.cxf.message.Message;
import org.apache.cxf.security.LoginSecurityContext;

/**
 * {@link JAASAuthenticationFilter} that, after CXF has authenticated the request, re-derives the
 * request's roles from the authenticated {@link Subject} by principal <em>type</em>.
 *
 * <p>CXF authentication is left entirely to the superclass: {@code super.filter(context)} performs
 * the JAAS login and, on success, publishes a {@link LoginSecurityContext} on the current CXF
 * {@link Message}. This filter then swaps that context for a {@link RoleSecurityContext}, which
 * classifies roles by the Karaf base principal types so that realm-specific principal subclasses
 * are recognised (see {@link RoleSecurityContext}). The replacement is applied both on the CXF
 * message (for CXF-level authorization) and through {@link ContainerRequestContext#setSecurityContext}
 * (for the JAX-RS resource's injected {@code SecurityContext}).
 *
 * <p>On a failed or absent login nothing is published, so the context is left unchanged.
 */
class JaasAuthenticationFilter extends JAASAuthenticationFilter {

    @Override
    public void filter(ContainerRequestContext context) {
        super.filter(context);
        reclassify(context);
    }

    private static void reclassify(ContainerRequestContext context) {
        Message message = JAXRSUtils.getCurrentMessage();
        if (message == null) {
            return;
        }
        org.apache.cxf.security.SecurityContext current =
                message.get(org.apache.cxf.security.SecurityContext.class);
        if (!(current instanceof LoginSecurityContext)) {
            // no authenticated user (e.g. the request was aborted with 401)
            return;
        }
        Subject subject = ((LoginSecurityContext) current).getSubject();
        if (subject == null) {
            return;
        }
        RoleSecurityContext reclassified =
                new RoleSecurityContext(current.getUserPrincipal(), subject);
        message.put(org.apache.cxf.security.SecurityContext.class, reclassified);

        jakarta.ws.rs.core.SecurityContext existing = context.getSecurityContext();
        boolean secure = existing != null && existing.isSecure();
        context.setSecurityContext(new JakartaSecurityContext(reclassified, secure));
    }

    /** Adapts the CXF {@link org.apache.cxf.security.SecurityContext} to the JAX-RS one. */
    private static final class JakartaSecurityContext implements jakarta.ws.rs.core.SecurityContext {

        private final org.apache.cxf.security.SecurityContext delegate;
        private final boolean secure;

        JakartaSecurityContext(org.apache.cxf.security.SecurityContext delegate, boolean secure) {
            this.delegate = delegate;
            this.secure = secure;
        }

        @Override
        public Principal getUserPrincipal() {
            return delegate.getUserPrincipal();
        }

        @Override
        public boolean isUserInRole(String role) {
            return delegate.isUserInRole(role);
        }

        @Override
        public boolean isSecure() {
            return secure;
        }

        @Override
        public String getAuthenticationScheme() {
            return BASIC_AUTH;
        }
    }
}
