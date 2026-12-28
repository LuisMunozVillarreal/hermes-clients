# Hermes Clients receiver

The receiver stores calls and SMS in a private SQLite archive over HTTPS. Use separate databases and bearer tokens for sandbox and production.

## Installation and tests

```bash
cd receiver
uv sync --frozen --extra dev
uv run pytest -q
```

Tests use temporary databases and require 100% coverage.

## Runtime

Set `CALL_LOG_INGEST_TOKEN` through the service environment only. Use a random bearer token of 32 to 4096 characters. There is no token flag.

```bash
export BRIDGE_ARCHIVE_PATH='<private-runtime-dir>/archive.sqlite'
export BRIDGE_ENVIRONMENT='production'
export CALL_LOG_INGEST_BIND='<private-address>'
export CALL_LOG_INGEST_TLS_CERT='<private-runtime-dir>/server.crt'
export CALL_LOG_INGEST_TLS_KEY='<private-runtime-dir>/server.key'
uv run call-log-receiver --port 8443
```

Supply the database path with `--archive` or `BRIDGE_ARCHIVE_PATH`. The flags `--archive`, `--environment`, `--bind`, `--cert` and `--key` override their environment values. The environment defaults to `production`. The only other choice is `sandbox`. The receiver refuses to open an archive under a different environment.

Bind to a literal RFC 1918 IPv4 or unique local IPv6 address on the intended private interface. The port must be between 1 and 65535. Both TLS files must be regular files. Restrict the key to its owner, for example with mode `0600`. Use a private database directory. The receiver creates the database with mode `0600`.

## Archive API

Send `Authorization: Bearer <token>` and `X-Bridge-Environment: production` or `X-Bridge-Environment: sandbox` on every request. The receiver checks the bearer token before reading the body. The body limit is 16 MiB. Send JSON for both POST requests.

- `GET /archive` returns `archive_id`, `environment` and `max_batch` (128). It also returns two optional fields from the same snapshot. If either is absent or the summary does not match, reconcile normally.
  - `records_digest` is the lowercase SHA-256 hex digest of all records, including ambiguous ones. Sort by `source_id` using SQLite `BINARY` order. For each row, append the UTF-8 bytes of `source_id`, a tab, `revision` and a line feed, including after the last row. An empty archive hashes zero bytes.
  - `ambiguous_count` counts records flagged as ambiguous. The flag itself is not part of the digest.
- `POST /reconcile` takes `archive_id` and a `records` list of `source_id` and `revision` pairs. Each result reports the stored revision or `null`, whether it matches (`present`), and whether the identity is ambiguous.
- `POST /batches` takes `archive_id`, a unique `batch_id` and a `records` list. Each record includes `source_id`, `revision`, `expected_revision` and `content`. Use the stored revision from reconciliation as `expected_revision`, or `null` for a new record. `content` is a JSON string containing a call or SMS record. `revision` is the lowercase SHA-256 hex digest of its exact UTF-8 bytes.

Both lists accept at most 128 entries. A batch cannot repeat a source ID. The receiver validates the records and commits them with their receipt in one transaction. Retry the same batch with the same ID to retrieve its receipt. A changed archive, conflicting revision or reused batch ID with different data returns `409`. Recheck the archive and reconcile before submitting changes under a new batch ID.

The archive keeps the latest accepted content for each source ID. Omitting records does not delete them. Similar records with different IDs remain separate and can be marked `ambiguous`.
