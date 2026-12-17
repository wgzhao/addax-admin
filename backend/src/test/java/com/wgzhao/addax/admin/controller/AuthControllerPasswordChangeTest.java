package com.wgzhao.addax.admin.controller;

import com.wgzhao.addax.admin.audit.AuditRecorder;
import com.wgzhao.addax.admin.dto.ApiResponse;
import com.wgzhao.addax.admin.dto.AuthRequestDTO;
import com.wgzhao.addax.admin.dto.ChangePasswordDTO;
import com.wgzhao.addax.admin.dto.ChangePasswordResponse;
import com.wgzhao.addax.admin.dto.LoginResponse;
import com.wgzhao.addax.admin.service.JwtService;
import com.wgzhao.addax.admin.service.UserAuthStateService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.provisioning.JdbcUserDetailsManager;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AuthControllerPasswordChangeTest
{
    private JwtService jwtService;
    private AuthenticationManager authenticationManager;
    private JdbcUserDetailsManager userDetailsManager;
    private PasswordEncoder passwordEncoder;
    private UserAuthStateService userAuthStateService;
    private AuditRecorder auditRecorder;
    private AuthController controller;

    @BeforeEach
    void setUp()
    {
        jwtService = mock(JwtService.class);
        authenticationManager = mock(AuthenticationManager.class);
        userDetailsManager = mock(JdbcUserDetailsManager.class);
        passwordEncoder = mock(PasswordEncoder.class);
        userAuthStateService = mock(UserAuthStateService.class);
        auditRecorder = mock(AuditRecorder.class);
        controller = new AuthController(
            jwtService,
            authenticationManager,
            userDetailsManager,
            passwordEncoder,
            userAuthStateService,
            auditRecorder
        );
    }

    @AfterEach
    void tearDown()
    {
        SecurityContextHolder.clearContext();
    }

    @Test
    void loginReturnsMustChangePasswordTrueWhenFlaggedInDatabase()
    {
        Authentication authenticated = new UsernamePasswordAuthenticationToken(
            "admin", "admin123", List.of(new SimpleGrantedAuthority("admin"))
        );
        when(authenticationManager.authenticate(any())).thenReturn(authenticated);
        when(userAuthStateService.load("admin")).thenReturn(
            new UserAuthStateService.AuthState("admin", true, 0, "admin", true)
        );
        when(jwtService.generateToken("admin", List.of("admin"), 0)).thenReturn("jwt-initial");

        ResponseEntity<LoginResponse> response = controller.AuthenticateAndGetToken(
            new AuthRequestDTO("admin", "admin123")
        );

        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertNotNull(response.getBody());
        assertEquals(0, response.getBody().code());
        assertEquals("jwt-initial", response.getBody().data());
        assertTrue(response.getBody().mustChangePassword());
        verify(userAuthStateService, never()).markMustChangePassword(anyString(), anyBoolean());
    }

    @Test
    void loginDetectsAndPersistsDefaultPasswordOnUpgradedDatabase()
    {
        Authentication authenticated = new UsernamePasswordAuthenticationToken(
            "admin", "admin123", List.of(new SimpleGrantedAuthority("admin"))
        );
        when(authenticationManager.authenticate(any())).thenReturn(authenticated);
        // Simulate an upgraded DB where admin's bcrypt hash used a non-seed salt so V0012 left
        // must_change_password=false, yet the plaintext credential is still admin123.
        when(userAuthStateService.load("admin")).thenReturn(
            new UserAuthStateService.AuthState("admin", true, 1, "admin", false)
        );
        when(jwtService.generateToken("admin", List.of("admin"), 1)).thenReturn("jwt-upgraded");

        ResponseEntity<LoginResponse> response = controller.AuthenticateAndGetToken(
            new AuthRequestDTO("admin", "admin123")
        );

        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertNotNull(response.getBody());
        assertTrue(response.getBody().mustChangePassword());
        verify(userAuthStateService).markMustChangePassword("admin", true);
    }

    @Test
    void loginLeavesCustomPasswordUsersUnaffected()
    {
        Authentication authenticated = new UsernamePasswordAuthenticationToken(
            "admin", "RotatedPass#2026", List.of(new SimpleGrantedAuthority("admin"))
        );
        when(authenticationManager.authenticate(any())).thenReturn(authenticated);
        when(userAuthStateService.load("admin")).thenReturn(
            new UserAuthStateService.AuthState("admin", true, 3, "admin", false)
        );
        when(jwtService.generateToken("admin", List.of("admin"), 3)).thenReturn("jwt-custom");

        ResponseEntity<LoginResponse> response = controller.AuthenticateAndGetToken(
            new AuthRequestDTO("admin", "RotatedPass#2026")
        );

        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertNotNull(response.getBody());
        assertEquals("jwt-custom", response.getBody().data());
        assertFalse(response.getBody().mustChangePassword());
        verify(userAuthStateService, never()).markMustChangePassword(anyString(), anyBoolean());
    }

    @Test
    void loginHonorsExplicitMustChangePasswordForNonDefaultUser()
    {
        Authentication authenticated = new UsernamePasswordAuthenticationToken(
            "ops", "TempPass99", List.of(new SimpleGrantedAuthority("user"))
        );
        when(authenticationManager.authenticate(any())).thenReturn(authenticated);
        when(userAuthStateService.load("ops")).thenReturn(
            new UserAuthStateService.AuthState("ops", true, 0, "user", true)
        );
        when(jwtService.generateToken("ops", List.of("user"), 0)).thenReturn("jwt-ops");

        ResponseEntity<LoginResponse> response = controller.AuthenticateAndGetToken(
            new AuthRequestDTO("ops", "TempPass99")
        );

        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertNotNull(response.getBody());
        assertTrue(response.getBody().mustChangePassword());
    }

    @Test
    void changePasswordRejectsWrongCurrentPassword()
    {
        setCurrentUser("admin", "admin");
        when(authenticationManager.authenticate(any()))
            .thenThrow(new BadCredentialsException("bad credentials"));

        ChangePasswordResponse response = controller.changePassword(
            new ChangePasswordDTO("wrong-pass", "NewStrong#2026")
        );

        assertEquals(403, response.code());
        assertNull(response.token());
        verify(userDetailsManager, never()).updateUser(any());
        verify(userAuthStateService, never()).markPasswordChanged(anyString());
    }

    @Test
    void changePasswordRejectsTooShortSameOrDefaultNewPassword()
    {
        setCurrentUser("admin", "admin");
        Authentication authenticated = new UsernamePasswordAuthenticationToken(
            "admin", "old", List.of(new SimpleGrantedAuthority("admin"))
        );
        when(authenticationManager.authenticate(any())).thenReturn(authenticated);

        ChangePasswordResponse tooShort = controller.changePassword(
            new ChangePasswordDTO("admin123", "12345")
        );
        assertEquals(400, tooShort.code());

        ChangePasswordResponse identical = controller.changePassword(
            new ChangePasswordDTO("admin123", "admin123")
        );
        assertEquals(400, identical.code());

        ChangePasswordResponse revertToDefault = controller.changePassword(
            new ChangePasswordDTO("CustomPass1", "admin123")
        );
        assertEquals(400, revertToDefault.code());

        ChangePasswordResponse switchToOtherAccountDefault = controller.changePassword(
            new ChangePasswordDTO("CustomPass1", "user123")
        );
        assertEquals(400, switchToOtherAccountDefault.code());

        setCurrentUser("ops", "user");
        Authentication opsAuth = new UsernamePasswordAuthenticationToken(
            "ops", "CustomPass1", List.of(new SimpleGrantedAuthority("user"))
        );
        when(authenticationManager.authenticate(any())).thenReturn(opsAuth);

        ChangePasswordResponse customUserToDefault = controller.changePassword(
            new ChangePasswordDTO("CustomPass1", "admin123")
        );
        assertEquals(400, customUserToDefault.code());

        verify(userDetailsManager, never()).updateUser(any());
        verify(userAuthStateService, never()).markPasswordChanged(anyString());
        verify(userAuthStateService, never()).bumpAuthVersion(anyString());
    }

    @Test
    void changePasswordClearsRequirementBumpsVersionAndReturnsFreshToken()
    {
        setCurrentUser("admin", "admin");
        Authentication authenticated = new UsernamePasswordAuthenticationToken(
            "admin", "admin123", List.of(new SimpleGrantedAuthority("admin"))
        );
        when(authenticationManager.authenticate(any())).thenReturn(authenticated);
        when(userDetailsManager.loadUserByUsername("admin")).thenReturn(
            User.withUsername("admin").password("old-hash").authorities("admin").build()
        );
        when(passwordEncoder.encode("NewStrong#2026")).thenReturn("new-hash");
        when(userAuthStateService.loadFresh("admin")).thenReturn(
            new UserAuthStateService.AuthState("admin", true, 2, "admin", false)
        );
        when(jwtService.generateToken("admin", List.of("admin"), 2)).thenReturn("jwt-refreshed");

        ChangePasswordResponse response = controller.changePassword(
            new ChangePasswordDTO("admin123", "NewStrong#2026")
        );

        assertEquals(0, response.code());
        assertEquals("password changed", response.data());
        assertEquals("jwt-refreshed", response.token());
        assertFalse(response.mustChangePassword());
        verify(userDetailsManager).updateUser(any());
        verify(userAuthStateService).markPasswordChanged("admin");
        verify(userAuthStateService).bumpAuthVersion("admin");
        verify(jwtService).generateToken(eq("admin"), eq(List.of("admin")), eq(2));
        assertNull(SecurityContextHolder.getContext().getAuthentication());
    }

    @Test
    void logoutAuditsAndClearsSecurityContext()
    {
        setCurrentUser("admin", "admin");

        ApiResponse<String> response = controller.logout();

        assertEquals(0, response.code());
        assertNull(SecurityContextHolder.getContext().getAuthentication());
        verify(auditRecorder).success(eq("AUTH_LOGOUT"), eq("AUTH"), eq("INFO"), eq("USER"),
            eq("admin"), eq("admin"), eq(null), eq(null), any(), eq("admin"));
    }

    private void setCurrentUser(String username, String role)
    {
        SecurityContextHolder.getContext().setAuthentication(
            new UsernamePasswordAuthenticationToken(
                username, "n/a", List.of(new SimpleGrantedAuthority(role))
            )
        );
    }
}
