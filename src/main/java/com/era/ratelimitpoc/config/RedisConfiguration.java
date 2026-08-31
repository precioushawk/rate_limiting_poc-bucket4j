package com.era.ratelimitpoc.config;

import java.time.Duration;

import io.github.bucket4j.distributed.ExpirationAfterWriteStrategy;
import io.github.bucket4j.redis.lettuce.Bucket4jLettuce;
import io.github.bucket4j.redis.lettuce.cas.LettuceBasedProxyManager;
import io.lettuce.core.RedisClient;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.codec.ByteArrayCodec;
import io.lettuce.core.codec.RedisCodec;
import io.lettuce.core.codec.StringCodec;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class RedisConfiguration {

    @Bean(destroyMethod = "shutdown")
    RedisClient redisClient(PocProperties properties) {
        return RedisClient.create(properties.getRedis().getUri());
    }

    @Bean(destroyMethod = "close")
    @Qualifier("stringRedisConnection")
    StatefulRedisConnection<String, String> stringRedisConnection(RedisClient redisClient) {
        return redisClient.connect(StringCodec.UTF8);
    }

    @Bean(destroyMethod = "close")
    @Qualifier("bucketRedisConnection")
    StatefulRedisConnection<String, byte[]> bucketRedisConnection(RedisClient redisClient) {
        return redisClient.connect(RedisCodec.of(StringCodec.UTF8, ByteArrayCodec.INSTANCE));
    }

    @Bean
    LettuceBasedProxyManager<String> bucketProxyManager(
            @Qualifier("bucketRedisConnection")
            StatefulRedisConnection<String, byte[]> connection) {

        return Bucket4jLettuce.casBasedBuilder(connection)
                .expirationAfterWrite(
                        ExpirationAfterWriteStrategy.basedOnTimeForRefillingBucketUpToMax(
                                Duration.ofMinutes(5)))
                .build();
    }
}
