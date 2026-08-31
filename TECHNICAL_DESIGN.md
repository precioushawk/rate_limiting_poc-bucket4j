# Technical design: Redis-persisted rate limiting POC

## 1. Purpose and scope

This POC moves authoritative rate-limit state out of the application process and into Redis. Its goals are:

- preserve limiter state when the Spring Boot application restarts;
- enforce limits consistently across multiple application instances;
- avoid using the business database for rate-limit bookkeeping;
- demonstrate both token-bucket and exact rolling-window behavior;
- expose simple HTTP and diagnostic APIs that can later support a small UI.

The POC implements two different policies because they have different semantics:

| Policy | Algorithm | Default | Redis representation |
| --- | --- | --- | --- |
| IP/client | Bucket4j token bucket | 10/minute and 50/hour | Bucket4j binary value stored as a Redis string |
| QR/statement | Exact sliding event log | 20 accepted scans in the preceding 24 hours | Redis sorted set containing accepted request timestamps |

This is a standalone project. It does not depend on the parent application's source code or root Compose stack.

## 2. Technology stack

- Java 21
- Spring Boot 3.5.3
- Bucket4j 8.14.0
- Lettuce Redis client
- Redis 7.4
- Maven
- Docker and Docker Compose

The application image is built with Maven in a multi-stage Docker build. The runtime image contains only the Java runtime and packaged application. A local JDK or Maven installation is not required.

## 3. Component architecture

```mermaid
flowchart LR
    Client[API client or future UI] --> Controller[RateLimitController]

    Controller --> IP[IpRateLimitService]
    Controller --> QR[QrSlidingWindowService]
    Controller --> State[RedisStateService]

    IP --> B4J[Bucket4j Redis proxy]
    B4J --> RS[(Redis string)]

    QR --> Lua[Atomic Redis Lua script]
    Lua --> RZ[(Redis sorted set)]

    State --> RS
    State --> RZ

    RS --> AOF[Redis AOF]
    RZ --> AOF
    AOF --> Volume[(Docker named volume)]
```

The Spring Boot process holds Redis connections and stateless service objects, but it does not hold authoritative counters or QR timestamp histories. A request handled by any application instance reads and modifies the same Redis state.

## 4. Project structure

```text
rate-limit-poc/
├── Dockerfile
├── docker-compose.yml
├── pom.xml
├── README.md
├── TECHNICAL_DESIGN.md
└── src/main/
    ├── java/com/era/ratelimitpoc/
    │   ├── RateLimitPocApplication.java
    │   ├── config/
    │   │   ├── PocProperties.java
    │   │   └── RedisConfiguration.java
    │   ├── controller/RateLimitController.java
    │   ├── model/
    │   └── service/
    │       ├── IpRateLimitService.java
    │       ├── KeyHasher.java
    │       ├── QrSlidingWindowService.java
    │       └── RedisStateService.java
    └── resources/application.yml
```

## 5. Redis connectivity and storage

`RedisConfiguration` creates one Lettuce `RedisClient` and two connections:

- a UTF-8 string connection for QR sorted sets, Lua execution, and diagnostics;
- a string-key/binary-value connection for Bucket4j's serialized state.

Bucket4j uses a compare-and-swap Redis proxy manager. Concurrent updates therefore operate on the shared remote bucket rather than on per-process copies.

Redis is available only on the internal Compose network. It is not published on a host port. The application connects through:

```text
redis://redis:6379/0
```

All generated keys use a SHA-256 hash of the normalized subject instead of placing the raw IP, client ID, or QR ID in the Redis key:

```text
poc:bucket4j:ip:<sha256(subject)>
poc:sliding-window:qr:<sha256(qrId)>
```

Hashing reduces accidental identifier disclosure during key inspection. It is not a replacement for Redis access control or encryption.

## 6. IP/client limiter

### 6.1 Bucket configuration

Each subject receives one logical Bucket4j bucket containing two bandwidth constraints:

1. capacity 10, greedily refilled with 10 tokens per minute;
2. capacity 50, greedily refilled with 50 tokens per hour.

A request must have a token available under both constraints. Bucket4j consumes one token atomically when allowed. If either constraint has no token available, the request is rejected.

Greedy refill adds fractional progress continuously over the configured duration. For example, the minute bandwidth effectively earns one token every six seconds, up to its capacity. This is token-bucket behavior, not an exact log of requests from the preceding minute or hour.

### 6.2 Request result

`tryConsumeAndReturnRemaining(1)` returns a `ConsumptionProbe` containing:

- whether the token was consumed;
- remaining available tokens;
- nanoseconds until a token is available when rejected.

The controller converts the wait duration to a rounded-up `Retry-After` value in seconds and responds with HTTP `429` when rejected.

### 6.3 Redis lifecycle

