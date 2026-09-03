# Call Log Receiver

A private HTTPS receiver for minimized Call Log Companion snapshots. It must listen only on an explicitly configured private address, never on a public or wildcard interface.

## Endpoints

- `GET /v1/health` — authenticated.
- `POST /v1/call-summaries` — authenticated.

The payload accepts at most 500 contacts and rejects extra fields:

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
  ]
}
```

Names, counts, and timestamps are bounded. The HTTP body limit is 1 MiB, which covers the maximum 500-contact contract. Authentication and validation errors are generic and never reflect tokens or rejected values.

## Installation and tests

```bash
cd apps/call-log-companion/receiver
uv sync --extra dev
uv run pytest -q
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

## Persistence

The receiver:

1. creates new parent directories with private permissions;
2. writes a unique temporary file in the same directory;
3. flushes and `fsync`s it;
4. applies mode `0600`;
5. uses `os.replace` and synchronizes the parent directory;
6. removes temporary files after failure.

It retains only the snapshot with the newest `generated_at`. Writers are serialized with a file lock, so a late stale upload cannot replace a newer snapshot.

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
