# Hermes Bridge

A private system composed of an Android application and an authenticated HTTPS receiver. The app keeps a local preview and can send a minimized snapshot of calls and SMS to the receiver through the home network or an existing tunnel in the official WireGuard app.

The Android application ID, namespace, and Kotlin package are **`com.lm3labs.hermesbridge`**. This is a separate Android app identity rather than an in-place upgrade of Call Log Companion, so existing encrypted receiver configuration and scheduled work are not migrated; configure Hermes Bridge again after installation.

## Data

The payload is bounded to 500 named call summaries and 500 SMS messages (newest first).

Calls remain minimized — each contact summary contains only:

- `contact`
- `last_call_at`
- `last_direction`
- `call_count`

It never uploads phone numbers, durations, unnamed calls, recordings, raw call rows, or the full address book. It does not request `READ_CONTACTS`.

SMS messages are read through `Telephony.Sms` and each message contains:

- `address` (sender/recipient, trimmed, up to 320 characters)
- `body` (full text, up to 4000 characters)
- `timestamp`
- `direction` (`incoming`, `outgoing`, `other`)
- `read` (boolean)

It does not read MMS or the address book, and it does not request `READ_CONTACTS`.

## Android interface

The Material 3 interface separates the app into three destinations:

- **Overview**: live sync status, hourly schedule, **Sync now**, and **Cancel sync**, which becomes enabled while manual work is active.
- **Synced**: the exact payload this device last uploaded and the receiver acknowledged, including SMS messages, plus a separate preview of what the next upload would contain. It reflects this device's data at upload time; data the receiver carried forward from an earlier sync (because a permission was later revoked) is not re-shown here.
- **Settings**: receiver, WireGuard, token, permission, connection-test, and privacy controls. Call log and SMS access are requested as **separate** permissions; each has its own button and rationale. Save and connection-test outcomes appear inline here; **Cancel sync** is intentionally omitted from this destination.

**About** in the top app bar displays the installed version name and build number and discloses exactly what is uploaded. The latest successful payload is encrypted at rest with Android Keystore, excluded from backups, and shown only inside the screenshot-protected application.

## Network selection and WireGuard

1. Install and configure the official `com.wireguard.android` application first.
2. Verify the tunnel manually.
3. Enable **Allow remote control** in WireGuard settings.
4. Install Hermes Bridge and grant call-log and/or SMS access plus WireGuard-control permission. The UI explains each permission separately.
5. Enter the private HTTPS receiver origin and bearer token. The exact tunnel name is optional while direct access works and is required only for WireGuard fallback.

The app first probes the private receiver over Android's current non-VPN network. If the receiver answers, the app keeps that direct network. If it is unreachable, the app requests `SET_TUNNEL_UP`, waits for the VPN network, and stores the tunnel-name plus `networkHandle` pairing. It never needs location or Wi-Fi-name access and never sends `SET_TUNNEL_DOWN`.

HTTPS sockets and DNS are bound to the selected Android `Network`. DNS names must resolve exclusively to RFC1918 or IPv6 ULA addresses; public or mixed answers are rejected.

### Connection-test correction (2.0.1 / build 14)

Settings **Test connection** uses the saved configuration and the same serialized private-route/WireGuard resolver as sync; it does not require call-log or SMS permission and does not upload phone data. It now shows the direct-probe, tunnel-request, VPN-wait, and receiver-check stages inline. Save configuration before testing edited fields.

A repeated Test tap previously invalidated the old operation but left its HTTP probe running inside the shared resolver lock. New tests queued behind the obsolete probe, and the obsolete operation could no longer activate the tunnel. Repeated tests and configuration saves now cancel that probe through its coroutine/OkHttp cancellation path. Clearing the ViewModel also cancels it. The resolver checks coroutine cancellation before activation; an already-delivered UP request cannot be recalled, and the app never sends DOWN.

The regression suite exercises real ViewModel, HTTP cancellation, resolver, and official-package broadcast paths with an isolated failing DNS fixture. It verifies activation without either phone-data permission. This reproduces the repeated-tap failure, not every possible device failure: physical-device validation must still check the saved tunnel name, custom permission, WireGuard **Allow remote control**, VPN appearance/pairing, and trusted receiver TLS.

The launcher now uses a simple white bridge/connection mark on green, shared by adaptive, themed monochrome, round, and legacy fallback resources. Package identity remains `com.lm3labs.hermesbridge`.

## Security and permissions

- `READ_CALL_LOG`: generate the call summary.
- `READ_SMS`: read the latest 500 SMS messages. It is a hard-restricted permission on current Android; sideloaded installs may require an **Allow restricted settings** step or installer allowlisting. Call-only sync keeps working whether or not it is granted.
- `CONTROL_TUNNELS`: request the official WireGuard app to activate the configured tunnel when direct receiver access fails.
- `INTERNET` and `ACCESS_NETWORK_STATE`: authenticated HTTPS and network constraints.
- `WAKE_LOCK` and `RECEIVE_BOOT_COMPLETED`: reliable periodic WorkManager execution.
- No `READ_CONTACTS`, no MMS.
- The bearer token and latest successful upload receipt are encrypted with a non-exportable Android Keystore AES-GCM key and a fresh IV per write.
- The UI never displays the stored token again; the token field hint explicitly reports when a token is stored and explains that entering another one replaces it.
- Application backup and device-transfer backup are disabled.
- SMS bodies and addresses are never written to logs and never echoed in validation errors.

Hourly synchronization uses unique periodic work and is scheduled only with valid configuration and **at least one** data permission (call log or SMS). Every worker invocation re-checks each permission, reads only granted sources, and fails closed — leaving the receiver's last good snapshot intact — if any granted source read fails. Manual sync exposes each network, WireGuard, read, and upload stage and keeps its cancel action discoverable throughout the app.

## HTTPS contract

The origin must be HTTPS without a path, trailing slash, credentials, query, or fragment. Fixed endpoints:

- `GET /v1/health`
- `POST /v1/phone-data` (unified calls + SMS)
- `POST /v1/call-summaries` (legacy, retained for older installed clients)

All require the same revocable bearer token.

## Package identity

Hermes Bridge uses a new Android identity and therefore installs separately from Call Log Companion:

- Android `applicationId` and namespace: `com.lm3labs.hermesbridge`
- Kotlin source package: `com.lm3labs.hermesbridge`
- Existing Call Log Companion encrypted preferences, receipts, permissions, and WorkManager schedules are not shared or migrated.
- Receiver environment variables (`CALL_LOG_INGEST_*`) and the Python `call-log-receiver` package remain unchanged for receiver deployment compatibility.
- Repository folder: `apps/hermes-bridge`

## Android development

```bash
cd apps/hermes-bridge
make test
make lint
make build
```

The debug APK is written to `app/build/outputs/apk/debug/app-debug.apk`.

## Receiver

```bash
cd apps/hermes-bridge/receiver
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
