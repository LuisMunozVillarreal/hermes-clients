# Hermes Clients receiver

The receiver stores calls and SMS in a private SQLite archive over HTTPS. Use separate databases and bearer tokens for sandbox and production.

## Installation and tests

```bash
cd receiver
uv sync --frozen --extra dev
uv run --frozen pytest -q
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

## Optional voice notes

Leave all three variables unset to keep the route disabled (404). To enable it,
supply all three through the service environment, in addition to the usual
receiver settings above:

- `VOICE_NOTE_TOKEN` authenticates the phone to this receiver.
- `VOICE_NOTE_PLUGIN_TOKEN` authenticates the receiver to the Hermes gateway
  plugin. Share it only with that plugin, never with the phone.
- `VOICE_NOTE_PLUGIN_PORT` is the plugin's loopback TCP port, an ASCII decimal
  integer from 1 to 65535 without leading zeros. No host or URL is configurable.

Generate each secret independently using at least 32 random bytes, for example
with Python's `secrets.token_urlsafe(32)`. The receiver refuses to start if a
setting is missing or empty, either token fails the existing 32 to 4096 character
bearer format, either repeats `CALL_LOG_INGEST_TOKEN`, the two match each other,
or the port is invalid. Voice credentials do not authorize archive calls.

Send `POST /voice-notes/{uuid}` over the private HTTPS connection. Use a
canonical lowercase hyphenated UUID, one `Authorization: Bearer <VOICE_NOTE_TOKEN>`
header and `Content-Type: audio/mp4`. Send the raw AAC `.m4a` bytes, not JSON,
base64, multipart or compressed HTTP content. The receiver checks the media
header and counts bytes as they arrive, even without `Content-Length`. It
rejects empty uploads and anything over 8 MiB. It does not decode or transcode
the recording.

The receiver buffers the bounded upload in memory, then posts the same bytes
and media type to `http://127.0.0.1:PORT/voice-notes/{uuid}` using the plugin
bearer. It does not follow redirects, use environment proxies, save recordings,
or log credentials or payloads. The plugin owns transcription and idempotency.
The receiver waits up to 180 seconds for the plugin, including transcription.
Only a matching HTTP 200 JSON receipt of at most 4096 bytes confirms delivery:

```json
{"id":"c70a3cde-686b-46e2-839d-5c543dac5914","thread_id":"1234567890123456789"}
```

`thread_id` is a positive unsigned 64-bit decimal string. Bad credentials return
401, invalid requests 400, oversize uploads 413 and unsupported media 415.
The receiver preserves plugin statuses 400, 409, 413, 415, 422, 429 and 503
without forwarding error bodies. Other failures and invalid receipts return
502, and timeouts return 504. A timeout does not prove delivery failed. Retry
with the **same UUID and recording** so the plugin can recognize the attempt.

See [gateway setup](../gateway/README.md) for Discord permissions and retention.

## Archive API

Send `Authorization: Bearer <token>` and `X-Bridge-Environment: production` or `X-Bridge-Environment: sandbox` on every request. The receiver checks the bearer token before reading the body. The body limit is 16 MiB. Send JSON for both POST requests.

- `GET /archive` returns `archive_id`, `environment` and `max_batch` (128).
- `POST /reconcile` takes `archive_id` and a `records` list of `source_id` and `revision` pairs. Each result reports the stored revision or `null`, whether it matches (`present`), and whether the identity is ambiguous.
- `POST /batches` takes `archive_id`, a unique `batch_id` and a `records` list. Each record includes `source_id`, `revision`, `expected_revision` and `content`. Use the stored revision from reconciliation as `expected_revision`, or `null` for a new record. `content` is a JSON string containing a call or SMS record. `revision` is the lowercase SHA-256 hex digest of its exact UTF-8 bytes.

Both lists accept at most 128 entries. A batch cannot repeat a source ID. The receiver validates the records and commits them with their receipt in one transaction. Retry the same batch with the same ID to retrieve its receipt. A changed archive, conflicting revision or reused batch ID with different data returns `409`. Recheck the archive and reconcile before submitting changes under a new batch ID.

The archive keeps the latest accepted content for each source ID. Omitting records does not delete them. Similar records with different IDs remain separate and can be marked `ambiguous`.
