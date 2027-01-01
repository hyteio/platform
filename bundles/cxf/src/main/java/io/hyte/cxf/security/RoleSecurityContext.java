/*
 * Licensed under the Apache License, Version 2.0.
 */
package io.hyte.cxf.security;

import java.security.Principal;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;

import javax.security.auth.Subject;

import org.apache.cxf.security.LoginSecurityContext;
import org.apache.karaf.jaas.boot.principal.GroupPrincipal;
import org.apache.karaf.jaas.boot.principal.RolePrincipal;
import org.apache.karaf.jaas.boot.principal.UserPrincipal;

/**
 * A {@link LoginSecurityContext} whose user principal and roles are taken from the authenticated
 * {@link Subject} by principal <em>type</em> rather than by exact class name.
 *
 * <p>CXF's stock {@code RolePrefixSecurityContextImpl} classifies a principal as a role only when
 * its concrete class name ends with a single configured class name (e.g.
 * {@code org.apache.karaf.jaas.boot.principal.RolePrincipal}). Application realms that contribute
 * their own principals as <em>subclasses</em> of the Karaf base principals, in their own package,
 * are therefore never recognised: {@code isUserInRole} always returns {@code false} and the user
 * principal resolves to an arbitrary non-role principal (the Subject's principals are an unordered
 * set).
 *
 * <p>This context instead classifies by the Karaf base types: every {@link RolePrincipal} or
 * {@link GroupPrincipal} (including any subclass, in any package) is a role named by its
 * {@link Principal#getName()}, and the single {@link UserPrincipal} is the user. Because the base
 * types are matched, a realm's own principal subclasses are recognised without this bundle
 * depending on the realm's classes, and without the realm having to duplicate every principal as a
 * parallel Karaf/CXF principal.
 */
public final class RoleSecurityContext implements LoginSecurityContext {

    private final Subject subject;
    private final Principal user;
    private final Set<Principal> roles;

    /**
     * @param fallbackUser the principal to report as the user when the Subject carries no
     *                     {@link UserPrincipal} (e.g. the principal CXF resolved from the login
     *                     name); may be {@code null}
     * @param subject      the authenticated Subject
     */
    public RoleSecurityContext(Principal fallbackUser, Subject subject) {
        this.subject = subject;
        Principal foundUser = null;
        Set<Principal> foundRoles = new LinkedHashSet<>();
        for (Principal principal : subject.getPrincipals()) {
            if (principal instanceof UserPrincipal) {
                if (foundUser == null) {
                    foundUser = principal;
                }
            } else if (principal instanceof RolePrincipal || principal instanceof GroupPrincipal) {
                foundRoles.add(principal);
            }
        }
        this.user = foundUser != null ? foundUser : fallbackUser;
        this.roles = Collections.unmodifiableSet(foundRoles);
    }

    @Override
    public Principal getUserPrincipal() {
        return user;
    }

    @Override
    public boolean isUserInRole(String role) {
        if (role == null) {
            return false;
        }
        for (Principal principal : roles) {
            if (role.equals(principal.getName())) {
                return true;
            }
        }
        return false;
    }

    @Override
    public Subject getSubject() {
        return subject;
    }

    @Override
    public Set<Principal> getUserRoles() {
        return roles;
    }
}
