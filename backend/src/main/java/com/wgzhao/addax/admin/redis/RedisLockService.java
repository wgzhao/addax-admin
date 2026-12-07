package com.wgzhao.addax.admin.redis;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.Collections;
import java.util.UUID;

@Service
public class RedisLockService
{
    private static final DefaultRedisScript<Long> RELEASE_SCRIPT = new DefaultRedisScript<>(
        "if redis.call('get',KEYS[1]) == ARGV[1] then return redis.call('del',KEYS[1]) else return 0 end",
        Long.class
    );
    private final StringRedisTemplate redisTemplate;

    public RedisLockService(StringRedisTemplate redisTemplate)
    {
        this.redisTemplate = redisTemplate;
    }

    /**
     * Try to acquire a lock. Returns a token string when acquired, or null when not acquired.
     */
    public String tryLock(String key, Duration ttl)
    {
        String token = UUID.randomUUID().toString();
        Boolean ok = redisTemplate.opsForValue().setIfAbsent(key, token, ttl);
        if (Boolean.TRUE.equals(ok)) {
            return token;
        }
        return null;
    }

    /**
     * Release a lock previously acquired with tryLock. Returns true if released.
     */
    public boolean release(String key, String token)
    {
        try {
            Long res = redisTemplate.execute(RELEASE_SCRIPT, Collections.singletonList(key), token);
            return res > 0L;
        }
        catch (Exception e) {
            // best-effort; log at caller
            return false;
        }
    }
}
