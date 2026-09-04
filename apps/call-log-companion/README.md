# Call Log Companion

A private system composed of an Android application and an authenticated HTTPS receiver. The app keeps the local MVP summary and can send a minimized snapshot to the receiver through the home network or an existing tunnel in the official WireGuard app.

## Data

The local summary keeps `CallLog.Calls.CACHED_NAME`, the latest call time and direction, call count, and total duration. The remote payload is limited to 500 named contacts and contains only:

- `contact`
- `last_call_at`
- `last_direction`
- `call_count`

It never uploads phone numbers, durations, unnamed calls, recordings, raw call rows, or the full address book. It does not request `READ_CONTACTS`.

## Android interface

The Material 3 interface separates the app into three destinations:

- **Overview**: live sync status, hourly schedule, **Sync now**, and **Cancel sync**, which becomes enabled while manual work is active.
- **Synced**: the exact minimized payload from the latest upload acknowledged by the receiver, plus a separate preview of what the next upload would contain.
- **Settings**: receiver, WireGuard, token, permission, connection-test, and privacy controls. Save and connection-test outcomes appear inline here; **Cancel sync** is intentionally omitted from this destination.

**About** in the top app bar displays the installed version name and build number. The latest successful payload is encrypted at rest with Android Keystore, excluded from backups, and shown only inside the screenshot-protected application.

## Network selection and WireGuard

1. Install and configure the official `com.wireguard.android` application first.
2. Verify the tunnel manually.
3. Enable **Allow remote control** in WireGuard settings.
4. Install Call Log Companion and grant call-log and WireGuard-control permissions. The UI explains each permission separately.
5. Enter the private HTTPS receiver origin and bearer token. The exact tunnel name is optional while direct access works and is required only for WireGuard fallback.

The app first probes the private receiver over Android's current non-VPN network. If the receiver answers, the app keeps that direct network. If it is unreachable, the app requests `SET_TUNNEL_UP`, waits for the VPN network, and stores the tunnel-name plus `networkHandle` pairing. It never needs location or Wi-Fi-name access and never sends `SET_TUNNEL_DOWN`.

HTTPS sockets and DNS are bound to the selected Android `Network`. DNS names must resolve exclusively to RFC1918 or IPv6 ULA addresses; public or mixed answers are rejected.

## Security and permissions

- `READ_CALL_LOG`: generate the local summary.
- `CONTROL_TUNNELS`: request the official WireGuard app to activate the configured tunnel when direct receiver access fails.
- `INTERNET` and `ACCESS_NETWORK_STATE`: authenticated HTTPS and network constraints.
- `WAKE_LOCK` and `RECEIVE_BOOT_COMPLETED`: reliable periodic WorkManager execution.
- No `READ_CONTACTS`.
- The bearer token and latest successful upload receipt are encrypted with a non-exportable Android Keystore AES-GCM key and a fresh IV per write.
- The UI never displays the stored token again; the token field hint explicitly reports when a token is stored and explains that entering another one replaces it.
- Application backup and device-transfer backup are disabled.

Hourly synchronization uses unique periodic work and is scheduled only with valid configuration and call-log access. Every worker invocation checks the prerequisites again. Manual sync exposes each network, WireGuard, read, and upload stage, reports specific WireGuard failures, and keeps its cancel action discoverable throughout the app.

## HTTPS contract

The origin must be HTTPS without a path, trailing slash, credentials, query, or fragment. Fixed endpoints:

- `GET /v1/health`
- `POST /v1/call-summaries`

Both require the same revocable bearer token.

## Android development

```bash
cd apps/call-log-companion
make test
make lint
make build
```

The debug APK is written to `app/build/outputs/apk/debug/app-debug.apk`.

## Receiver

```bash
cd apps/call-log-companion/receiver
uv sync --extra dev
uv run pytest -q
```

Start it with runtime-only values that are never committed:

```bash
export CALL_LOG_INGEST_TOKEN='<random-token-of-at-least-32-characters>'
export CALL_LOG_INGEST_OUTPUT='<private-runtime-dir>/call-log-latest.json'
export CALL_LOG_INGEST_BIND='<wireguard-address>'
export CALL_LOG_INGEST_TLS_CERT='<private-runtime-dir>/server.crt'
export CALL_LOG_INGEST_TLS_KEY='<private-runtime-dir>/server.key'
uv run call-log-receiver --port 8443
```

The receiver rejects wildcard/public binds, requires TLS, and atomically writes a mode-`0600` latest snapshot. See `receiver/README.md`.
