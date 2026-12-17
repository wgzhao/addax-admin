package com.wgzhao.addax.admin.service;

import com.wgzhao.addax.admin.common.Roles;
import com.wgzhao.addax.admin.exception.ApiException;
import com.wgzhao.addax.admin.model.EtlTable;
import com.wgzhao.addax.admin.repository.EtlTableRepo;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AuthzServiceTest
{
    private UserSourceGrantService grantService;
    private EtlTableRepo tableRepo;
    private AuthzService authzService;

    @BeforeEach
    void setUp()
    {
        SecurityContextHolder.clearContext();
        grantService = mock(UserSourceGrantService.class);
        tableRepo = mock(EtlTableRepo.class);
        authzService = new AuthzService(grantService, tableRepo);
    }

    @AfterEach
    void tearDown()
    {
        SecurityContextHolder.clearContext();
    }

    @Test
    void unauthenticatedContextFailsClosedToGuest()
    {
        assertEquals("", authzService.currentUsername());
        assertEquals(Roles.GUEST, authzService.currentRole());
        assertTrue(authzService.isGuest());
        assertFalse(authzService.isAdmin());
        assertEquals(Set.of(), authzService.operableSourceIds());
        assertFalse(authzService.canOperateSource(1));
        assertFalse(authzService.canViewOperationalSource(1));

        ApiException adminEx = assertThrows(ApiException.class, authzService::requireAdmin);
        assertEquals(403, adminEx.getCode());
        ApiException opEx = assertThrows(ApiException.class, () -> authzService.requireSourceOperate(1));
        assertEquals(403, opEx.getCode());
    }

    @Test
    void adminHasUnrestrictedSourceAndTableOperateAccessWithoutLoadingGrants()
    {
        authenticate("admin", "ROLE_ADMIN");

        assertTrue(authzService.isAdmin());
        assertFalse(authzService.isGuest());
        assertNull(authzService.operableSourceIds());
        assertTrue(authzService.canOperateSource(99));
        assertTrue(authzService.canViewOperationalSource(99));
        assertDoesNotThrow(authzService::requireAdmin);
        assertDoesNotThrow(() -> authzService.requireSourceOperate(99));

        verify(grantService, never()).load("admin");
    }

    @Test
    void guestCannotOperateOrViewOperationalDetailsEvenIfGrantsExist()
    {
        authenticate("viewer", "ROLE_GUEST");

        assertTrue(authzService.isGuest());
        assertEquals(Set.of(), authzService.operableSourceIds());
        assertTrue(authzService.canReadSource(1));
        assertFalse(authzService.canOperateSource(1));
        assertFalse(authzService.canViewOperationalSource(1));
        assertEquals(403, assertThrows(ApiException.class, () -> authzService.requireSourceOperate(1)).getCode());

        verify(grantService, never()).load("viewer");
    }

    @Test
    void userRoleEnforcesGrantedSourcesAndCachesUntilInvalidated()
    {
        authenticate("alice", "ROLE_USER");
        when(grantService.load("alice"))
            .thenReturn(Map.of(10, UserSourceGrantService.AccessLevel.OPERATE))
            .thenReturn(Map.of(20, UserSourceGrantService.AccessLevel.OPERATE));

        assertEquals(Set.of(10), authzService.operableSourceIds());
        assertTrue(authzService.canOperateSource(10));
        assertTrue(authzService.canViewOperationalSource(10));
        assertFalse(authzService.canOperateSource(20));
        assertEquals(403, assertThrows(ApiException.class, () -> authzService.requireSourceOperate(20)).getCode());

        // Within cache TTL, repeated checks must not hit the database again.
        verify(grantService, times(1)).load("alice");

        // Invalidation clears cache immediately so updated grants take effect on next check.
        authzService.invalidateGrants("alice");
        assertFalse(authzService.canOperateSource(10));
        assertTrue(authzService.canOperateSource(20));
        verify(grantService, times(2)).load("alice");
    }

    @Test
    void multiAuthorityAccountResolvesHighestRoleAndUnknownAuthorityFailsClosedToGuest()
    {
        authenticate("mixed", "ROLE_GUEST", "ROLE_USER", "ROLE_ADMIN");
        assertEquals(Roles.ADMIN, authzService.currentRole());

        authenticate("typo", "ROLE_SUPERUSER");
        assertEquals(Roles.GUEST, authzService.currentRole());
    }

    @Test
    void tableAccessChecksReturn404ForMissingTableAndEnforceSourceOwnership()
    {
        authenticate("alice", "ROLE_USER");
        when(grantService.load("alice")).thenReturn(Map.of(5, UserSourceGrantService.AccessLevel.OPERATE));
        when(tableRepo.findById(100L)).thenReturn(Optional.empty());

        EtlTable owned = new EtlTable();
        owned.setId(101L);
        owned.setSid(5);
        when(tableRepo.findById(101L)).thenReturn(Optional.of(owned));

        EtlTable unowned = new EtlTable();
        unowned.setId(102L);
        unowned.setSid(6);
        when(tableRepo.findById(102L)).thenReturn(Optional.of(unowned));

        assertEquals(404, assertThrows(ApiException.class, () -> authzService.requireTableRead(100L)).getCode());
        assertEquals(404, assertThrows(ApiException.class, () -> authzService.requireTableOperate(100L)).getCode());

        assertDoesNotThrow(() -> authzService.requireTableRead(101L));
        assertDoesNotThrow(() -> authzService.requireTableOperate(101L));
        assertDoesNotThrow(() -> authzService.requireTableRead(102L));
        assertEquals(403, assertThrows(ApiException.class, () -> authzService.requireTableOperate(102L)).getCode());
    }

    private void authenticate(String username, String... authorities)
    {
        List<SimpleGrantedAuthority> granted = List.of(authorities).stream()
            .map(SimpleGrantedAuthority::new)
            .toList();
        SecurityContextHolder.getContext().setAuthentication(
            new UsernamePasswordAuthenticationToken(username, "N/A", granted));
    }
}