Bucket4j serializes bucket configuration and refill state into a Redis string. The configured expiration strategy keeps the key long enough for an inactive bucket to refill to maximum, plus five minutes. Once the bucket is full and inactive, retaining its Redis key no longer changes rate-limit behavior, so automatic expiration prevents permanent accumulation.

## 7. Exact QR rolling-window limiter

### 7.1 Why Bucket4j is not used for this rule

A token bucket controls average rate and bursts by restoring tokens. It does not retain one timestamp per accepted event. The QR requirement is an exact count over the interval immediately preceding each request, without a fixed daily reset boundary. That requires event history, so the QR service uses a Redis sorted set.

For a request at time `now`, the active interval is:

```text
(now - window, now]
```

With the defaults, at most 20 accepted events may exist within that exact 24-hour interval.

### 7.2 Sorted-set representation

Each accepted QR scan becomes one sorted-set member:

| Field | Value |
| --- | --- |
| Key | `poc:sliding-window:qr:<hashed QR ID>` |
| Score | Redis server timestamp in epoch milliseconds |
| Member | Random UUID unique to that accepted request |

The UUID prevents two requests arriving in the same millisecond from replacing one another, because Redis sorted-set members must be unique.

### 7.3 Atomic Lua operation

One Lua script performs the complete decision inside Redis:

```text
1. Read Redis server time.
2. Calculate cutoff = now - window.
3. Remove members with scores at or before the cutoff.
4. Count the remaining members.
5. If count >= limit:
   a. Read the oldest active timestamp.
   b. Calculate when that timestamp leaves the window.
   c. Reject without adding an event.
6. Otherwise:
   a. Add a UUID member with score = now.
   b. Set the key TTL to window + grace period.
   c. Return the remaining capacity.
```

Lua execution is atomic in Redis. Two concurrent requests cannot both observe the same count and exceed the limit. Redis server time avoids clock disagreements between application containers.

Rejected requests are not recorded. Therefore, one QR key contains at most `QR_LIMIT` active members. The main operation is approximately `O(log N + M)`, where `N` is the small active set and `M` is the number of expired entries removed during the request.

### 7.4 TTL and cleanup

Every accepted scan sets the key TTL to:

```text
QR_WINDOW + QR_TTL_GRACE
```

The default is 24 hours plus one minute. Once no accepted timestamps can remain relevant, Redis deletes the entire key automatically. Expired members are also removed lazily by the next limiter check.

The diagnostic state endpoint filters old timestamps when displaying state, but the Lua script is the authoritative mutation and enforcement path.

## 8. HTTP request flows

### 8.1 Independent limit checks

- `POST /api/limits/ip` checks and consumes an IP/client token.
- `POST /api/limits/qr?qrId=...` checks the QR window and records the scan when allowed.

These endpoints make it possible to test each algorithm independently.

### 8.2 Combined verification

`POST /api/verify?qrId=...` executes the policies in this order:

```mermaid
flowchart TD
    Start[Verification request] --> IPCheck[Consume/check IP token]
    IPCheck --> IPDecision{IP allowed?}
    IPDecision -->|No| IP429[Return 429: IP limiter]
    IPDecision -->|Yes| QRCheck[Check/record QR event]
    QRDecision{QR allowed?}
    QRCheck --> QRDecision
    QRDecision -->|No| QR429[Return 429: QR limiter]
    QRDecision -->|Yes| OK[Return 200]
```

The effective code path is IP first, then QR. Consequently, an IP token is consumed even when the QR limiter subsequently rejects the request. This ordering protects the QR/verification path from repeated calls, but it should be confirmed as the desired production policy.

### 8.3 Subject identification

For testing, the IP limiter accepts `X-Client-Id`. If the header is absent, the servlet request's remote address is used.

`X-Client-Id` is intentionally a POC convenience and is spoofable. A production deployment should derive the subject from a trusted gateway, authenticated principal, or correctly configured proxy address handling.

### 8.4 Responses

Allowed requests return HTTP `200`. Rejected requests return:

- HTTP `429 Too Many Requests`;
- a `Retry-After` response header in seconds;
- a JSON body containing the limiter, subject, remaining capacity, and retry delay.

The combined response identifies which limiter rejected the request.

## 9. Diagnostic APIs

The POC includes read-only endpoints intended for demonstrations and the future UI:

| Endpoint | Information |
| --- | --- |
| `GET /api/state/ip` | Subject, Redis key, and currently available Bucket4j tokens |
| `GET /api/state/qr?qrId=...` | Redis key, active count, remaining capacity, TTL, and timestamps |
| `GET /api/state/redis` | POC key names, Redis types, TTLs, sorted-set counts, and binary sizes |

`RedisStateService` currently uses Redis `KEYS` for a compact POC diagnostic. `KEYS` is blocking and should not be used against a large production keyspace. A production diagnostic implementation should use `SCAN`, apply authorization, and normally avoid exposing timestamp history.

## 10. Persistence behavior

Redis is started with:

