package com.dayo.careround.authservice.services;

import com.dayo.careround.authservice.exception.TooManyAttemptsException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** Counts unlock attempts since the last right password, per person. Without Redis nobody is locked out, like the gateway's limits. */
@Slf4j
@Component
@RequiredArgsConstructor
public class UnlockAttempts {

    private static final String KEY = "careround:auth:unlock-attempts:";
    private static final Duration WINDOW = Duration.ofMinutes(15);

    private final StringRedisTemplate redis;

    @Value("${app.unlock.wrong-passwords:10}")
    private int limit = 10;

    /** Counted before the password is looked at, so that guesses made at the same time count too. */
    public void before(UUID userId) {
        long wait;
        try {
            Long count = redis.opsForValue().increment(KEY + userId);
            Long left = redis.getExpire(KEY + userId, TimeUnit.SECONDS);
            if (left == null || left < 0) { // the first one, or a counter that lost its end
                redis.expire(KEY + userId, WINDOW);
                left = WINDOW.toSeconds();
            }
            if (count == null || count <= limit) return;
            wait = Math.max(1, left);
        } catch (DataAccessException e) {
            log.warn("Unlock attempts are not counted: {}", e.toString());
            return;
        }
        log.warn("AUDIT unlocking stopped after {} wrong passwords: userId={}", limit, userId);
        throw new TooManyAttemptsException(wait);
    }

    public void clear(UUID userId) {
        try {
            redis.delete(KEY + userId);
        } catch (DataAccessException e) {
            log.warn("Unlock attempts were not cleared: {}", e.toString());
        }
    }
}
