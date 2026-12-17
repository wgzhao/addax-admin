package com.wgzhao.addax.admin.config;

import com.wgzhao.addax.admin.audit.AuditRecorder;
import com.wgzhao.addax.admin.service.JwtService;
import com.wgzhao.addax.admin.service.UserAuthStateService;
import io.jsonwebtoken.Claims;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class JwtFilterPasswordChangeTest
{
    private JwtService jwtService;
    private UserAuthStateService userAuthStateService;
    private AuditRecorder auditRecorder;
    private JwtFilter filter;

    @BeforeEach
    void setUp()
    {
        jwtService = mock(JwtService.class);
        userAuthStateService = mock(UserAuthStateService.class);
        auditRecorder = mock(AuditRecorder.class);
        filter = new JwtFilter(jwtService, userAuthStateService, auditRecorder);
    }

    @AfterEach
    void tearDown()
    {
        SecurityContextHolder.clearContext();
    }

    @Test
    void blocksBusinessEndpointsWhenPasswordChangeIsRequired()
        throws Exception
    {
        stubValidToken("admin", 0);
        when(userAuthStateService.load("admin")).thenReturn(
            new UserAuthStateService.AuthState("admin", true, 0, "admin", true)
        );

        for (String[] blocked : new String[][] {
            {"GET", "/api/v1/tables"},
            {"POST", "/api/v1/sources"},
            {"PUT", "/api/v1/users/me"},
            {"GET", "/api/v1/users"},
            {"GET", "/api/v1/user-notifications/unread-count"}
        }) {
            MockHttpServletRequest request = buildRequest(blocked[0], blocked[1]);
            MockHttpServletResponse response = new MockHttpServletResponse();
            FilterChain chain = mock(FilterChain.class);

            filter.doFilter(request, response, chain);

            assertEquals(403, response.getStatus(), "Expected 403 for " + blocked[0] + " " + blocked[1]);
            assertTrue(response.getContentAsString().contains("PASSWORD_CHANGE_REQUIRED"));
            assertNull(SecurityContextHolder.getContext().getAuthentication());
            verify(chain, never()).doFilter(any(), any());
        }
    }

    @Test
    void allowsNecessaryAuthAndSelfStatusEndpointsWhenPasswordChangeIsRequired()
        throws Exception
    {
        stubValidToken("admin", 0);
        when(userAuthStateService.load("admin")).thenReturn(
            new UserAuthStateService.AuthState("admin", true, 0, "admin", true)
        );

        for (String[] allowed : new String[][] {
            {"GET", "/api/v1/users/me"},
            {"GET", "/api/v1/users/me/"},
            {"POST", "/api/v1/auth/change-password"},
            {"POST", "/api/v1/auth/logout"},
            {"POST", "/api/v1/auth/login"},
            {"OPTIONS", "/api/v1/tables"}
        }) {
            SecurityContextHolder.clearContext();
            MockHttpServletRequest request = buildRequest(allowed[0], allowed[1]);
            MockHttpServletResponse response = new MockHttpServletResponse();
            FilterChain chain = mock(FilterChain.class);

            filter.doFilter(request, response, chain);

            assertEquals(200, response.getStatus(), "Expected allow for " + allowed[0] + " " + allowed[1]);
            assertNotNull(SecurityContextHolder.getContext().getAuthentication());
            verify(chain).doFilter(request, response);
        }
        verify(auditRecorder, never()).denied(eq("PASSWORD_CHANGE_REQUIRED"), any(), any(), any(), any(), any(), any());
    }

    @Test
    void unlocksBusinessEndpointsOncePasswordChangeFlagIsCleared()
        throws Exception
    {
        stubValidToken("admin", 1);
        when(userAuthStateService.load("admin")).thenReturn(
            new UserAuthStateService.AuthState("admin", true, 1, "admin", false)
        );

        MockHttpServletRequest request = buildRequest("GET", "/api/v1/tables");
        MockHttpServletResponse response = new MockHttpServletResponse();
        FilterChain chain = mock(FilterChain.class);

        filter.doFilter(request, response, chain);

        assertEquals(200, response.getStatus());
        assertNotNull(SecurityContextHolder.getContext().getAuthentication());
        assertEquals("admin", SecurityContextHolder.getContext().getAuthentication().getName());
        verify(chain).doFilter(request, response);
    }

    @Test
    void rejectsOldTokenWithStaleAuthVersionAfterPasswordChange()
        throws Exception
    {
        stubValidToken("admin", 0);
        when(userAuthStateService.load("admin")).thenReturn(
            new UserAuthStateService.AuthState("admin", true, 1, "admin", false)
        );

        MockHttpServletRequest request = buildRequest("GET", "/api/v1/users/me");
        MockHttpServletResponse response = new MockHttpServletResponse();
        FilterChain chain = mock(FilterChain.class);

        filter.doFilter(request, response, chain);

        assertEquals(401, response.getStatus());
        verify(chain, never()).doFilter(any(), any());
    }

    @Test
    void throttlesPasswordChangeDeniedAuditPerUserWithinWindow()
        throws Exception
    {
        AtomicLong now = new AtomicLong(1_000_000L);
        JwtFilter throttledFilter = new JwtFilter(
            jwtService,
            userAuthStateService,
            auditRecorder,
            60_000L,
            now::get
        );

        stubValidToken("admin", 0);
        when(userAuthStateService.load("admin")).thenReturn(
            new UserAuthStateService.AuthState("admin", true, 0, "admin", true)
        );
        when(userAuthStateService.load("user")).thenReturn(
            new UserAuthStateService.AuthState("user", true, 0, "user", true)
        );

        // Two rapid requests from admin within 60s -> both return 403, only one audit row.
        for (int i = 0; i < 2; i++) {
            MockHttpServletResponse resp = new MockHttpServletResponse();
            throttledFilter.doFilter(buildRequest("GET", "/api/v1/tables"), resp, mock(FilterChain.class));
            assertEquals(403, resp.getStatus());
            now.addAndGet(5_000L);
        }
        verify(auditRecorder, times(1)).denied(
            eq("PASSWORD_CHANGE_REQUIRED"), eq("SECURITY"), eq("WARNING"), eq("API"),
            eq("admin"), any(), any()
        );

        // A different user in the same window still records their own audit row.
        stubValidToken("user", 0);
        MockHttpServletResponse userResp = new MockHttpServletResponse();
        throttledFilter.doFilter(buildRequest("GET", "/api/v1/tables"), userResp, mock(FilterChain.class));
        assertEquals(403, userResp.getStatus());
        verify(auditRecorder, times(1)).denied(
            eq("PASSWORD_CHANGE_REQUIRED"), eq("SECURITY"), eq("WARNING"), eq("API"),
            eq("user"), any(), any()
        );

        // After the throttle window elapses, admin's next blocked call is audited again.
        now.addAndGet(60_000L);
        stubValidToken("admin", 0);
        MockHttpServletResponse afterWindowResp = new MockHttpServletResponse();
        throttledFilter.doFilter(buildRequest("GET", "/api/v1/tables"), afterWindowResp, mock(FilterChain.class));
        assertEquals(403, afterWindowResp.getStatus());
        verify(auditRecorder, times(2)).denied(
            eq("PASSWORD_CHANGE_REQUIRED"), eq("SECURITY"), eq("WARNING"), eq("API"),
            eq("admin"), any(), any()
        );
    }

    private void stubValidToken(String username, int authVersion)
    {
        Claims claims = mock(Claims.class);
        when(claims.getSubject()).thenReturn(username);
        when(claims.getId()).thenReturn("jwt-id-1");
        when(jwtService.resolveToken(any())).thenReturn("valid-token");
        when(jwtService.parseTokenClaims("valid-token")).thenReturn(claims);
        when(jwtService.authVersion(claims)).thenReturn(authVersion);
    }

    private MockHttpServletRequest buildRequest(String method, String uri)
    {
        MockHttpServletRequest request = new MockHttpServletRequest(method, uri);
        request.setContextPath("/api/v1");
        request.addHeader("Authorization", "Bearer valid-token");
        return request;
    }
}
