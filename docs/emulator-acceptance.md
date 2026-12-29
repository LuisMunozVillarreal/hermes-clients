# Emulator acceptance and CI artifacts

`hermes-clients-acceptance` compares free Maestro CLI 2.12.0 and AndroidX UI Automator 2.3.0
on separate API 35 Android emulators for Android and receiver pull requests, main pushes and manual runs. It installs real
APKs and talks over authenticated HTTPS to the real receiver backed by a fresh
SQLite archive. No Maestro Cloud account or organization secret is needed.
The disposable emulator uses a 720x1280 display at 280 dpi to bound software
rendering and recording load on the hosted runner.

## Evidence

| Journey | Assertions |
| --- | --- |
| 01 sync bootstrap | The sync shard unlocks the native workspace, uses a separate disposable HTTPS conversation fixture, sends a message, opens Activity, answers a question and checks the reply and read position through a second HTTP client. It then configures Calls & SMS without uploading. This does not test a live model or gateway. |
| 01 configuration | Save synthetic credentials, leave and reopen; encrypted saved state visible; receiver identity verified with no upload |
| 02 upgrade | `adb install -r` of the higher-version APK, retained encrypted credentials, edit/discard, blank-token save, process restart |
| 03 connection | Saved receiver authenticated without phone-data permissions; no upload |
| 03 rejection | Reject a path in the origin locally, reject a wrong token at the receiver (401), restart and authenticate with the previous token (200); no uploads |
| 04 sync | Synthetic SMS injected through the emulator modem, read from Android's real provider; the fixture rejects the first upload with HTTP 503, Home shows the retry state and WorkManager authenticates again and uploads without another tap; exact body/address/state verified in the real receiver archive and one durable receipt |
| 05 cancellation | Inject a second, unsynced SMS; hold receiver identity, cancel through the UI, release the response, then require inactive owner/WorkManager controls and no upload for at least five seconds in the same live process, before any restart; archive remains one record/receipt |
| 06 resume | Separately recorded intentional sync uploads the pending SMS; phase-tagged receiver requests and exactly two records/two receipts |
| 06 persistence | Only after cancellation and intentional resume: force-stop/relaunch, retained history/configuration, visible progress at 0 and 1 of 1 preparation steps, bar hidden at completion, repeat sync with exactly one authenticated `/archive` digest check, no `/reconcile` or `/batches` requests, and no third record or receipt |
| 07 recording failure probe | Deliberately assert an absent sentinel control; require that exact failure, finalized MP4 and decoded video frames |
| 08 VPN setup | Import a disposable tunnel in Settings, save a VPN-only receiver and authenticate without uploading |
| 09 VPN test | Test Connection starts the embedded tunnel, contacts the receiver and releases the tunnel |
| 10 automatic VPN | Start with no VPN, tap Sync now and verify the SMS at the receiver and tunnel teardown |
| 11 existing VPN | Another app owns the VPN. Sync a synthetic outgoing call, verify both records and two receipts, and leave the external tunnel running |
| 12 unavailable receiver | Return 503 through the existing VPN. Test Connection must report the conflict without replacing the VPN or uploading |

The VPN job uses a fresh hosted Linux runner with WireGuard and socat. A temporary
iptables rule rejects connections to the test receiver's VPN address and port
unless they arrive on the WireGuard interface. The runner checks that direct
connections fail before testing and removes the rule during cleanup.
Two disposable peers distinguish the app's tunnel from the separate VPN app.
The runner checks peer traffic, Android tunnel state and receiver requests for
each recording. The emulator preauthorizes VPN use; this does not test tapping
Android's system consent dialog. No personal configuration is used.

The emulator debug worker pauses for five seconds at each end of a single-page
read so either driver can observe the real preparation callbacks. Neither phone flavor
pauses. The two synthetic SMS share one encrypted page, so the preparation count
is separate from the number of phone records.

Maestro finalizes video with `onFlowComplete: stopRecording`. UI Automator uses
Android `screenrecord` and stops it in a `finally` block, including on assertion
failure. The separate `com.lm3labs.automation` driver instruments itself rather
than the installed app. Ending a test therefore does not restart the app between
sync, cancellation and resume. Both paths verify the test result and decode
each MP4 with ffprobe/ffmpeg. Strict decoding uses `-xerror` with passthrough
frame timing and the input time base, so recoverable corrupt packets fail without
introducing output timestamp errors on variable-frame-rate Android recordings.
The expected-failure probe is labeled separately;
it is not a passing product journey. Host/process loss can prevent finalization
and correctly fails the evidence check. There is no claim of video survival if
the runner itself is destroyed.

