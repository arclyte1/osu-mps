# osu! multiplayer parser

Ktor application that collects osu! stable multiplayer matches and lazer realtime rooms using osu! API v2. Both parsers share an API rate limiter and a scheduler; progress and parsing errors are stored in PostgreSQL.

The lazer parser records IDs of non-realtime rooms separately; it does not parse those rooms. See [KNOWN_ISSUES.md](KNOWN_ISSUES.md) for known limitations.

## Setup

Create a `.env` file in the project root with PostgreSQL credentials (`POSTGRES_DB`, `POSTGRES_USER`, `POSTGRES_PASSWORD`), osu! API credentials (`OSU_CLIENT_ID`, `OSU_CLIENT_SECRET`), and the starting IDs (`START_MATCH_ID`, `START_ROOM_ID`). The starting IDs are used only when there is no saved scan position or existing data. The optional `OSU_API_RATE_LIMIT` defaults to 60 requests per minute.

## Multiple API endpoints

To use multiple outgoing connections, copy `osu-api-endpoints.example.json` to `osu-api-endpoints.json` and configure each endpoint's base URL, rate limit in requests per minute, and the names of environment variables containing its client ID and secret. Set those variables in `.env`, and set `OSU_API_ENDPOINTS_CONFIG` to the path of the JSON file. If this variable is absent, the application uses the existing direct connection and `OSU_API_RATE_LIMIT`.

For Docker Compose, mount the configuration file read-only and use its container path. For example, add a local `compose.override.yaml`:

```yaml
services:
  backend:
    environment:
      OSU_API_ENDPOINTS_CONFIG: /app/config/osu-api-endpoints.json
    volumes:
      - ./osu-api-endpoints.json:/app/config/osu-api-endpoints.json:ro
```

The configured base URL must forward both `/oauth/token` and `/api/v2/...` to osu!, preserving API response status codes and bodies. OAuth and API requests use the same endpoint, credentials, and per-endpoint limiter. Requests are distributed in proportion to the configured limits; the scheduler uses their sum. Each limit assumes an independent outbound IP and client quota: endpoints sharing an IP or credentials may share an upstream limit and must be configured accordingly. Credentials and traffic need HTTPS on untrusted networks.

Endpoint selection is based on configured limits, not health: an unavailable endpoint or an unexpected HTTP 429 is handled as a request failure and is not automatically retried through another endpoint. Configure limits conservatively and monitor parser errors.

Start the services from the project root:

```bash
docker compose up --build
```

PostgreSQL uses the custom image built from `Dockerfile.postgres`, which includes the `pguint` extension. The database depends on this image (or another PostgreSQL 16 installation with the same extension), including when restoring backups. The database data is stored in `./postgres_data`.

Logs go to standard output at INFO level by default. Set `LOG_LEVEL` to change the level; DEBUG includes per-room processing messages. API responses are retained in the parser queues when parsing fails.
