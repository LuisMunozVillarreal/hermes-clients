# Hermes Bridge

A private system composed of an Android application and an authenticated HTTPS receiver. The app keeps a local preview and can send a minimized snapshot of calls and SMS to the receiver through an authenticated current route or its own embedded WireGuard tunnel.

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

**About** in the top app bar displays the installed version name and build number and discloses exactly what is uploaded. The latest successful payload is encrypted at rest with Android Keystore, excluded from backups, and shown inside the application. Screenshots and recent-task previews are allowed throughout Bridge, including History and settings. Be careful when sharing captures that contain phone records or explicitly revealed secrets.

## Network selection and embedded WireGuard, 2.2.1 / build 20

1. Save the private HTTPS receiver origin and its bearer token in **Settings**.
2. **Test connection** authenticates `GET /v1/health` on Android's current route first. This includes an existing external VPN. Only an HTTP success over trusted TLS qualifies; a 401, 403, or server error is not proof of receiver access. No phone-data permission is needed and no calls or SMS are uploaded by this test.
3. If that check fails while another VPN is visible, Bridge skips fallback and posts a generic conflict notification when notifications are allowed. It does not send commands to that VPN. Use the existing VPN to reach the receiver, or disconnect it yourself before retrying.
4. If there is no competing VPN, optional owned fallback can connect through the embedded WireGuard backend. Open **Private VPN setup**, import a dedicated `.conf` file provisioned by your VPN administrator or choose **Create from scratch**, allow connection notifications, and select **Enable private VPN fallback**. Read the disclosure before granting Android VPN consent. Import alone never starts a tunnel.

Provision a unique client key pair and matching server peer. You can generate the client key in the manual editor; server registration remains an administrator task. The UTF-8 import is bounded to 64 KiB and requires one Interface and one Peer with Address, PrivateKey, PublicKey, Endpoint and AllowedIPs. Bridge rejects application-inclusion/exclusion overrides and restricts the imported tunnel to Bridge's own package. Choose routes that include the private receiver and required private DNS servers. The server must already accept this peer; importing a file does not deploy or register anything. Bridge encrypts the normalized config with Android Keystore and disables fallback after replacement. It never displays the imported keys. Remove the original import file securely yourself, and revoke the peer server-side when retiring it.

After a failed current-route check, Bridge rechecks all visible networks before starting its foreground VPN service. It verifies ownership using the active in-process backend plus Android's VPN owner UID, then authenticates the receiver again before using that network. DNS and HTTPS sockets are bound to the selected `Network`. Receiver DNS must resolve exclusively to RFC1918 or IPv6 ULA addresses; public or mixed answers are rejected. Owned fallback requires Android 11 or newer for the owner-UID check. The installation minimum remains Android 9, as before; Android 9 and 10 retain current-route sync, including a VPN that the user started separately.

The owned service has a persistent **Private connection** notification and uses the configured-VPN `systemExempted` foreground-service type on Android 14+. No exact-alarm permission is requested. Notification denial, foreground-service admission failure, revoked VPN authorization, unknown network ownership, or missing configuration fail closed. A conflict still appears inline when Android blocks its notification. Successful owned connections remain available for later syncs until **Disable and disconnect owned VPN**, **Forget VPN configuration**, revocation, or process/service loss. Disable and Forget operate only on Bridge's in-process service. Forget leaves receiver authorization unchanged. Failed or cancelled new connection attempts tear down only their newly started owned tunnel; cancelling a check that reused a healthy existing tunnel leaves it running. Always-on startup and automatic service resurrection are disabled.

### Create from scratch

Private VPN setup and its manual editor use the app's Material toolbar, cards, colors and back navigation. The editor configures one Interface and one receiver Peer. Bridge owns one fixed internal tunnel, so no tunnel name or extra peers are required or offered.

- Enter or generate the Interface private key using WireGuard's official key implementation. Its derived public key is the only key with a copy action. Give that public key to your VPN administrator to register the client on the server.
- Enter comma-separated Interface addresses, plus optional DNS servers/search domains, listen port and MTU. Leave optional fields blank for WireGuard defaults. A listen port or MTU of `0` means automatic.
- Enter the receiver peer's public key, optional preshared key, endpoint as `host:port` or `[IPv6]:port`, and comma-separated allowed IP ranges. Persistent keepalive is optional; blank or `0` means off.
- **Save configuration** validates the fields before stopping an owned tunnel, then encrypts and replaces the saved config through the same restricted, single-peer import store. It leaves fallback disabled and shows saved confirmation without clearing any editor fields. The public-key preview and copy action remain available. You can adjust the current draft and save again. Saving does not connect, request Android consent, provision the server or change another VPN.
- The private and preshared keys are masked. No saved secrets are prefilled. Drafts have no saved-state, autofill, content-capture or personalized-keyboard learning support, while screenshots remain allowed. Editor entries are discarded when the screen is recreated or closed, without deleting the saved encrypted configuration. A save already writing to storage completes off the UI thread even if the screen closes, unless a newer accepted settings action supersedes it.
- Validation errors identify fields without echoing input. Newline/control characters and empty comma-separated entries are rejected. Double saves are blocked, pending key-generation callbacks cannot change an accepted draft, and newer configuration mutations invalidate stale saves.

Physical-device visual layout, keyboard/IME behavior, screen-reader navigation, Keystore persistence and a real WireGuard handshake still require device acceptance. Robolectric verifies runtime Material controls, insets, draft recreation, validation, public-key generation/copy and persistence ordering; it does not establish those hardware results.

### Migration from external WireGuard control

