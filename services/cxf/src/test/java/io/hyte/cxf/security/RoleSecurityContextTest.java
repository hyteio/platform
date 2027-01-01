/*
 * Licensed under the Apache License, Version 2.0.
 */
package io.hyte.cxf.security;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.security.Principal;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

import javax.security.auth.Subject;

import org.apache.cxf.common.security.SimplePrincipal;
import org.apache.karaf.jaas.boot.principal.GroupPrincipal;
import org.apache.karaf.jaas.boot.principal.RolePrincipal;
import org.apache.karaf.jaas.boot.principal.UserPrincipal;
import org.junit.Test;

/**
 * Verifies that {@link RoleSecurityContext} classifies by the Karaf base principal types, so
 * realm-specific subclasses in another package (whose class names do <em>not</em> end with the
 * Karaf class names) are still recognised.
 */
public class RoleSecurityContextTest {

    /** Subclasses of the Karaf base types with names that CXF's endsWith classifier would not match. */
    private static final class AppUser extends UserPrincipal {
        AppUser(String name) {
            super(name);
        }
    }

    private static final class AppRole extends RolePrincipal {
        AppRole(String name) {
            super(name);
        }
    }

    private static final class AppGroup extends GroupPrincipal {
        AppGroup(String name) {
            super(name);
        }
    }

    private static Subject subjectOf(Principal... principals) {
        Set<Principal> set = new HashSet<>(Arrays.asList(principals));
        return new Subject(true, set, new HashSet<>(), new HashSet<>());
    }

    @Test
    public void groupSubclassIsARole() {
        RoleSecurityContext sc = new RoleSecurityContext(null,
                subjectOf(new AppUser("alice"), new AppGroup("Administrator")));
        assertTrue("group principal subclass should be a role", sc.isUserInRole("Administrator"));
    }

    @Test
    public void roleSubclassIsARole() {
        RoleSecurityContext sc = new RoleSecurityContext(null,
                subjectOf(new AppUser("alice"), new AppRole("manager")));
        assertTrue("role principal subclass should be a role", sc.isUserInRole("manager"));
    }

    @Test
    public void userPrincipalIsResolvedByType() {
        RoleSecurityContext sc = new RoleSecurityContext(null,
                subjectOf(new AppRole("manager"), new AppGroup("Administrator"), new AppUser("alice")));
        assertEquals("alice", sc.getUserPrincipal().getName());
    }

    @Test
    public void userIsNotARole() {
        RoleSecurityContext sc = new RoleSecurityContext(null,
                subjectOf(new AppUser("alice"), new AppGroup("Administrator")));
        assertFalse("the user name must not be a role", sc.isUserInRole("alice"));
    }

    @Test
    public void unknownRoleIsRejected() {
        RoleSecurityContext sc = new RoleSecurityContext(null,
                subjectOf(new AppUser("alice"), new AppGroup("Administrator")));
        assertFalse(sc.isUserInRole("Operator"));
        assertFalse(sc.isUserInRole(null));
    }

    @Test
    public void userRolesContainRolesAndGroupsButNotUser() {
        AppUser user = new AppUser("alice");
        AppRole role = new AppRole("manager");
        AppGroup group = new AppGroup("Administrator");
        RoleSecurityContext sc = new RoleSecurityContext(null, subjectOf(user, role, group));
        Set<Principal> roles = sc.getUserRoles();
        assertEquals(2, roles.size());
        assertTrue(roles.contains(role));
        assertTrue(roles.contains(group));
        assertFalse(roles.contains(user));
    }

    @Test
    public void fallbackUserWhenNoUserPrincipal() {
        RoleSecurityContext sc = new RoleSecurityContext(new SimplePrincipal("bob"),
                subjectOf(new AppGroup("Administrator")));
        assertEquals("bob", sc.getUserPrincipal().getName());
        assertTrue(sc.isUserInRole("Administrator"));
    }

    @Test
    public void noFallbackAndNoUserPrincipalYieldsNull() {
        RoleSecurityContext sc = new RoleSecurityContext(null,
                subjectOf(new AppGroup("Administrator")));
        assertNull(sc.getUserPrincipal());
    }
}
