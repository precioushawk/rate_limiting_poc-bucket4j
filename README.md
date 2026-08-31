# Bucket4j + Redis rate-limit POC

This standalone POC demonstrates two Redis-persisted rate limits:

- IP/client limit: Bucket4j with 10 requests per minute and 50 per hour.
- QR limit: an exact rolling window of 20 requests in the preceding 24 hours.

The application keeps no authoritative limiter state in its process memory. Restarting the application container therefore does not reset either limit. Redis uses append-only-file (AOF) persistence on a named Docker volume, so the data also survives a normal Redis/container restart.

For implementation details and design decisions, see [TECHNICAL_DESIGN.md](TECHNICAL_DESIGN.md).

## Why the QR limiter is not a Bucket4j bucket

Bucket4j implements token-bucket refill semantics. That is suitable for the IP policy, but it is not the same as retaining the timestamps of the latest 20 scans and checking the exact preceding 24 hours. The QR implementation uses a Redis sorted set, with the timestamp as the score, and one atomic Lua script to remove expired entries, count current entries, and conditionally add the new scan. It uses Redis server time so multiple application instances agree on the clock.

## Prerequisites

- Docker Desktop, or Docker Engine with Compose
- Port `8088` available

Run all commands from this directory (`rate_limiting_poc-bucket4j`). If your installation uses the legacy standalone executable, replace `docker compose` with `docker-compose`.

## Start the POC

```bash
docker compose up --build -d
docker compose ps
```

Wait until both containers are running, then inspect the API description:

```bash
curl http://localhost:8088/
```

## Test the QR limit

Use a new QR ID for each clean test. The first 20 requests return HTTP `200`; request 21 returns HTTP `429` and includes a `Retry-After` header.

PowerShell:

```powershell
1..21 | ForEach-Object {
    curl.exe -s -o NUL -w "request=$_ status=%{http_code}`n" -X POST "http://localhost:8088/api/limits/qr?qrId=statement-001"
}
```

Bash:

```bash
for i in $(seq 1 21); do
  curl -s -o /dev/null -w "request=$i status=%{http_code}\n" -X POST \
    "http://localhost:8088/api/limits/qr?qrId=statement-001"
