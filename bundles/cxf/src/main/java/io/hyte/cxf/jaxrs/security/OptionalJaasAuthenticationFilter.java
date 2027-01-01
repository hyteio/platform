/*
 * Licensed under the Apache License, Version 2.0.
 */
package io.hyte.cxf.jaxrs.security;

import jakarta.annotation.Priority;
import jakarta.ws.rs.Priorities;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.PreMatching;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.Response;
import org.apache.cxf.message.Message;

/**
 * HTTP Basic against a JAAS realm that never rejects a request: valid credentials give the resource
 * an authenticated user in its SecurityContext, a request without credentials or with wrong ones
 * reaches the resource without a user. Only for resources that check the user themselves.
 *
 * <p>Extends {@link JaasAuthenticationFilter} so a successful login is classified by principal
 * type like the mandatory variant.
 */
@PreMatching
@Priority(Priorities.AUTHENTICATION)
class OptionalJaasAuthenticationFilter extends JaasAuthenticationFilter {

    @Override
    public void filter(ContainerRequestContext context) {
        if (context.getHeaderString(HttpHeaders.AUTHORIZATION) == null) {
            return;
        }
        try {
            super.filter(context);
        } catch (LoginFailedException e) {
            // no user: the resource decides
        }
    }

    /** Called for a failed login, to build the response the request is aborted with. */
    @Override
    protected Response handleAuthenticationException(SecurityException e, Message message) {
        throw new LoginFailedException();
    }

    private static final class LoginFailedException extends RuntimeException {

        private static final long serialVersionUID = 1L;

        LoginFailedException() {
            super(null, null, false, false);
        }
    }
}
