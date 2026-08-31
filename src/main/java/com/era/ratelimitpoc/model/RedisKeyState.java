package com.era.ratelimitpoc.model;

public record RedisKeyState(
        String key,
        String type,
        long ttlMilliseconds,
        Long entryCount,
        Long serializedBytes) {
}
