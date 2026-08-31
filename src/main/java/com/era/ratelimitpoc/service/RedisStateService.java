package com.era.ratelimitpoc.service;

import java.util.Comparator;
import java.util.List;

import com.era.ratelimitpoc.model.RedisKeyState;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.api.sync.RedisCommands;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

@Service
public class RedisStateService {

    private final RedisCommands<String, String> redis;

    public RedisStateService(
            @Qualifier("stringRedisConnection")
            StatefulRedisConnection<String, String> connection) {

        this.redis = connection.sync();
    }

    public List<RedisKeyState> listPocKeys() {
        return redis.keys("poc:*").stream()
                .sorted(Comparator.naturalOrder())
                .map(this::describe)
                .toList();
    }

    private RedisKeyState describe(String key) {
        String type = redis.type(key);
        Long entryCount = "zset".equals(type) ? redis.zcard(key) : null;
        Long serializedBytes = "string".equals(type) ? redis.strlen(key) : null;

        return new RedisKeyState(
                key,
                type,
                redis.pttl(key),
                entryCount,
                serializedBytes);
    }
}
