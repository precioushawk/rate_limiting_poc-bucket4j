package com.era.ratelimitpoc.config;

import java.time.Duration;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties(prefix = "poc")
public class PocProperties {

    @Valid
    private Redis redis = new Redis();

    @Valid
    private RateLimit rateLimit = new RateLimit();

    public Redis getRedis() {
        return redis;
    }

    public void setRedis(Redis redis) {
        this.redis = redis;
    }

    public RateLimit getRateLimit() {
        return rateLimit;
    }

    public void setRateLimit(RateLimit rateLimit) {
        this.rateLimit = rateLimit;
    }

    public static class Redis {

        @NotBlank
        private String uri = "redis://localhost:6379/0";

        public String getUri() {
            return uri;
        }

        public void setUri(String uri) {
            this.uri = uri;
        }
    }

    public static class RateLimit {

        @Valid
        private Ip ip = new Ip();

        @Valid
        private Qr qr = new Qr();

        public Ip getIp() {
            return ip;
        }

        public void setIp(Ip ip) {
            this.ip = ip;
        }

        public Qr getQr() {
            return qr;
        }

        public void setQr(Qr qr) {
            this.qr = qr;
        }
    }

    public static class Ip {

        @Min(1)
        private int perMinute = 10;

        @Min(1)
        private int perHour = 50;

        public int getPerMinute() {
            return perMinute;
        }

        public void setPerMinute(int perMinute) {
            this.perMinute = perMinute;
        }

        public int getPerHour() {
            return perHour;
        }

        public void setPerHour(int perHour) {
            this.perHour = perHour;
        }
    }

    public static class Qr {

        @Min(1)
        private int limit = 20;

        @NotNull
        private Duration window = Duration.ofHours(24);

        @NotNull
        private Duration ttlGrace = Duration.ofMinutes(1);

        public int getLimit() {
            return limit;
        }

        public void setLimit(int limit) {
            this.limit = limit;
        }

        public Duration getWindow() {
            return window;
        }

        public void setWindow(Duration window) {
            this.window = window;
        }

        public Duration getTtlGrace() {
            return ttlGrace;
        }

        public void setTtlGrace(Duration ttlGrace) {
            this.ttlGrace = ttlGrace;
        }
    }
}
