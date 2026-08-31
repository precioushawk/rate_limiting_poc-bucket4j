package com.era.ratelimitpoc.service;

import java.time.Duration;

import com.era.ratelimitpoc.config.PocProperties;
import com.era.ratelimitpoc.model.IpState;
import com.era.ratelimitpoc.model.RateLimitDecision;
import io.github.bucket4j.Bandwidth;
import io.github.bucket4j.Bucket;
import io.github.bucket4j.BucketConfiguration;
import io.github.bucket4j.ConsumptionProbe;
import io.github.bucket4j.redis.lettuce.cas.LettuceBasedProxyManager;
import org.springframework.stereotype.Service;

@Service
public class IpRateLimitService {

    private static final String KEY_PREFIX = "poc:bucket4j:ip:";

    private final LettuceBasedProxyManager<String> proxyManager;
    private final PocProperties properties;
    private final KeyHasher keyHasher;

    public IpRateLimitService(
            LettuceBasedProxyManager<String> proxyManager,
            PocProperties properties,
            KeyHasher keyHasher) {

        this.proxyManager = proxyManager;
        this.properties = properties;
        this.keyHasher = keyHasher;
    }

    public RateLimitDecision check(String subject) {
        ConsumptionProbe probe = bucket(subject).tryConsumeAndReturnRemaining(1);

        if (probe.isConsumed()) {
            return RateLimitDecision.allowed(
                    "BUCKET4J_IP",
                    subject,
                    probe.getRemainingTokens());
        }

        long retryAfterSeconds = Math.max(
                1,
                (long) Math.ceil(probe.getNanosToWaitForRefill() / 1_000_000_000.0));

        return RateLimitDecision.rejected(
                "BUCKET4J_IP",
                subject,
                probe.getRemainingTokens(),
                retryAfterSeconds);
    }

    public IpState state(String subject) {
        String redisKey = redisKey(subject);
        return new IpState(subject, redisKey, bucket(subject).getAvailableTokens());
    }

    private Bucket bucket(String subject) {
        return proxyManager.getProxy(redisKey(subject), this::configuration);
    }

    private String redisKey(String subject) {
        return KEY_PREFIX + keyHasher.hash(subject);
    }

    private BucketConfiguration configuration() {
        PocProperties.Ip ip = properties.getRateLimit().getIp();

        Bandwidth perMinute = Bandwidth.builder()
                .capacity(ip.getPerMinute())
                .refillGreedy(ip.getPerMinute(), Duration.ofMinutes(1))
                .build();

        Bandwidth perHour = Bandwidth.builder()
                .capacity(ip.getPerHour())
                .refillGreedy(ip.getPerHour(), Duration.ofHours(1))
                .build();

        return BucketConfiguration.builder()
                .addLimit(perMinute)
                .addLimit(perHour)
                .build();
    }
}
