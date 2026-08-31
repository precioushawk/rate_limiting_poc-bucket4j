package com.era.ratelimitpoc.model;

public record IpState(
        String subject,
        String redisKey,
        long availableTokens) {
}
