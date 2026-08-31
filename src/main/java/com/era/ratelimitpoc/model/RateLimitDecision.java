package com.era.ratelimitpoc.model;

public record RateLimitDecision(
        boolean allowed,
        String limiter,
        String subject,
        long remaining,
        long retryAfterSeconds,
        String message) {

    public static RateLimitDecision allowed(
            String limiter,
            String subject,
            long remaining) {

        return new RateLimitDecision(
                true,
                limiter,
                subject,
                remaining,
                0,
                "Request allowed");
    }

    public static RateLimitDecision rejected(
            String limiter,
            String subject,
            long remaining,
            long retryAfterSeconds) {

        return new RateLimitDecision(
                false,
                limiter,
                subject,
                remaining,
                retryAfterSeconds,
                "Rate limit exceeded");
    }
}
