package com.dayo.careround.authservice.services;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

/**
 * Ends access tokens before they expire. The gateway and realtime-service read this key: "off" refuses every token of the
 * person, a number refuses those issued before that second. It only has to outlive the tokens (15 minutes).
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class SessionEnd {

    static final String KEY = "careround:session-end:";
    static final Duration KEEP = Duration.ofMinutes(30);

    private final StringRedisTemplate redis;

    /** False if Redis did not take it: the tokens then work until they expire. */
    public boolean refuseAll(UUID userId) {
        return set(userId, "off");
    }

    public boolean refuseIssuedUntilNow(UUID userId) {
        return set(userId, String.valueOf(Instant.now().getEpochSecond()));
    }

    /** The account works again. False: it stays refused, for 30 minutes at most, unless this is repeated. */
    public boolean allowNew(UUID userId) {
        return set(userId, String.valueOf(Instant.now().getEpochSecond()));
    }

    private boolean set(UUID userId, String value) {
        try {
            redis.opsForValue().set(KEY + userId, value, KEEP);
            return true;
        } catch (DataAccessException e) {
            log.error("Redis did not take the end of the sessions of {} ({}): access tokens work until they expire, 15 minutes at most", userId, e.toString());
            return false;
        }
    }
}
