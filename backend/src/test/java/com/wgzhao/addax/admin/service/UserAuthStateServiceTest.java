package com.wgzhao.addax.admin.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class UserAuthStateServiceTest
{
    private JdbcTemplate jdbcTemplate;
    private StringRedisTemplate redisTemplate;
    private UserAuthStateService service;

    @BeforeEach
    void setUp()
    {
        jdbcTemplate = mock(JdbcTemplate.class);
        redisTemplate = mock(StringRedisTemplate.class);
        service = new UserAuthStateService(jdbcTemplate, redisTemplate);
        ReflectionTestUtils.setField(service, "cacheTtlMs", 60_000L);
    }

    @Test
    void markPasswordChangedClearsFlagAndInvalidatesCache()
    {
        when(jdbcTemplate.query(
            contains("u.must_change_password"),
            ArgumentMatchers.<RowMapper<UserAuthStateService.AuthState>>any(),
            eq("admin")
        ))
            .thenReturn(List.of(new UserAuthStateService.AuthState("admin", true, 0, "admin", true)))
            .thenReturn(List.of(new UserAuthStateService.AuthState("admin", true, 1, "admin", false)));

        UserAuthStateService.AuthState initial = service.load("admin");
        assertNotNull(initial);
        assertTrue(initial.mustChangePassword());

        service.markPasswordChanged("admin");

        verify(jdbcTemplate).update(
            contains("must_change_password = false"),
            eq("admin")
        );
        verify(redisTemplate).convertAndSend("system:config:reload", "AUTH_STATE:admin");

        UserAuthStateService.AuthState reloaded = service.load("admin");
        assertNotNull(reloaded);
        assertFalse(reloaded.mustChangePassword());
        assertEquals(1, reloaded.authVersion());
    }

    @Test
    void loadFreshBypassesCacheWithoutPopulatingIt()
    {
        when(jdbcTemplate.query(
            contains("u.must_change_password"),
            ArgumentMatchers.<RowMapper<UserAuthStateService.AuthState>>any(),
            eq("admin")
        ))
            .thenReturn(List.of(new UserAuthStateService.AuthState("admin", true, 1, "admin", false)))
            .thenReturn(List.of(new UserAuthStateService.AuthState("admin", true, 2, "admin", false)));

        UserAuthStateService.AuthState first = service.loadFresh("admin");
        UserAuthStateService.AuthState second = service.load("admin");

        assertNotNull(first);
        assertNotNull(second);
        assertEquals(1, first.authVersion());
        assertEquals(2, second.authVersion());
        verify(jdbcTemplate, times(2)).query(
            contains("u.must_change_password"),
            ArgumentMatchers.<RowMapper<UserAuthStateService.AuthState>>any(),
            eq("admin")
        );
    }
}
