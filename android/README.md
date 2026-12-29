# Hermes Clients

The Hermes Clients Android app opens to [Conversations](../docs/conversations.md) using native Android views. Calls & SMS works independently of chat sign-in, with an authenticated private HTTPS receiver and optional embedded WireGuard routing. Chat supports recorded voice notes. Live voice uses a separately authenticated Hermes gateway.

## Recorded emulator acceptance

[Emulator acceptance](../docs/emulator-acceptance.md) exercises the installed Android app against an isolated receiver. GitHub Actions retains the tested emulator APK, per-journey videos and reports for seven days. The `.ci` package uses a public test signer and is not a user-app upgrade.

## Data and history

Hermes Clients syncs calls and SMS to a persistent archive.

- Calls include individual available provider rows, including unknown callers, with timestamp, address, available name, direction and duration.
- SMS includes available provider history, including inbox, sent, draft, outbox, failed and queued records. Records include address, body, timestamp, state, direction, read state and the provider's delivery status. That status is not a guarantee of delivery.
- Optional Contacts permission enriches matching records. Hermes Clients does not upload the address book. The archive excludes MMS, RCS, recordings and Live voice audio.
- Home and the sync notification show records processed out of the total calls and SMS in this run. The bar advances after each page, including unchanged and skipped rows. History counts newly acknowledged records separately.
- During an automatic retry, Home keeps the previous count visible while the app rechecks records. If the total changes, the bar uses the new count. The count never authorizes skipping records.
- When the authenticated receiver's digest matches the encrypted local list of record IDs and revisions, sync skips the separate checks for known records. It still reads the phone to catch older edits and reconciles uncertain writes. Older receivers and mismatches use individual batches. The first read after upgrading converts existing fingerprints to encrypted pages.
- Provider traversal and uploads use bounded batches. There is no 500-record total limit. Malformed records are skipped with a separate local reason; other valid records can continue.
- Calls and SMS permissions are independent. A failure in one provider does not erase its receiver data or prevent the other category from completing. Partial outcomes remain visible.
- Receiver reconciliation and transactional acknowledgements determine which records need uploading. Missing phone rows and empty reads do not delete the archive. Uncertain provider-ID changes remain separate observations, flagged as ambiguous rather than silently deduplicated.
- Encrypted local History retains acknowledged changes and attempt details for 30 days. It is not a browser of the full receiver archive. Clearing local history does not delete receiver records or known synchronization progress.

Universal duplicate-free reinstall or provider reconstruction is not guaranteed. Back up the receiver independently, especially for records no longer present on the phone.

## Android interface

- **Home** shows readiness, current work, independent category results, **Sync now** and cancellation of the current attempt.
- **History** shows attempts, outcomes, acknowledged Calls/SMS changes, skipped-record reasons and retry actions. Filters and detail lists are paginated.
- **Settings** opens dedicated Receiver, VPN, Permissions and Help / About screens.

Receiver Save authenticates the candidate and reconciles known and pending archive entries before committing it. Only sync scans the phone for calls and SMS or uploads records. A failed Save preserves the previously committed receiver. Test uses the saved receiver and is independent of phone-data permissions. Changes that interrupt active work require confirmation and wait for owned cleanup before committing.

Receiver and VPN editors separate saved values from drafts, mask secrets and provide explicit reveal controls. Draft secrets survive rotation in memory but are not serialized into saved-state bundles. Process loss discards drafts. Saving returns to the saved view; leaving changed drafts asks whether to discard them.

Screenshots and recent-task previews are allowed throughout Hermes Clients, including History and receiver/VPN editors. Captures can contain phone records or explicitly revealed secrets. Stored tokens are not redisplayed, and allowing screenshots does not change encrypted storage or the no-secret-saved-state policy.

Help / About derives the version and build from the installed package. The committed version is 3.1, versionCode 22. Separately delivered testing builds can have recorded delivery-only version/signing overrides; those overrides are not source defaults.

## Live voice, foreground preview

Select **Calls & SMS > Home > Live voice** to open an audio-only OpenAI Live conversation. Calls, SMS, receiver configuration, and sync scheduling remain separate. Installing this change over Hermes Bridge with the same signing key preserves its Android identity and encrypted receiver settings. It does not migrate the older Call Log Companion app.

This is a foreground-only first milestone, not a background assistant. It stops when the activity pauses, including leaving the screen, locking the phone, or rotating it, and on loss of audio focus or either connection. End releases the microphone and closes the native WebRTC peer, then interrupts and closes the dedicated Hermes runtime session. A gateway disconnect also closes that session through `close_on_disconnect`. Remote shutdown is best effort during network loss; immediate local audio release is not proof that provider billing stopped at that exact instant.