done
```

Expected ending:

```text
request=19 status=200
request=20 status=200
request=21 status=429
```

View the retained timestamp list and its Redis TTL:

```bash
curl "http://localhost:8088/api/state/qr?qrId=statement-001"
```

The response should contain `"requestCount":20`, `"remaining":0`, and 20 UTC timestamps. The key expires after the 24-hour window plus a small grace period when no more requests touch it.

## Prove state survives an application restart

Restart only the stateless application, leaving Redis untouched:

```bash
docker compose restart app
```

After the app is running again:

```bash
curl "http://localhost:8088/api/state/qr?qrId=statement-001"
curl -i -X POST "http://localhost:8088/api/limits/qr?qrId=statement-001"
```

The state still reports 20 entries and the new request still returns `429`. This shows that restarting the main service does not reset the QR limit.

The same check can be made for the Bucket4j state:

```bash
curl -i -X POST -H "X-Client-Id: restart-demo-client" http://localhost:8088/api/limits/ip
curl -H "X-Client-Id: restart-demo-client" http://localhost:8088/api/state/ip
docker compose restart app
curl -H "X-Client-Id: restart-demo-client" http://localhost:8088/api/state/ip
```

`availableTokens` remains reduced after the restart (it may increase slightly because this POC uses greedy refill over time).

## Inspect Redis directly

The API provides a safe summary without attempting to deserialize Bucket4j's binary value:

```bash
curl http://localhost:8088/api/state/redis
```

You should see:

- a `zset` key prefixed with `poc:sliding-window:qr:` and `entryCount: 20`;
- a `string` key prefixed with `poc:bucket4j:ip:` and a non-zero `serializedBytes` value.

You can also inspect Redis from its container:

```bash
docker compose exec redis redis-cli --scan --pattern "poc:*"
docker compose exec redis redis-cli INFO persistence
```

`aof_enabled:1` confirms AOF is enabled. Redis data is mounted in the named volume `rate_limit_redis_data`. Redis is reachable by the app on Compose's private network and is deliberately not published on a host port.

To demonstrate persistence through a full Compose stop/start, do not add `-v`:

```bash
docker compose down
docker compose up -d
curl "http://localhost:8088/api/state/qr?qrId=statement-001"
```

The state remains. In contrast, `docker compose down -v` intentionally deletes the named Redis volume and resets all POC state.

## Reset Redis and start from scratch

Both reset options below delete all rate-limit state in this POC. Run the commands from the `rate_limiting_poc-bucket4j` directory.

To clear Redis database 0 while leaving both containers running:

```bash
docker compose exec redis redis-cli FLUSHDB
docker compose exec redis redis-cli DBSIZE
```

`DBSIZE` should return `(integer) 0`. The application does not need to be restarted; the next request creates fresh Bucket4j or QR state. `FLUSHDB` is used instead of `FLUSHALL` because this POC connects to database 0 and does not need to affect any other Redis databases.

To remove the containers, named volume, and AOF data for a completely clean environment:

```bash
docker compose down -v
docker compose up --build -d
```

From the parent repository directory, specify the Compose file explicitly:

```bash
docker compose -f rate_limiting_poc-bucket4j/docker-compose.yml exec redis redis-cli FLUSHDB
```

Do not add `-v` to a normal `docker compose down` unless deleting the cached limiter state is intentional.

## API reference

| Method | Endpoint | Purpose |
| --- | --- | --- |
| `POST` | `/api/limits/ip` | Consume one Bucket4j IP/client token |
| `POST` | `/api/limits/qr?qrId=...` | Record/check one exact rolling-window QR scan |
| `POST` | `/api/verify?qrId=...` | Apply the IP limiter, then the QR limiter |
| `GET` | `/api/state/ip` | Inspect one client's Bucket4j token count |
| `GET` | `/api/state/qr?qrId=...` | Inspect a QR's count, TTL, and timestamps |
| `GET` | `/api/state/redis` | Summarize all POC Redis keys |

For reproducible API tests, send `X-Client-Id`. Without it, the application uses the network source address. `X-Client-Id` and the state endpoints are POC diagnostics and must not be exposed as trusted production interfaces.

An allowed response resembles:

```json
{
  "allowed": true,
  "limiter": "REDIS_QR_SLIDING_WINDOW",
  "subject": "statement-001",
  "remaining": 19,
  "retryAfterSeconds": 0,
  "message": "Request allowed"
}
```

A rejected response has `allowed: false`, HTTP `429`, and a positive `retryAfterSeconds` value.

## Configuration

Defaults are defined in `docker-compose.yml` and can be changed through these environment variables:

| Variable | Default | Meaning |
| --- | --- | --- |
| `IP_LIMIT_PER_MINUTE` | `10` | IP/client minute capacity and refill |
| `IP_LIMIT_PER_HOUR` | `50` | IP/client hour capacity and refill |
| `QR_LIMIT` | `20` | Maximum QR scans in the exact window |
| `QR_WINDOW` | `PT24H` | QR rolling window (ISO-8601 duration) |
| `QR_TTL_GRACE` | `PT1M` | Extra key lifetime after the window |
| `REDIS_URI` | `redis://redis:6379/0` | Redis connection URI inside Compose |

## Production notes and future UI

- Put Redis on a private network, enable authentication/TLS, and use a managed Redis or an HA topology appropriate to the availability requirement.
- Decide explicitly whether an unavailable Redis should fail closed (block verification) or fail open. This POC surfaces an unavailable limiter as a server error rather than silently bypassing it.
- Derive the QR key from a stable, non-secret statement identifier. This POC SHA-256 hashes identifiers before placing them in Redis keys.
- The read-only state endpoints provide the data a future button-based UI can display; a UI can call the same POST endpoints and refresh these state endpoints after each click.

## Stop the POC

Stop containers while retaining rate-limit state:

```bash
docker compose down
```

Delete containers and all cached rate-limit state only when a clean reset is intended:

```bash
docker compose down -v
```
