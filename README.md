# osu! multiplayer parser

Ktor application that collects osu! stable multiplayer matches and lazer realtime rooms using osu! API v2. Both parsers share an API rate limiter and a scheduler; progress and parsing errors are stored in PostgreSQL.

The lazer parser records IDs of non-realtime rooms separately; it does not parse those rooms. See [KNOWN_ISSUES.md](KNOWN_ISSUES.md) for known limitations.

## Setup

Create a `.env` file in the project root with PostgreSQL credentials (`POSTGRES_DB`, `POSTGRES_USER`, `POSTGRES_PASSWORD`), osu! API credentials (`OSU_CLIENT_ID`, `OSU_CLIENT_SECRET`), and the starting IDs (`START_MATCH_ID`, `START_ROOM_ID`). The starting IDs are used only when there is no saved scan position or existing data. The optional `OSU_API_RATE_LIMIT` defaults to 60 requests per minute.

Start the services from the project root:

```bash
docker compose up --build
```

PostgreSQL uses the custom image built from `Dockerfile.postgres`, which includes the `pguint` extension. The database depends on this image (or another PostgreSQL 16 installation with the same extension), including when restoring backups. The database data is stored in `./postgres_data`.

Logs go to standard output at INFO level by default. Set `LOG_LEVEL` to change the level; DEBUG includes per-room processing messages. API responses are retained in the parser queues when parsing fails.