### Gateway prerequisites

Voice connects to an authenticated Hermes **dashboard/agent gateway**, not the phone-data receiver. The selected profile must support these routes and RPCs:

- `GET /api/audio/voice-live/status?profile=...`
- `POST /api/audio/voice-live/session?profile=...`
- `POST /api/auth/ws-ticket?profile=...`, issuing a single-use ticket for `WSS /api/ws`
- `client.capabilities`, `session.create`, `prompt.submit`, `session.interrupt`, `session.close`, and `gateway.ping`

Deploy the gateway behind trusted HTTPS with WebSocket upgrade support. Use the exact HTTPS origin, for example `https://agent.example.com`, without a path, trailing slash, credentials, query, or fragment. This connection uses Android's current network. It does **not** activate WireGuard or inherit the receiver's private-address-only routing. Establish any required VPN yourself first. No insecure TLS bypass is provided.

On the gateway's selected profile, use Settings > Voice > Voice Chat Mode, or configure the equivalent non-secret settings:

```yaml
voice:
  voice_chat_mode: gpt-live
  gpt_live:
    voice: marin
```

Provision an OpenAI API key **only on the gateway**, using its supported secret setup for `VOICE_TOOLS_OPENAI_KEY`, `OPENAI_API_KEY`, or `voice.gpt_live.api_key`. The gateway resolves the key and exchanges the SDP offer with OpenAI. The phone receives only a Live session ID and SDP answer, never the provider key. Do not change the Hermes reasoning provider to enable voice. A subscription-backed reasoning session can remain as configured, while OpenAI bills the Live voice layer separately. Idle and muted time can still be billable. Consult [Hermes voice documentation](https://hermes-agent.nousresearch.com/docs/user-guide/features/voice-mode) and your provider's current pricing.

### Phone setup and authorization

1. Open **Live voice > Gateway settings**.
2. Enter the agent gateway HTTPS origin and the exact profile name. `default` selects the default profile.
3. Supply a **provider-issued bearer access token accepted by that gateway's authenticated dashboard login**. Have the gateway administrator provision it through the deployment's existing authentication flow. This preview requires manual access-token entry; it has no Android OAuth login, refresh-token flow, or token-generation endpoint. An unauthenticated local dashboard cannot issue the identity-bound ticket this client requires. Do not substitute a dashboard cookie, receiver ingest token, OpenAI key, or arbitrary random token.
4. Select **Save voice settings**, then **Check readiness (no audio)**. This check creates no Live session and opens no microphone. It verifies only the status route, selected mode, and presence of a server-side key. It does not prove provider entitlement, WebSocket authorization, WebRTC connectivity, or audio playback.
5. Select **Start conversation**, read the disclosure, and grant microphone permission. Each start opens a new Hermes conversation. Mute disables microphone transmission; End closes the conversation. If permission was denied, enable it in Android app settings.

The gateway credential uses its own encrypted preferences and Keystore alias. A blank token field retains a decrypt-verified saved credential only on the same origin; changing the origin requires a new token. It is never redisplayed or saved in activity state. If authorization expires, enter a fresh access token. **Forget voice authorization** clears only the phone's saved voice settings, not the receiver token, server-side authorization, or gateway history. Revoke access through the gateway's authentication provider separately.

### Delegation, approvals, and privacy

Microphone audio travels directly to OpenAI over WebRTC. Recent spoken text and delegated requests travel to the selected Hermes profile through the authenticated gateway socket. The voice layer emits `session.delegation.created`; Bridge sends `prompt.submit` with `surface: voice-live` and bounded `voice_context`, then streams owned-session results back to the matching Live delegation. Corrections interrupt an older delegated turn before starting the next. The selected profile's reasoning provider, tools, and memory stay on Hermes. Memory is available through delegation, not automatically copied into the voice model. Calls and SMS are not attached to voice requests.

This preview denies approval requests and rejects other interactive requests, including requests for secrets, then ends voice with guidance to use Hermes desktop. It never approves an action from speech. Existing gateway approval policy still applies; the phone cannot make a server configured to bypass approvals prompt again. Retry an interactive action on desktop rather than assuming the denied phone request remains pending there.

Captions stay in phone memory and clear on End. Delegated text can remain in gateway session history, and OpenAI retention rules apply to audio. Screenshots and recent-task previews are allowed, including on the voice screen. Captures can contain captions or explicitly entered secrets. Application backup and transfer are disabled. No audio recording file or background microphone service is created. Speaker output is the initial route; Bluetooth, wired headsets, echo cancellation, and OEM routing still need physical-device acceptance.

### Verification boundary and notices

Local unit tests, Robolectric lifecycle checks, and TLS/WebSocket fixtures exercise protocol handling and teardown without a paid provider session. They are not a real-phone or deployed-gateway test. Before calling this ready for daily use, verify on a phone: an authenticated start, a spoken exchange, personal-memory retrieval through delegation, a harmless delegated action, interruption, denial of an approval, mute/unmute, and microphone/session shutdown on End, pause, lock, rotation, and network loss. A successful readiness check alone does not satisfy these checks. Gemini is not implemented.

**Open-source notices** in Gateway settings displays the Hermes MIT attribution and the WebRTC SDK license plus its complete third-party notice file. The dependency is pinned to `io.github.webrtc-sdk:android:137.7151.04`. The notice source is `LICENSE` and `Licenses/WEBRTC.md` at [release v137.7151.04](https://github.com/webrtc-sdk/android/tree/v137.7151.04), commit `f126941a2667f8f1bd3ac60b1a6a4783a3310e1f`. Its AAR contains no embedded notice file. Update the notices and the notice regression test together whenever changing the SDK version.

## Routing and WireGuard

1. Configure an embedded VPN first if private receiver validation needs it. Import a dedicated configuration or create one in the manual editor. Provision the corresponding server peer separately.
2. Grant Android VPN consent from the foreground setup flow. Saving or importing can lead into this consent flow. There is no manual connection toggle.
3. Save the private HTTPS receiver origin and bearer token. Hermes Clients authenticates the current route first, including an already running external VPN.
4. If the current route fails and a competing VPN is visible, Hermes Clients refuses owned fallback rather than issuing commands to that VPN. A failed receiver probe and a blocked fallback are distinct conditions; the external VPN may be the intended route.
5. With no competing VPN, saved configuration and consent permit an operation-owned embedded connection. Hermes Clients verifies ownership and receiver authentication before using it. Completion and cancellation await owned teardown; a timeout or native failure keeps admission blocked rather than claiming cleanup completed.

DNS and HTTPS sockets bind to the selected Android network. Receiver DNS must resolve exclusively to RFC1918 or IPv6 ULA addresses. HTTPS origins cannot contain credentials, a path, query or fragment. TLS trust and bearer authentication are required.

Owned fallback requires Android 11 or newer for the VPN owner-UID check. The minimum install version remains Android 9; Android 9 and 10 retain current-route operation. Android does not expose an atomic guard against another VPN appearing between inspection, consent and establishment. Hermes Clients never intentionally replaces an observed external VPN, but simultaneous cross-app transitions need device acceptance. Production and testing packages share Android's VPN slot.

### VPN configuration

The import is bounded to 64 KiB and requires one Interface and one Peer with Address, PrivateKey, PublicKey, Endpoint and AllowedIPs. Application-inclusion/exclusion overrides are rejected; Hermes Clients restricts the tunnel to its own package. Include routes for the receiver and required private DNS servers.

The manual editor supports key generation, derived public-key copying, interface addresses, optional DNS/search domains, listen port and MTU, plus peer public key, optional preshared key, endpoint, allowed IP ranges and keepalive. Keys remain masked until explicitly revealed. Validation errors do not echo secret input.

Configuration is encrypted with Android Keystore. Deleting it cancels active Hermes Clients work and awaits owned teardown, without deleting receiver credentials or controlling another app's VPN. Importing does not register a server peer. Remove exported import files securely and revoke retired peers separately.

Hermes Clients no longer requires the official WireGuard app, `CONTROL_TUNNELS` or remote-control broadcasts. Legacy tunnel-name metadata does not grant ownership. Android VPN consent is requested only from foreground user action, not silently reclaimed by background work. Always-on startup and automatic service resurrection are disabled.

### Diagnostics and native dependency

Sync and Test share a bounded in-memory history of allowlisted stages, counts, timestamps and error enums. It survives rotation, not activity-session/process loss. Copy reads only that history. Clear invalidates older callbacks without cancelling the operation or clearing previously copied clipboard text.

Diagnostics exclude raw keys, tokens, hosts, network identifiers, phone records, response bodies and exception messages. The local Java and native adapters suppress sensitive upstream logs; OS crash reporting is outside this history.

The parser and crypto classes come from checksum-pinned `com.wireguard.android:tunnel:1.0.20260102`. Hermes Clients replaces the Java GoBackend lifecycle adapter and rebuilds the matching native JNI adapter with logging disabled, without changing WireGuard protocol/crypto code. Unused root-backend executables are excluded. Open-source notices contain upstream licenses, modification attribution, Go module/runtime licenses and NDK notices. See [native build provenance](app/wireguard-native/README.md).

## Permissions and background work

- `RECORD_AUDIO` supports recorded chat notes and explicitly started foreground Live voice conversations. `MODIFY_AUDIO_SETTINGS` supports audio focus and restores the prior audio mode and speaker setting on teardown.

- `READ_CALL_LOG` and `READ_SMS` authorize their categories separately. Current Android installer restrictions may require allowlisting or restricted-settings approval.
- `READ_CONTACTS` is optional and enriches matching records only.
- `FOREGROUND_SERVICE` and `FOREGROUND_SERVICE_SYSTEM_EXEMPTED` support the consented owned VPN; `POST_NOTIFICATIONS` supports visible progress, problems and cancellation. Notification denial does not by itself prohibit foreground-service admission.
- `INTERNET`, `ACCESS_NETWORK_STATE`, `WAKE_LOCK` and `RECEIVE_BOOT_COMPLETED` support network access and scheduled work.

Hourly synchronization uses unique WorkManager work on Wi-Fi or cellular, subject to Android quotas and scheduling. It requires committed receiver configuration and at least one granted data category. Cancellation targets the exact attempt, preserves confirmed acknowledgements and defers the replacement periodic opportunity rather than immediately restarting it.

Tokens, VPN keys and local history use Android Keystore-backed encryption. Application backup and device-transfer backup are disabled. Secrets and phone records are excluded from application diagnostics. Hardware Keystore, real permission/provider behavior, installed upgrades, process death, screen-off, OEM scheduling and native VPN lifecycle remain device acceptance work. See the [acceptance ledger](../docs/acceptance-ledger.md); automated tests do not close all acceptance criteria.

## Package and receiver identity

- Production application ID and namespace: `com.lm3labs.hermesbridge`.
- Sandbox application ID: `com.lm3labs.hermesbridge.testing`, with an isolated local configuration and `sandbox` protocol environment.
- Hermes Clients installs separately from Call Log Companion. Old preferences, receipts, permissions and schedules are not migrated.
- Receiver environment variables `CALL_LOG_INGEST_*` and the Python package/entry point `call-log-receiver` remain for compatibility.

Hermes Clients uses one authenticated API: `GET /archive`, `POST /reconcile` and `POST /batches`. Requests must include the matching `X-Bridge-Environment` header. Configure the archive database before starting the receiver. Update the phone and receiver together. There are no versioned aliases or snapshot endpoints.

Receiver deployment and sandbox compatibility are separate operational tasks. Merging this source does not deploy or restart a receiver, configure secrets or change phone data. See [receiver configuration](../receiver/README.md).

## Development

Use a full JDK 17 and set `ANDROID_HOME` to an SDK with platform 36, Build Tools 35.0.0 and NDK 28.2.13676358. The native build requires Python 3.12+ and `patch`; it downloads and checksum-verifies its pinned Go toolchain. Supported native build hosts are Linux x86_64 and macOS x86_64/arm64.

Run Gradle serially in one checkout with at most two workers:

```bash
cd android
./gradlew test lintProductionDebug lintSandboxDebug assembleDebug \
  --max-workers=2 -Pkotlin.compiler.execution.strategy=in-process
for flavor in production sandbox; do
  HERMES_CLIENTS_APK="app/build/outputs/apk/$flavor/debug/app-$flavor-debug.apk" \
    python3 tools/test_apk_scope.py || exit 1
done
```

`test` includes production/sandbox debug and release unit suites. Debug APKs are verification artifacts, not authorized production releases. Their paths are `app/build/outputs/apk/production/debug/app-production-debug.apk` and `app/build/outputs/apk/sandbox/debug/app-sandbox-debug.apk`. Release signing and private testing delivery use separate approved procedures.

Receiver source tests use isolated test data and do not contact the deployed receiver:

```bash
cd receiver
uv sync --frozen --extra dev
uv run pytest -q
```

If the shell injects another interpreter's packages through `PYTHONPATH`, run the receiver gate with `env -u PYTHONPATH -u PYTHONHOME uv run pytest -q`. Do not relax the configured coverage gate.
