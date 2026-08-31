package com.era.ratelimitpoc.model;

public record CombinedDecision(
        boolean allowed,
        RateLimitDecision ip,
        RateLimitDecision qr,
        String message) {
}