Bridge no longer requests `CONTROL_TUNNELS`, sends `SET_TUNNEL_UP`/`SET_TUNNEL_DOWN`, or requires the official WireGuard app or its **Allow remote control** setting. Existing saved receiver credentials, receipts, schedules, and Android app identity remain unchanged when updating with the same signing key. The legacy saved tunnel-name field is retained only as metadata and hidden from Settings; it grants no ownership and is not a fallback credential. Export/provision a separate dedicated configuration and import it into Bridge if owned fallback is wanted. The old external tunnel is never imported, stopped, or deleted automatically.

### Consent and concurrency limits

Only an explicit foreground consent action calls `VpnService.prepare()`. It is not a read-only permission query and can change Android's prepared VPN owner. Background work never calls it or silently reclaims authorization. Route checks, owned startup, and configuration changes use a process-wide gate; the native backend serializes startup and teardown. Destruction keeps new admission closed until cleanup completes. Repeated connection tests and settings saves cancel obsolete HTTP probes, and cancelled attempts cannot publish success.

These checks are not an atomic lock against other VPN applications or Android's connectivity service. The all-network snapshot may lag a concurrent VPN transition. Another VPN can appear between the final snapshot and foreground `prepare()`, between preparation and completion of Android's consent dialog, or between the snapshot and `Builder.establish()`. Establish rejects Bridge when Android has revoked its prepared ownership, but the public Android APIs do not offer an atomic "establish only if no competing VPN exists" operation. Therefore absolute non-displacement under simultaneous user/other-app actions cannot be guaranteed. Do not start another VPN while granting consent. Bridge never intentionally replaces an observed external VPN, and it never revokes external ownership as background recovery. Android lockdown, per-app routing, OEM restrictions, process death, and these cross-app races require real-device acceptance.

### Connection diagnostics

Settings **Test connection** and sync use the same route resolver. Only connection tests populate the newest 100 allowlisted diagnostic events in memory. They survive rotation but not activity-session/process loss. Each event has UTC and monotonic elapsed time; wait events also report actual elapsed wait time. **Copy diagnostics** copies only this history, never configuration or phone data. **Clear** invalidates older callbacks without cancelling the connection or clearing text already copied to Android's clipboard.

Events describe current-route authentication, owned activation, VPN observations, verified ownership, timeouts, cancellation, and completion. An owned-start event is not proof of a successful handshake or receiver authentication. Activation waits for up to 20 observations with 250 ms intervals; HTTP checks can extend the total. No raw keys, bearer tokens, hosts, tunnel/network identifiers, phone data, response bodies, or exception messages are included. The local Java adapter omits upstream sensitive logs; the native adapter uses a silent logger and omits the signal-triggered stack dump. OS-level crash reports are outside this application diagnostic history.

### Native dependency and notices

The parser and crypto Java classes come from checksum-pinned `com.wireguard.android:tunnel:1.0.20260102`. Bridge replaces its Java GoBackend lifecycle adapter and rebuilds the matching native JNI adapter with logging disabled, without changing WireGuard protocol/crypto code. Unused root-backend executables are excluded. **Open-source notices** in Private VPN setup contains the complete upstream license, modification attribution, Go module/runtime licenses, and NDK notices. See `app/wireguard-native/README.md` for exact source provenance and build requirements.

Before everyday use, verify on a physical phone: direct access, authenticated access through another VPN, external-VPN conflict without displacement, owned consent/start/handshake/upload, background foreground-service admission, repeated test/cancel, Disable/Forget during startup, revocation by another VPN, notification denial, reboot/process death, network handoffs, and screen-off/OEM behavior. Local JVM/Robolectric tests and an assembled APK do not establish these device results. No phone or receiver deployment is changed by this build.

## Security and permissions

- `READ_CALL_LOG`: generate the call summary.
- `READ_SMS`: read the latest 500 SMS messages. It is a hard-restricted permission on current Android; sideloaded installs may require an **Allow restricted settings** step or installer allowlisting. Call-only sync keeps working whether or not it is granted.
- `FOREGROUND_SERVICE` and `FOREGROUND_SERVICE_SYSTEM_EXEMPTED`: run Bridge's consented VPN with a persistent notification.
- `POST_NOTIFICATIONS`: owned-connection and conflict notifications. Android VPN consent is separate from phone-data permissions.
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

Use a full JDK 17 for `JAVA_HOME` and set `ANDROID_HOME` to an SDK with platform 36, Build Tools 35.0.0, and NDK 28.2.13676358. The native build also requires Python 3.12+ and `patch`; its pinned Go toolchain is downloaded and checksum-verified automatically. Supported native build hosts are Linux x86_64 and macOS x86_64/arm64. Install the NDK with `sdkmanager "ndk;28.2.13676358"`. The verified combined gate, with at most two Gradle workers, is:

```bash
./gradlew test lintDebug assembleDebug --max-workers=2 --console=plain \
  -Pkotlin.compiler.execution.strategy=in-process
```

The debug APK is written to `app/build/outputs/apk/debug/app-debug.apk`.
Verification uses a full JDK 17 and Android SDK platform 36 / build-tools 35.0.0.
Run Gradle gates serially in one checkout, with at most two workers:

```bash
./gradlew test --max-workers=2
./gradlew lintDebug --max-workers=2
./gradlew assembleDebug --max-workers=2
```

If stale Kotlin incremental metadata produces unresolved references to unchanged
top-level declarations, rerun with `-Pkotlin.incremental=false` (or a clean build)
before modifying working source to accommodate a cache failure.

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
