# Hermes Bridge Receiver

A private HTTPS receiver for minimized Hermes Bridge phone-data snapshots and optional voice notes. It must listen only on an explicitly configured private address, never on a public or wildcard interface.

## Endpoints

- `GET /v1/health` — authenticated.
- `POST /v1/phone-data` — authenticated, accepts the unified calls + SMS payload.
- `POST /v1/call-summaries` — authenticated, retained for older call-only clients; an absent `messages` field preserves the last stored messages.

The unified payload accepts at most 500 contacts and 500 SMS messages and rejects extra fields:

```json
{
  "generated_at": "2026-01-01T00:00:00Z",
  "contacts": [
    {
      "contact": "Name",
      "last_call_at": "2026-01-01T00:00:00Z",
      "last_direction": "outgoing",
      "call_count": 3
    }
  ],
  "messages": [
    {
      "address": "+15551234",
      "body": "hello",
      "timestamp": "2026-01-01T00:00:00Z",
      "direction": "incoming",
      "read": true
    }
  ]
}
```

SMS validation is strict: `address` is trimmed and bounded to 1–320 characters, `body` is bounded to 4000 characters (blank allowed), `timestamp` must be a timezone-aware ISO-8601 string between 2000 and the snapshot generation time (plus a small clock-skew allowance), `direction` is one of `incoming`/`outgoing`/`other`, and `read` must be a real boolean. Message timestamps may not postdate `generated_at`.

The snapshot body limit is 16 MiB, derived from the worst-case valid unified payload: 500 contacts plus 500 messages of 4000-character bodies and 320-character addresses, each character up to 4 UTF-8 bytes (≈9.2 MiB before JSON structure), with a comfortable margin. Authentication and validation errors are generic and never reflect tokens, addresses, bodies, or other rejected values.

## Optional voice notes

Leave all three variables unset to keep the route disabled (404). To enable it,
supply all three through the service environment, in addition to the usual
receiver settings below:

- `VOICE_NOTE_TOKEN` authenticates the phone to this receiver.
- `VOICE_NOTE_PLUGIN_TOKEN` authenticates the receiver to the Hermes gateway
  plugin. Share it only with that plugin, never with the phone.
- `VOICE_NOTE_PLUGIN_PORT` is the plugin's loopback TCP port, an ASCII decimal
  integer from 1 to 65535 without leading zeros. No host or URL is configurable.

Generate each secret independently using at least 32 random bytes, for example
with Python's `secrets.token_urlsafe(32)`. The receiver refuses to start if a
setting is missing or empty, either token fails the existing 32 to 4096 character
bearer format, either repeats `CALL_LOG_INGEST_TOKEN`, the two match each other,
or the port is invalid. Voice credentials do not authorize health or archive calls.

Send `POST /v1/voice-notes/{id}` over the private HTTPS connection. Use a
canonical lowercase hyphenated UUID, one `Authorization: Bearer <VOICE_NOTE_TOKEN>`
header and `Content-Type: audio/mp4`. Send the raw AAC `.m4a` bytes, not JSON,
base64, multipart or compressed HTTP content. The receiver checks the media
header and counts bytes as they arrive, even without `Content-Length`. It
rejects empty uploads and anything over 8 MiB. It does not decode or transcode
the recording.

The receiver buffers the bounded upload in memory, then posts the same bytes
and media type to `http://127.0.0.1:PORT/v1/voice-notes/{id}` using the plugin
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

## Installation and tests

```bash
cd apps/hermes-bridge/receiver
uv sync --frozen --extra dev
uv run --frozen pytest -q
```

The suite enforces 100% coverage.

## Runtime

The token is accepted only through the environment, never as a process argument:

```bash
export CALL_LOG_INGEST_TOKEN='<random-token-of-at-least-32-characters>'
export CALL_LOG_INGEST_OUTPUT='<private-runtime-dir>/call-log-latest.json'
export CALL_LOG_INGEST_BIND='<private-address>'
export CALL_LOG_INGEST_TLS_CERT='<private-runtime-dir>/server.crt'
export CALL_LOG_INGEST_TLS_KEY='<private-runtime-dir>/server.key'
uv run call-log-receiver --port 8443
```

`--bind`, `--output`, `--cert`, and `--key` can replace their corresponding non-secret environment values. The token deliberately has no command-line flag. Bind must be a private literal IPv4/IPv6 address and cannot be wildcard, loopback, link-local, hostname, or public. The operator must verify that the chosen address belongs to the intended private interface. The TLS key must be a regular file with no group/other permissions (`0600`). Invalid ports, incomplete configuration, and missing TLS are rejected.

## Snapshot persistence

For phone-data snapshots only, the receiver:

1. creates new parent directories with private permissions;
2. writes a unique temporary file in the same directory;
3. flushes and `fsync`s it;
4. applies mode `0600`;
5. uses `os.replace` and synchronizes the parent directory;
6. removes temporary files after failure.

It retains only the snapshot with the newest `generated_at`. Writers are serialized with a file lock, so a late stale upload cannot replace a newer snapshot. A category the client omits (because its permission is not granted) is carried forward from the previous snapshot, so a call-only or SMS-only upload cannot wipe the other category's stored data.

## Hermes integration

Hermes reads the local file without write access, for example from an authorized scheduled job or local tool:

```python
from json import load
from pathlib import Path

snapshot = Path("<private-runtime-dir>/call-log-latest.json")
with snapshot.open("r", encoding="utf-8") as handle:
    payload = load(handle)
```

The receiver is the only writer. The design does not require Hermes core changes or exposure of the general Hermes gateway.
