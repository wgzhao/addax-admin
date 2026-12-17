package com.wgzhao.addax.admin.service;

import com.wgzhao.addax.admin.common.Roles;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Reads the authoritative account state behind a JWT. The token is only a pointer: role, enabled
 * flag and auth_version are re-read here so a disabled account or a role change takes effect on the
 * next request instead of when the token expires.
 *
 * <p>Re-reading on every request costs one join per call, which is the query behind every single
 * API request. The state is therefore cached locally for a short TTL; account edits invalidate the
 * entry on the acting node and broadcast the username over the shared config channel so the other
 * nodes drop it too. The TTL is only the safety net for a lost pub/sub message.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class UserAuthStateService
{
    private static final String REDIS_CONFIG_CHANNEL = "system:config:reload";
    static final String AUTH_STATE_MESSAGE_PREFIX = "AUTH_STATE:";

    private final JdbcTemplate jdbcTemplate;
    private final StringRedisTemplate redisTemplate;

    @Value("${auth.state-cache-ttl-ms:10000}")
    private long cacheTtlMs;

    private final ConcurrentHashMap<String, CachedState> cache = new ConcurrentHashMap<>();

    public record AuthState(
        String username,
        boolean enabled,
        int authVersion,
        String role,
        boolean mustChangePassword)
    {
        public AuthState(String username, boolean enabled, int authVersion, String role)
        {
            this(username, enabled, authVersion, role, false);
        }
    }

    public AuthState load(String username)
    {
        long now = System.currentTimeMillis();
        CachedState cached = cache.get(username);
        if (cached != null && now - cached.loadedAt() < cacheTtlMs) {
            return cached.state();
        }
        AuthState loaded = query(username);
        cache.put(username, new CachedState(loaded, now));
        return loaded;
    }

    /**
     * Reads account state directly from the database without populating the local cache.
     * Used inside write transactions (such as password rotation) so uncommitted changes are
     * visible to the acting call without risking stale cache entries if the transaction rolls back.
     */
    public AuthState loadFresh(String username)
    {
        return query(username);
    }

    private AuthState query(String username)
    {
        List<AuthState> rows = jdbcTemplate.query(
            "select u.username, u.enabled, u.auth_version, u.must_change_password, a.authority " +
            "from users u left join authorities a on u.username = a.username " +
            "where u.username = ? order by a.authority",
            (rs, rowNum) -> new AuthState(
                rs.getString("username"),
                rs.getBoolean("enabled"),
                rs.getInt("auth_version"),
                Roles.normalize(rs.getString("authority")),
                rs.getBoolean("must_change_password")),
            username);
        if (rows.isEmpty()) {
            return null;
        }
        AuthState first = rows.get(0);
        String role = Roles.highest(rows.stream().map(AuthState::role).toList());
        return new AuthState(
            first.username(),
            first.enabled(),
            first.authVersion(),
            role,
            first.mustChangePassword());
    }

    public void bumpAuthVersion(String username)
    {
        jdbcTemplate.update(
            "update users set auth_version = auth_version + 1 where username = ?",
            username);
        invalidateAfterCommit(username);
    }

    public void markLastLogin(String username)
    {
        jdbcTemplate.update(
            "update users set last_login_at = now() where username = ?",
            username);
    }

    public void markPasswordChanged(String username)
    {
        jdbcTemplate.update(
            "update users set password_changed_at = now(), must_change_password = false where username = ?",
            username);
        invalidateAfterCommit(username);
    }

    public void markMustChangePassword(String username, boolean required)
    {
        jdbcTemplate.update(
            "update users set must_change_password = ? where username = ?",
            required, username);
        invalidateAfterCommit(username);
    }

    /**
     * Drops the cached state on this node only. Called by the pub/sub listener, where broadcasting
     * again would loop the message.
     */
    public void invalidate(String username)
    {
        if (username != null && !username.isBlank()) {
            cache.remove(username);
        }
    }

    /**
     * Invalidate locally now, then tell the other nodes once the account edit is committed. A
     * broadcast before commit would make them re-read and cache the pre-commit row for a whole TTL.
     * Creation and deletion go through here too: a deleted account must stop authenticating and a
     * re-created one must not inherit the old cached state.
     */
    public void invalidateAfterCommit(String username)
    {
        invalidate(username);
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            broadcast(username);
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization()
        {
            @Override
            public void afterCommit()
            {
                broadcast(username);
            }
        });
    }

    private void broadcast(String username)
    {
        if (username == null || username.isBlank()) {
            return;
        }
        try {
            redisTemplate.convertAndSend(REDIS_CONFIG_CHANNEL, AUTH_STATE_MESSAGE_PREFIX + username);
        }
        catch (Exception ex) {
            log.warn("Failed to broadcast the auth state change for {}: {}", username, ex.getMessage());
        }
    }

    private record CachedState(AuthState state, long loadedAt)
    {
    }
}
