package com.era.ratelimitpoc.service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import com.era.ratelimitpoc.config.PocProperties;
import com.era.ratelimitpoc.model.QrState;
import com.era.ratelimitpoc.model.RateLimitDecision;
import io.lettuce.core.ScriptOutputType;
import io.lettuce.core.ScoredValue;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.api.sync.RedisCommands;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

@Service
public class QrSlidingWindowService {

    private static final String KEY_PREFIX = "poc:sliding-window:qr:";

    private static final String CHECK_SCRIPT = """
            local key = KEYS[1]
            local limit = tonumber(ARGV[1])
            local window_ms = tonumber(ARGV[2])
            local ttl_ms = tonumber(ARGV[3])
            local request_id = ARGV[4]

            local redis_time = redis.call('TIME')
            local now = tonumber(redis_time[1]) * 1000
                    + math.floor(tonumber(redis_time[2]) / 1000)
            local cutoff = now - window_ms

            redis.call('ZREMRANGEBYSCORE', key, '-inf', cutoff)

            local count = redis.call('ZCARD', key)
            if count >= limit then
                local oldest = redis.call('ZRANGE', key, 0, 0, 'WITHSCORES')
                local retry_after_ms = tonumber(oldest[2]) + window_ms - now
                return {0, 0, retry_after_ms}
            end

            redis.call('ZADD', key, now, request_id)
            redis.call('PEXPIRE', key, ttl_ms)
            return {1, limit - count - 1, 0}
            """;

    private final RedisCommands<String, String> redis;
    private final PocProperties properties;
    private final KeyHasher keyHasher;

    public QrSlidingWindowService(
            @Qualifier("stringRedisConnection")
            StatefulRedisConnection<String, String> connection,
            PocProperties properties,
            KeyHasher keyHasher) {

        this.redis = connection.sync();
        this.properties = properties;
        this.keyHasher = keyHasher;
    }

    public RateLimitDecision check(String qrId) {
        PocProperties.Qr qr = properties.getRateLimit().getQr();
        long windowMilliseconds = qr.getWindow().toMillis();
        long ttlMilliseconds = Math.addExact(windowMilliseconds, qr.getTtlGrace().toMillis());

        List<?> result = redis.eval(
                CHECK_SCRIPT,
                ScriptOutputType.MULTI,
                new String[]{redisKey(qrId)},
                String.valueOf(qr.getLimit()),
                String.valueOf(windowMilliseconds),
                String.valueOf(ttlMilliseconds),
                UUID.randomUUID().toString());

        boolean allowed = number(result.get(0)) == 1;
        long remaining = number(result.get(1));
        long retryAfterMilliseconds = number(result.get(2));

        if (allowed) {
            return RateLimitDecision.allowed("REDIS_QR_SLIDING_WINDOW", qrId, remaining);
        }

        long retryAfterSeconds = Math.max(
                1,
                (long) Math.ceil(retryAfterMilliseconds / 1000.0));

        return RateLimitDecision.rejected(
                "REDIS_QR_SLIDING_WINDOW",
                qrId,
                remaining,
                retryAfterSeconds);
    }

    public QrState state(String qrId) {
        PocProperties.Qr qr = properties.getRateLimit().getQr();
        String key = redisKey(qrId);
        long cutoff = Instant.now().minus(qr.getWindow()).toEpochMilli();

        List<Instant> timestamps = new ArrayList<>();
        for (ScoredValue<String> entry : redis.zrangeWithScores(key, 0, -1)) {
            if (entry.getScore() > cutoff) {
                timestamps.add(Instant.ofEpochMilli((long) entry.getScore()));
            }
        }

        long count = timestamps.size();
        return new QrState(
                qrId,
                key,
                count,
                Math.max(0, qr.getLimit() - count),
                redis.pttl(key),
                List.copyOf(timestamps));
    }

    private String redisKey(String qrId) {
        return KEY_PREFIX + keyHasher.hash(qrId);
    }

    private long number(Object value) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        return Long.parseLong(String.valueOf(value));
    }
}
