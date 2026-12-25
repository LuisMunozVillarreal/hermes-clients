# Hermes Bridge

Hermes Bridge opens to [Conversations](docs/conversations.md) on Android, web and desktop. The Android client uses Kotlin and native Android views, without a WebView or packaged web interface. All clients use the Hermes Webapp plugin for history, new chats and replies. Basic mode connects directly to the Hermes API.

On Android, **Calls & SMS** opens the phone archive, including sync history, receiver settings and optional WireGuard routing. The archive works independently of chat sign-in. Recorded voice notes belong to conversations. This build does not include Live Voice.

## Client directories

- [Desktop](desktop/README.md): run `npm ci` in `desktop/`, then `npm run dev` for live updates or `npm start` for normal use.
- [Android](android/): run the Gradle wrapper in `android/`. See the build instructions below.
- [Web](web/): shared renderer for the browser and desktop. See [gateway setup](docs/conversations.md).

## Data and history

Bridge syncs calls and SMS to a persistent archive.

- Calls include individual available provider rows, including unknown callers, with timestamp, address, available name, direction and duration.
- SMS includes available provider history, including inbox, sent, draft, outbox, failed and queued records. Records include address, body, timestamp, state, direction, read state and the provider's delivery status. That status is not a guarantee of delivery.
- Optional Contacts permission enriches matching records. The archive does not upload the address book or collect MMS, RCS, recordings or voice.
- Provider traversal and uploads use bounded batches. There is no 500-record total limit. Malformed records are skipped with a separate local reason; other valid records can continue.
- Calls and SMS permissions are independent. A failure in one provider does not erase its receiver data or prevent the other category from completing. Partial outcomes remain visible.
- Receiver reconciliation and transactional acknowledgements determine which records need uploading. Missing phone rows and empty reads do not delete the archive. Uncertain provider-ID changes remain separate observations, flagged as ambiguous rather than silently deduplicated.
- Encrypted local History retains acknowledged changes and attempt details for 30 days. It is not a browser of the full receiver archive. Clearing local history does not delete receiver records or known synchronization progress.

Universal duplicate-free reinstall or provider reconstruction is not guaranteed. Back up the receiver independently, especially for records no longer present on the phone.

## Android interface

- **Home** shows readiness, current work, independent category results, **Sync now** and cancellation of the current attempt.
- **History** shows attempts, outcomes, acknowledged Calls/SMS changes, skipped-record reasons and retry actions. Filters and detail lists are paginated.
- **Settings** opens dedicated Receiver, VPN, Permissions and Help / About screens.

Receiver Save authenticates and reconciles the candidate before committing it. It uploads no phone records. A failed Save preserves the previously committed receiver. Test uses the saved receiver and is independent of phone-data permissions. Changes that interrupt active work require confirmation and wait for owned cleanup before committing.

Receiver and VPN editors separate saved values from drafts, mask secrets and provide explicit reveal controls. Draft secrets survive rotation in memory but are not serialized into saved-state bundles. Process loss discards drafts. Saving returns to the saved view; leaving changed drafts asks whether to discard them.

Screenshots and recent-task previews are allowed throughout Bridge, including History and receiver/VPN editors. Captures can contain phone records or explicitly revealed secrets. Stored tokens are not redisplayed, and allowing screenshots does not change encrypted storage or the no-secret-saved-state policy.

Help / About derives the version and build from the installed package. The committed version is 3.0, versionCode 21. Separately delivered testing builds can have recorded delivery-only version/signing overrides; those overrides are not source defaults.

## Routing and WireGuard

1. Configure an embedded VPN first if private receiver validation needs it. Import a dedicated configuration or create one in the manual editor. Provision the corresponding server peer separately.
2. Grant Android VPN consent from the foreground setup flow. Saving or importing can lead into this consent flow. There is no manual connection toggle.
3. Save the private HTTPS receiver origin and bearer token. Bridge authenticates the current route first, including an already running external VPN.
4. If the current route fails and a competing VPN is visible, Bridge refuses owned fallback rather than issuing commands to that VPN. A failed receiver probe and a blocked fallback are distinct conditions; the external VPN may be the intended route.
5. With no competing VPN, saved configuration and consent permit an operation-owned embedded connection. Bridge verifies ownership and receiver authentication before using it. Completion and cancellation await owned teardown; a timeout or native failure keeps admission blocked rather than claiming cleanup completed.

DNS and HTTPS sockets bind to the selected Android network. Receiver DNS must resolve exclusively to RFC1918 or IPv6 ULA addresses. HTTPS origins cannot contain credentials, a path, query or fragment. TLS trust and bearer authentication are required.

Owned fallback requires Android 11 or newer for the VPN owner-UID check. The minimum install version remains Android 9; Android 9 and 10 retain current-route operation. Android does not expose an atomic guard against another VPN appearing between inspection, consent and establishment. Bridge never intentionally replaces an observed external VPN, but simultaneous cross-app transitions need device acceptance. Production and testing packages share Android's VPN slot.

### VPN configuration

The import is bounded to 64 KiB and requires one Interface and one Peer with Address, PrivateKey, PublicKey, Endpoint and AllowedIPs. Application-inclusion/exclusion overrides are rejected; Bridge restricts the tunnel to its own package. Include routes for the receiver and required private DNS servers.

