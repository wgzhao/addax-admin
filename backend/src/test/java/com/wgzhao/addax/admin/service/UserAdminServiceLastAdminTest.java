package com.wgzhao.addax.admin.service;

import com.wgzhao.addax.admin.dto.UpdateUserDTO;
import com.wgzhao.addax.admin.exception.ApiException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.provisioning.JdbcUserDetailsManager;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class UserAdminServiceLastAdminTest
{
    private JdbcUserDetailsManager userDetailsManager;
    private PasswordEncoder passwordEncoder;
    private UserAuthStateService userAuthStateService;
    private UserSourceGrantService userSourceGrantService;
    private AuthzService authzService;
    private JdbcTemplate jdbcTemplate;
    private UserAdminService service;

    @BeforeEach
    void setUp()
    {
        userDetailsManager = mock(JdbcUserDetailsManager.class);
        passwordEncoder = mock(PasswordEncoder.class);
        userAuthStateService = mock(UserAuthStateService.class);
        userSourceGrantService = mock(UserSourceGrantService.class);
        authzService = mock(AuthzService.class);
        jdbcTemplate = mock(JdbcTemplate.class);
        service = new UserAdminService(
            userDetailsManager,
            passwordEncoder,
            userAuthStateService,
            userSourceGrantService,
            authzService,
            jdbcTemplate
        );

        var auth = new UsernamePasswordAuthenticationToken(
            "admin",
            "n/a",
            List.of(new SimpleGrantedAuthority("admin"))
        );
        SecurityContextHolder.getContext().setAuthentication(auth);
    }

    @AfterEach
    void tearDown()
    {
        SecurityContextHolder.clearContext();
    }

    @Test
    void blocksDemotingLastEnabledAdminWithRowLock()
    {
        when(userDetailsManager.userExists("admin")).thenReturn(true);
        when(userDetailsManager.loadUserByUsername("admin")).thenReturn(
            User.withUsername("admin").password("hash").authorities("admin").build()
        );
        when(jdbcTemplate.query(
            contains("select authority from authorities"),
            ArgumentMatchers.<RowMapper<String>>any(),
            eq("admin")
        )).thenReturn(List.of("admin"));
        Map<String, Object> profile = new HashMap<>();
        profile.put("display_name", "Admin");
        profile.put("email", null);
        profile.put("remark", null);
        profile.put("created_at", null);
        profile.put("last_login_at", null);
        profile.put("password_changed_at", null);
        when(jdbcTemplate.queryForMap(contains("from users where username = ?"), eq("admin")))
            .thenReturn(profile);
        when(jdbcTemplate.queryForList(contains("for update"), eq(String.class)))
            .thenReturn(List.of("admin"));

        UpdateUserDTO dto = new UpdateUserDTO(null, "user", null, null, null);
        ApiException ex = assertThrows(ApiException.class, () -> service.updateUser("admin", dto));
        assertEquals(400, ex.getCode());
        assertEquals("不能降级最后一个启用的管理员账号", ex.getMessage());
        verify(userDetailsManager, never()).updateUser(any());
    }

    @Test
    void blocksDisablingLastEnabledAdminWithRowLock()
    {
        SecurityContextHolder.getContext().setAuthentication(
            new UsernamePasswordAuthenticationToken(
                "operator",
                "n/a",
                List.of(new SimpleGrantedAuthority("admin"))
            )
        );
        when(userDetailsManager.userExists("admin")).thenReturn(true);
        when(jdbcTemplate.queryForList(contains("for update"), eq(String.class)))
            .thenReturn(List.of("admin"));

        ApiException ex = assertThrows(ApiException.class, () -> service.disableUser("admin"));
        assertEquals(400, ex.getCode());
        assertEquals("不能禁用最后一个启用的管理员账号", ex.getMessage());
        verify(userDetailsManager, never()).updateUser(any());
    }

    @Test
    void blocksDeletingLastEnabledAdminWithRowLock()
    {
        SecurityContextHolder.getContext().setAuthentication(
            new UsernamePasswordAuthenticationToken(
                "operator",
                "n/a",
                List.of(new SimpleGrantedAuthority("admin"))
            )
        );
        when(userDetailsManager.userExists("admin")).thenReturn(true);
        when(jdbcTemplate.queryForList(contains("for update"), eq(String.class)))
            .thenReturn(List.of("admin"));

        ApiException ex = assertThrows(ApiException.class, () -> service.deleteUser("admin"));
        assertEquals(400, ex.getCode());
        assertEquals("不能删除最后一个启用的管理员账号", ex.getMessage());
        verify(userDetailsManager, never()).deleteUser(anyString());
    }

    @Test
    void allowsDeletingAdminWhenAnotherEnabledAdminExists()
    {
        SecurityContextHolder.getContext().setAuthentication(
            new UsernamePasswordAuthenticationToken(
                "admin1",
                "n/a",
                List.of(new SimpleGrantedAuthority("admin"))
            )
        );
        when(userDetailsManager.userExists("admin2")).thenReturn(true);
        when(jdbcTemplate.queryForList(contains("for update"), eq(String.class)))
            .thenReturn(List.of("admin1", "admin2"));

        service.deleteUser("admin2");

        verify(userDetailsManager).deleteUser("admin2");
        verify(userAuthStateService).invalidateAfterCommit("admin2");
    }
}