CI runs setup (01–03), sync (fresh configuration followed by 04–06 including
persistence) and probe (07 followed by VPN journeys 08–12) on separate emulators.
Only 07 expects a deliberate failure. Each shard builds its own APK
pair with a disposable receiver certificate. Match videos to APKs by engine, shard,
source SHA and attempt: hashes can differ across shards. No private TLS key
crosses runners. Local runs without `BRIDGE_SHARD` run 01–07 serially; VPN requires a separate hosted runner.
For changes that trigger both workflows, GitHub can schedule 23 independent jobs:
nine Android test jobs (each release variant split in two), three lint jobs,
three assembly and scope checks, receiver tests, host checks and three emulators per engine.
On each emulator runner, APK preparation overlaps fresh device startup. Both must
succeed before the driver runs. Stateful journeys stay on the same device in order;
video validation can overlap the next journey but must finish before the job passes.

A new PR revision cancels obsolete runs; a test failure does not cancel siblings.

Open the Actions run summary and select a journey's MP4 link while signed in.
Each shard publishes finalized recordings individually without a ZIP, even
if a later test fails. The filename includes the shard and run attempt.
UI Automator adds `uiautomator-` before the journey or shard in artifact names.
Its APK bundle also includes the hash-checked driver APK. Compare `journey_seconds`
in `summary.json` for the recorded steps, including launch preparation but excluding
video validation. Compare full job times separately: they include provisioning,
compilation, emulator startup, receiver checks and evidence upload.
GitHub retains the recordings and both evidence bundles for seven days.

`bridge-apk-<shard>-<source SHA>-<attempt>` contains the tested APK,
lower-version baseline and signature reports. `bridge-journeys-<shard>-<source SHA>-<attempt>`
contains per-journey named MP4s, JUnit reports, logs, receiver assertions and
identity metadata. `identity.json` records source SHA, run, attempt, shard, package,
version codes, signer and APK SHA-256. The runner pulls the installed APK back
from the device and compares its hash with `tested.apk`. It never rebuilds after
acceptance. GitHub artifacts are the authoritative delivery for this workflow;
a duplicate local build or Drive upload is not required.

## Signing and isolation

The production `com.lm3labs.hermesbridge` and established sandbox
`com.lm3labs.hermesbridge.testing` identities are unchanged. CI has no configured
signing secrets. PRs must not receive production/vault keys.

The separate `emulator` flavor is `com.lm3labs.hermesbridge.ci`, visibly named
Hermes Clients Emulator. It uses the intentionally public Android AOSP test key
from a pinned source revision. Its certificate SHA-256 is
`a40da80a59d170caa950cf15c18c454d47a39b26989d8b640ecd745ba71bf5dc`.
That key is NOT secure for user distribution. CI APKs are emulator fixtures, not
in-place upgrades for either installed user app. User-distributable signed APKs
remain blocked on separately authorized trusted signing provisioning; this PR
does not create secrets or change branch protection.

Version codes use seconds since 2020 at build preparation, with baseline one
code lower. A rerun gets a later code. Baseline and tested APKs deliberately use
the same source. This proves Android package replacement preserves encrypted
configuration, not migration from a historical release or its signer.

A short-lived test certificate overlays only `src/emulator` and trusts the
emulator host alias `10.0.2.2`. TLS verification and private-address policy remain
real. Receiver control uses a host file, not an unauthenticated network endpoint.
Only synthetic phone records and disposable bearer credentials may appear in
reports or video. Generated TLS/private files are ignored and never uploaded.

## Running locally

Maestro remains the local default. To use UI Automator instead, export
`BRIDGE_ENGINE=uiautomator` before both building and running. The driver is
only included in Gradle under that setting. No Maestro installation is needed
for that path. Keep the driver tests in `android/automation` aligned with the
YAML journeys in `android/tools/acceptance/flows`.

Use a fresh, disposable API 35 x86_64 Google APIs AVD, JDK 17, Python 3.12,
ffmpeg, Maestro CLI 2.12.0 and the SDK/NDK versions pinned in the workflow.
Never run this against a personal phone or an existing receiver archive.
From `android`:

```sh
uv sync --project ../receiver --frozen --extra dev
python3 -m unittest discover -s tools/acceptance -v
bash tools/acceptance/build.sh
../receiver/.venv/bin/python tools/acceptance/run.py
```

Keep normal `./gradlew test`, `lintProductionDebug lintSandboxDebug`,
`assembleProductionDebug assembleSandboxDebug`, APK scope checks and receiver
`uv run pytest -q` gates. Emulator journeys add evidence; they do not replace
unit/lint/receiver coverage. User-visible behavior changes must update relevant
journeys. Load the reusable `android-app-delivery` skill when available.

## Remaining acceptance boundaries

This suite covers synthetic outgoing calls and incoming SMS, not contact
enrichment, MMS/RCS or every provider state. It does not validate real phones, physical hardware Keystore, historical
production/testing upgrades, live deployment credentials, personal VPN profiles, screen-off/OEM scheduling, rotation or OS-killed process restoration.
Force-stop/relaunch is not a simulation of every lifecycle transition. Those
remain explicit device/deployment acceptance tasks. A green JVM suite is never
substituted for an absent emulator run.
