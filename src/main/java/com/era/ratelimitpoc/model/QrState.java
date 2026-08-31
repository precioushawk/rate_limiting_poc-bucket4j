package com.era.ratelimitpoc.model;

import java.time.Instant;
import java.util.List;

public record QrState(
        String subject,
        String redisKey,
        long requestCount,
        long remaining,
        long ttlMilliseconds,
        List<Instant> timestamps) {
}
