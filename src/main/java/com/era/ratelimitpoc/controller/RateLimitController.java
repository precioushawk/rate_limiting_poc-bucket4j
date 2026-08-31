package com.era.ratelimitpoc.controller;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.era.ratelimitpoc.config.PocProperties;
import com.era.ratelimitpoc.model.CombinedDecision;
import com.era.ratelimitpoc.model.IpState;
import com.era.ratelimitpoc.model.QrState;
import com.era.ratelimitpoc.model.RateLimitDecision;
import com.era.ratelimitpoc.model.RedisKeyState;
import com.era.ratelimitpoc.service.IpRateLimitService;
import com.era.ratelimitpoc.service.QrSlidingWindowService;
import com.era.ratelimitpoc.service.RedisStateService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
public class RateLimitController {

    private final IpRateLimitService ipRateLimitService;
    private final QrSlidingWindowService qrRateLimitService;
    private final RedisStateService redisStateService;
    private final PocProperties properties;

    public RateLimitController(
            IpRateLimitService ipRateLimitService,
            QrSlidingWindowService qrRateLimitService,
            RedisStateService redisStateService,
            PocProperties properties) {

        this.ipRateLimitService = ipRateLimitService;
        this.qrRateLimitService = qrRateLimitService;
        this.redisStateService = redisStateService;
        this.properties = properties;
    }

    @GetMapping("/")
    public Map<String, Object> index() {
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("name", "Bucket4j + Redis rate-limit POC");
        response.put("ipPolicy", Map.of(
                "perMinute", properties.getRateLimit().getIp().getPerMinute(),
                "perHour", properties.getRateLimit().getIp().getPerHour(),
                "storage", "Redis-backed Bucket4j state"));
        response.put("qrPolicy", Map.of(
                "limit", properties.getRateLimit().getQr().getLimit(),
                "window", properties.getRateLimit().getQr().getWindow().toString(),
                "storage", "Redis sorted-set timestamps"));
        response.put("endpoints", List.of(
                "POST /api/limits/ip",
                "POST /api/limits/qr?qrId=demo-qr",
                "POST /api/verify?qrId=demo-qr",
                "GET /api/state/ip",
                "GET /api/state/qr?qrId=demo-qr",
                "GET /api/state/redis"));
        return response;
    }

    @PostMapping("/api/limits/ip")
    public ResponseEntity<RateLimitDecision> checkIp(
            @RequestHeader(value = "X-Client-Id", required = false) String clientId,
            HttpServletRequest request) {

        return decisionResponse(ipRateLimitService.check(clientSubject(clientId, request)));
    }

    @PostMapping("/api/limits/qr")
    public ResponseEntity<RateLimitDecision> checkQr(@RequestParam String qrId) {
        return decisionResponse(qrRateLimitService.check(requiredQrId(qrId)));
    }

    @PostMapping("/api/verify")
    public ResponseEntity<CombinedDecision> verify(
            @RequestParam String qrId,
            @RequestHeader(value = "X-Client-Id", required = false) String clientId,
            HttpServletRequest request) {

        String subject = clientSubject(clientId, request);
        String normalizedQrId = requiredQrId(qrId);

        RateLimitDecision ipDecision = ipRateLimitService.check(subject);
        if (!ipDecision.allowed()) {
            return combinedResponse(
                    new CombinedDecision(false, ipDecision, null, "Rejected by IP limiter"),
                    ipDecision.retryAfterSeconds());
        }

        RateLimitDecision qrDecision = qrRateLimitService.check(normalizedQrId);
        if (!qrDecision.allowed()) {
            return combinedResponse(
                    new CombinedDecision(false, ipDecision, qrDecision, "Rejected by QR limiter"),
                    qrDecision.retryAfterSeconds());
        }

        return ResponseEntity.ok(
                new CombinedDecision(true, ipDecision, qrDecision, "Verification request allowed"));
    }

    @GetMapping("/api/state/ip")
    public IpState ipState(
            @RequestHeader(value = "X-Client-Id", required = false) String clientId,
            HttpServletRequest request) {

        return ipRateLimitService.state(clientSubject(clientId, request));
    }

    @GetMapping("/api/state/qr")
    public QrState qrState(@RequestParam String qrId) {
        return qrRateLimitService.state(requiredQrId(qrId));
    }

    @GetMapping("/api/state/redis")
    public List<RedisKeyState> redisState() {
        return redisStateService.listPocKeys();
    }

    private ResponseEntity<RateLimitDecision> decisionResponse(RateLimitDecision decision) {
        if (decision.allowed()) {
            return ResponseEntity.ok(decision);
        }

        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                .header(HttpHeaders.RETRY_AFTER, String.valueOf(decision.retryAfterSeconds()))
                .body(decision);
    }

    private ResponseEntity<CombinedDecision> combinedResponse(
            CombinedDecision decision,
            long retryAfterSeconds) {

        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                .header(HttpHeaders.RETRY_AFTER, String.valueOf(retryAfterSeconds))
                .body(decision);
    }

    private String clientSubject(String clientId, HttpServletRequest request) {
        if (clientId != null && !clientId.isBlank()) {
            return clientId.strip();
        }
        return request.getRemoteAddr();
    }

    private String requiredQrId(String qrId) {
        if (qrId == null || qrId.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "qrId is required");
        }
        return qrId.strip();
    }
}
