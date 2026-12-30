/*
 * Licensed under the Apache License, Version 2.0.
 */
package io.hyte.platform.rest.internal;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Proxy;
import java.security.Principal;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;

import javax.security.auth.Subject;
import javax.security.auth.callback.Callback;
import javax.security.auth.callback.CallbackHandler;
import javax.security.auth.callback.NameCallback;
import javax.security.auth.callback.PasswordCallback;
import javax.security.auth.login.AppConfigurationEntry;
import javax.security.auth.login.Configuration;
import javax.security.auth.login.FailedLoginException;
import javax.security.auth.login.LoginException;
import javax.security.auth.spi.LoginModule;

import jakarta.annotation.Priority;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.PreMatching;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.RuntimeDelegate;
import org.apache.cxf.configuration.security.AuthorizationPolicy;
import org.apache.cxf.jaxrs.impl.RuntimeDelegateImpl;
import org.apache.cxf.jaxrs.security.JAASAuthenticationFilter;
import org.apache.cxf.message.ExchangeImpl;
import org.apache.cxf.message.Message;
import org.apache.cxf.message.MessageImpl;
import org.apache.cxf.phase.AbstractPhaseInterceptor;
import org.apache.cxf.phase.Phase;
import org.apache.cxf.phase.PhaseInterceptorChain;
import org.apache.cxf.security.SecurityContext;
import org.junit.BeforeClass;
import org.junit.Test;

public class OptionalJaasAuthenticationFilterTest {

    @BeforeClass
    public static void jaxrsRuntime() {
        RuntimeDelegate.setInstance(new RuntimeDelegateImpl());
    }

    @Test
    public void aValidLoginGivesTheResourceItsUser() {
        Result result = run(new OptionalJaasAuthenticationFilter(), "alice", "right");
        assertFalse(result.rejected);
        assertEquals("alice", result.user);
    }

    @Test
    public void noCredentialsReachTheResourceWithoutAUser() {
        Result result = run(new OptionalJaasAuthenticationFilter(), null, null);
        assertFalse(result.rejected);
        assertNull(result.user);
    }

    @Test
    public void wrongCredentialsReachTheResourceWithoutAUser() {
        Result result = run(new OptionalJaasAuthenticationFilter(), "alice", "wrong");
        assertFalse(result.rejected);
        assertNull(result.user);
    }

    @Test
    public void theStrictFilterStillRejects() {
        assertTrue(run(new JAASAuthenticationFilter(), null, null).rejected);
        assertTrue(run(new JAASAuthenticationFilter(), "alice", "wrong").rejected);
        assertEquals("alice", run(new JAASAuthenticationFilter(), "alice", "right").user);
    }

    @Test
    public void runsAtTheSamePointAsTheStrictFilter() {
        assertNotNull(OptionalJaasAuthenticationFilter.class.getAnnotation(PreMatching.class));
        assertEquals(JAASAuthenticationFilter.class.getAnnotation(Priority.class).value(),
                OptionalJaasAuthenticationFilter.class.getAnnotation(Priority.class).value());
    }

    private static final class Result {
        private boolean rejected;
        private String user;
    }

    /** Runs the filter on a CXF message, as an endpoint does. */
    private static Result run(JAASAuthenticationFilter filter, String user, String password) {
        filter.setContextName("test");
        filter.setLoginConfig(new Configuration() {
            @Override
            public AppConfigurationEntry[] getAppConfigurationEntry(String name) {
                return new AppConfigurationEntry[] {new AppConfigurationEntry(TestLoginModule.class.getName(),
                        AppConfigurationEntry.LoginModuleControlFlag.REQUIRED, Collections.emptyMap())};
            }
        });
        Result result = new Result();
        Map<String, List<String>> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        Message message = new MessageImpl();
        message.setExchange(new ExchangeImpl());
        message.put(Message.PROTOCOL_HEADERS, headers);
        if (user != null) {
            headers.put("Authorization", Collections.singletonList("Basic (parsed by the transport)"));
            AuthorizationPolicy policy = new AuthorizationPolicy();
            policy.setAuthorizationType("Basic");
            policy.setUserName(user);
            policy.setPassword(password);
            message.put(AuthorizationPolicy.class, policy);
        }
        ContainerRequestContext context = (ContainerRequestContext) Proxy.newProxyInstance(
                OptionalJaasAuthenticationFilterTest.class.getClassLoader(),
                new Class<?>[] {ContainerRequestContext.class}, (proxy, method, args) -> {
                    if ("abortWith".equals(method.getName())) {
                        assertEquals(401, ((Response) args[0]).getStatus());
                        result.rejected = true;
                    } else if ("getHeaderString".equals(method.getName())) {
                        return headers.containsKey(args[0]) ? headers.get(args[0]).get(0) : null;
                    }
                    return null;
                });
        PhaseInterceptorChain chain = new PhaseInterceptorChain(new TreeSet<>(
                Collections.singleton(new Phase(Phase.INVOKE, 1))));
        chain.add(new AbstractPhaseInterceptor<Message>(Phase.INVOKE) {
            @Override
            public void handleMessage(Message m) {
                try {
                    filter.filter(context);
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            }
        });
        message.setInterceptorChain(chain);
        chain.doIntercept(message);
        assertNull(message.getContent(Exception.class));
        SecurityContext security = message.get(SecurityContext.class);
        Principal principal = security == null ? null : security.getUserPrincipal();
        result.user = principal == null ? null : principal.getName();
        return result;
    }

    private static final class TestPrincipal implements Principal {

        private final String name;

        TestPrincipal(String name) {
            this.name = name;
        }

        @Override
        public String getName() {
            return name;
        }
    }

    /** Accepts any user with the password "right". */
    public static final class TestLoginModule implements LoginModule {

        private Subject subject;
        private CallbackHandler handler;
        private String name;

        @Override
        public void initialize(Subject s, CallbackHandler h, Map<String, ?> sharedState, Map<String, ?> options) {
            subject = s;
            handler = h;
        }

        @Override
        public boolean login() throws LoginException {
            NameCallback user = new NameCallback("user");
            PasswordCallback password = new PasswordCallback("password", false);
            try {
                handler.handle(new Callback[] {user, password});
            } catch (Exception e) {
                throw new LoginException(e.toString());
            }
            if (!"right".equals(new String(password.getPassword()))) {
                throw new FailedLoginException();
            }
            name = user.getName();
            return true;
        }

        @Override
        public boolean commit() {
            subject.getPrincipals().add(new TestPrincipal(name));
            return true;
        }

        @Override
        public boolean abort() {
            return true;
        }

        @Override
        public boolean logout() {
            return true;
        }
    }
}