The manual editor supports key generation, derived public-key copying, interface addresses, optional DNS/search domains, listen port and MTU, plus peer public key, optional preshared key, endpoint, allowed IP ranges and keepalive. Keys remain masked until explicitly revealed. Validation errors do not echo secret input.

Configuration is encrypted with Android Keystore. Deleting it cancels active Bridge work and awaits owned teardown, without deleting receiver credentials or controlling another app's VPN. Importing does not register a server peer. Remove exported import files securely and revoke retired peers separately.

Bridge no longer requires the official WireGuard app, `CONTROL_TUNNELS` or remote-control broadcasts. Legacy tunnel-name metadata does not grant ownership. Android VPN consent is requested only from foreground user action, not silently reclaimed by background work. Always-on startup and automatic service resurrection are disabled.

### Diagnostics and native dependency

Sync and Test share a bounded in-memory history of allowlisted stages, counts, timestamps and error enums. It survives rotation, not activity-session/process loss. Copy reads only that history. Clear invalidates older callbacks without cancelling the operation or clearing previously copied clipboard text.

Diagnostics exclude raw keys, tokens, hosts, network identifiers, phone records, response bodies and exception messages. The local Java and native adapters suppress sensitive upstream logs; OS crash reporting is outside this history.

The parser and crypto classes come from checksum-pinned `com.wireguard.android:tunnel:1.0.20260102`. Bridge replaces the Java GoBackend lifecycle adapter and rebuilds the matching native JNI adapter with logging disabled, without changing WireGuard protocol/crypto code. Unused root-backend executables are excluded. Open-source notices contain upstream licenses, modification attribution, Go module/runtime licenses and NDK notices. See [native build provenance](android/app/wireguard-native/README.md).

## Permissions and background work

- `READ_CALL_LOG` and `READ_SMS` authorize their categories separately. Current Android installer restrictions may require allowlisting or restricted-settings approval.
- `READ_CONTACTS` is optional and enriches matching records only.
- `FOREGROUND_SERVICE` and `FOREGROUND_SERVICE_SYSTEM_EXEMPTED` support the consented owned VPN; `POST_NOTIFICATIONS` supports visible progress, problems and cancellation. Notification denial does not by itself prohibit foreground-service admission.
- `INTERNET`, `ACCESS_NETWORK_STATE`, `WAKE_LOCK` and `RECEIVE_BOOT_COMPLETED` support network access and scheduled work.

Hourly synchronization uses unique WorkManager work on Wi-Fi or cellular, subject to Android quotas and scheduling. It requires committed receiver configuration and at least one granted data category. Cancellation targets the exact attempt, preserves confirmed acknowledgements and defers the replacement periodic opportunity rather than immediately restarting it.

Tokens, VPN keys and local history use Android Keystore-backed encryption. Application backup and device-transfer backup are disabled. Secrets and phone records are excluded from application diagnostics. Hardware Keystore, real permission/provider behavior, installed upgrades, process death, screen-off, OEM scheduling and native VPN lifecycle remain device acceptance work. See the [acceptance ledger](docs/acceptance-ledger.md); automated tests do not close all acceptance criteria.

## Package and receiver identity

- Production application ID and namespace: `com.lm3labs.hermesbridge`.
- Sandbox application ID: `com.lm3labs.hermesbridge.testing`, with an isolated local configuration and `sandbox` protocol environment.
- Hermes Bridge installs separately from Call Log Companion. Old preferences, receipts, permissions and schedules are not migrated.
- Receiver environment variables `CALL_LOG_INGEST_*` and the Python package/entry point `call-log-receiver` remain for compatibility.

Bridge uses one authenticated API: `GET /archive`, `POST /reconcile` and `POST /batches`. Requests must include the matching `X-Bridge-Environment` header. Configure the archive database before starting the receiver. Update the phone and receiver together. There are no versioned aliases or snapshot endpoints.

Receiver deployment and sandbox compatibility are separate operational tasks. Merging this source does not deploy or restart a receiver, configure secrets or change phone data. See [receiver configuration](receiver/README.md).

## Development

Use a full JDK 17 and set `ANDROID_HOME` to an SDK with platform 36, Build Tools 35.0.0 and NDK 28.2.13676358. The native build requires Python 3.12+ and `patch`; it downloads and checksum-verifies its pinned Go toolchain. Supported native build hosts are Linux x86_64 and macOS x86_64/arm64.

From the repository root, run Gradle serially in one checkout with at most two workers:

```bash
android/gradlew -p android test lintProductionDebug lintSandboxDebug assembleDebug \
  --max-workers=2 -Pkotlin.compiler.execution.strategy=in-process
for flavor in production sandbox; do
  BRIDGE_APK="android/app/build/outputs/apk/$flavor/debug/app-$flavor-debug.apk" \
    python3 tools/test_apk_scope.py || exit 1
done
```

`test` includes production/sandbox debug and release unit suites. Debug APKs are verification artifacts, not authorized production releases. Their paths are `android/app/build/outputs/apk/production/debug/app-production-debug.apk` and `android/app/build/outputs/apk/sandbox/debug/app-sandbox-debug.apk`. Release signing and private testing delivery use separate approved procedures.

Receiver source tests use isolated test data and do not contact the deployed receiver:

```bash
cd receiver
uv sync --frozen --extra dev
uv run pytest -q
```

If the shell injects another interpreter's packages through `PYTHONPATH`, run the receiver gate with `env -u PYTHONPATH -u PYTHONHOME uv run pytest -q`. Do not relax the configured coverage gate.