```text
appendonly yes
appendfsync everysec
maxmemory-policy noeviction
```

The `/data` directory is mounted to the Compose named volume `rate_limit_redis_data`.

| Event | Expected result |
| --- | --- |
| Application restart | State remains in the running Redis instance |
| Application replacement or scaling | All instances use the same Redis state |
| Redis container recreation | AOF is loaded from the named volume |
| `docker compose down` followed by `up` | Named volume and state remain |
| `redis-cli FLUSHDB` | Database 0 is cleared and the deletion is persisted |
| `docker compose down -v` | Named volume and all POC state are permanently deleted |

With `appendfsync everysec`, Redis generally offers a balance between performance and durability, but an abrupt host failure can theoretically lose roughly the most recent second of writes. This is stronger than process memory but is not zero-data-loss persistence.

## 11. Configuration

Spring binds environment variables through `PocProperties`:

| Environment variable | Default | Use |
| --- | --- | --- |
| `REDIS_URI` | `redis://redis:6379/0` | Redis endpoint and database |
| `IP_LIMIT_PER_MINUTE` | `10` | Minute token-bucket capacity/refill |
| `IP_LIMIT_PER_HOUR` | `50` | Hour token-bucket capacity/refill |
| `QR_LIMIT` | `20` | Accepted events allowed in the exact QR window |
| `QR_WINDOW` | `PT24H` | ISO-8601 QR window duration |
| `QR_TTL_GRACE` | `PT1M` | Additional QR key lifetime |

For example, an exact 20-per-hour QR policy can use `QR_LIMIT=20` and `QR_WINDOW=PT1H`.

Changing a policy while old Redis state exists should be treated as a migration decision. For this POC, clear Redis after a material configuration change to guarantee a clean test.

## 12. Concurrency and multi-instance behavior

- Bucket4j performs distributed compare-and-swap operations against Redis.
- The QR decision is a single-key atomic Lua execution.
- All app instances use Redis as the source of truth.
- QR time comes from Redis rather than individual application hosts.
- Hashed key generation is deterministic, so the same subject maps to the same key on every instance.

The current Lettuce configuration targets standalone Redis. Redis Cluster, Sentinel, or a managed HA service would require the corresponding client and deployment configuration, plus failure-mode testing.

## 13. Failure behavior

The POC does not silently bypass rate limiting when Redis is unavailable. Since both algorithms require Redis to make a decision, a Redis connectivity failure causes the request to fail as a server error.

Before production use, define and implement one explicit policy:

- fail closed: reject or return `503` while the limiter is unavailable;
- fail open: allow the business request, accepting temporary abuse risk;
- degraded local fallback: use a temporary local limiter, accepting cross-instance inconsistency.

For statement access, fail closed or a controlled `503` is normally the safer security posture, but the final choice depends on availability and business requirements.

## 14. Security and production hardening

The Compose stack is intentionally small and is not production-ready. Production work should include:

- Redis authentication and TLS;
- network policies that permit Redis access only from authorized application instances;
- secrets supplied by a secret manager rather than source-controlled Compose values;
- trusted client identity and proxy-header configuration;
- authorization or removal of all diagnostic endpoints;
- metrics for allowed/rejected requests, Redis latency, errors, and key counts;
- structured audit logs without raw sensitive identifiers;
- Redis HA, backup, capacity, and recovery planning;
- load, concurrency, restart, and outage tests;
- a deliberate response strategy for Redis unavailability.

`noeviction` prevents Redis from silently evicting limiter keys under memory pressure, but writes will fail when the configured memory limit is reached. Capacity alerts are therefore required in production.

## 15. Future UI integration

A simple UI can use the existing API without changing the limiter implementation:

1. accept a test client ID and QR ID;
2. call an independent limiter endpoint or the combined verification endpoint when a button is clicked;
3. display HTTP status, remaining capacity, and `Retry-After`;
4. refresh the state endpoints to show timestamps, TTL, and Redis key summaries;
5. visually distinguish allowed requests from `429` responses.

The diagnostic endpoints should remain restricted to development/test environments. A production customer-facing UI should receive only the minimum status information required for the user experience.

## 16. Verification matrix

| Test | Expected observation |
| --- | --- |
| Send 21 rapid requests for a new QR ID | First 20 return `200`; request 21 returns `429` |
| Inspect QR state | Count is 20 and 20 timestamps are present |
| Restart only the application | QR state remains; the next scan is still rejected |
| Send 11 rapid requests for a new client ID | First 10 return `200`; request 11 returns `429` |
| Inspect Redis summary | QR key is a `zset`; Bucket4j key is a binary `string` |
| Recreate Redis container without deleting the volume | State reloads from AOF |
| Run `FLUSHDB` | `DBSIZE` becomes 0; the next request starts fresh |
| Run `docker compose down -v` | Containers and persisted limiter data are deleted |

Commands for running these checks are maintained in [README.md](README.md).
