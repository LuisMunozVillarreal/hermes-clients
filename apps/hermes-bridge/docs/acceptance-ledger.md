# Bridge acceptance ledger

All 64 criteria remain required. This is a local implementation checkpoint, not release acceptance. Component tests do not establish device behaviour or end-to-end completion.

## Delivery boundary

- Base: `0aa80b15f829e2afb9bf68a267983044854e7678`.
- Local implementation and commits only. No push, PR, upload, receiver deployment or phone action.
- Production/sandbox version 3.0 / 3.0-testing, build 21. Both release artifacts are unsigned; debug artifacts are verification-only. No reusable signer or installed-certificate continuity is certified.
- Detailed visual design is unchanged; only system-night equivalents were added.

## Automated checkpoint

- Receiver: `uv run pytest -q`, 82 passed, 100% measured statement coverage.
- Android: production/sandbox debug and release unit suites each passed 220 tests, with zero failures/errors/skips, after the last source change.
- Production/sandbox debug and release lint tasks each passed with 41 warnings and one information item, not lint-clean. Warnings include translation/resource cleanup, Android-ID identity review, application/service singleton lifetime, compatibility/dependency suggestions, and a stopService Intent false positive.
- All four variants assembled locally. Release packages are non-debuggable and unsigned. Package IDs are `com.lm3labs.hermesbridge` and `com.lm3labs.hermesbridge.testing`.
- Serial JDK 17 Gradle, two workers, in-process Kotlin. Combined gates exhausted the original 384 MiB metaspace; separate runs with 768 MiB metaspace passed.
- Evidence logs: `~/.hermes/cache/scratch/bridge-pass4-*`. Counts, artifact hashes and package inspection are in `~/.hermes/cache/scratch/bridge-pass4-verification.json`. No artifact is authorized for distribution.

## Pass 4 scope and remaining work

- Preserved and completed the interrupted archive-recovery changes. The original ambiguity regression failed as expected before the fix and now passes unchanged.
- Queued/retry-wait cancellation stops the exact WorkManager request, awaits any matching owned cleanup, preserves confirmed deltas and schedules the next periodic opportunity after one hour rather than immediately restarting. Home observes due work and retry waiting without confusing the normal future hourly delay with an active attempt.
- The cancellation notification uses the same scheduler path even when its coroutine owner has already exited. Completed-period notification reuse with WorkManager's recurring UUID still needs an occurrence-specific identity audit.
- The new engine event required updating ArchiveEngineTest's previously incomplete fake acknowledgement to the actual accepted-record contract. No assertion was removed.
- All requested local gates passed. SDK XML compatibility and deprecated test API warnings remain. SandboxRelease also emitted a Robolectric SQLite CloseGuard warning from AttemptStore's unclosed helper; history-store resource ownership needs follow-up.
- Still required: remove superseded hidden MainActivity forms/preview/receipt code; finish unified sync/Test diagnostic export and actionable Settings/Home status; reconcile known progress during candidate Receiver Save; add per-record safe skip reasons; complete the outstanding lifecycle/negative-case fixtures below.
- Stable signing, installed upgrades, hardware Keystore, physical process/permission/VPN lifecycle and isolated receiver deployment remain unverified and unauthorized in this checkpoint. No partial distribution occurred.

## Acceptance

| ID | Status | Evidence / remaining work |
|---|---|---|
| AC01 | partial / pending | ManualVpnActivityTest and VpnDraft hydration are present; saved-view create/save/reopen/edit workflow still needs full fixture and phone verification. |
| AC02 | component verified | ApprovedVpnUiTest verifies the operational tutorial and fallback toggles are absent. |
| AC03 | partial / pending | ManualVpnActivityTest verifies successful Save returns and retained edits. Discard confirmation exists; full negative/positive navigation coverage remains. |
| AC04 | partial / pending | ManualVpnActivityTest verifies masked fields and saved key values. Reveal controls exist; unrelated-edit preservation needs dedicated hydrated-editor coverage. |
| AC05 | partial / pending | ApprovedVpnUiTest verifies no toggle. Home separates saved consent/configuration from live tunnel state; revoked consent UX needs phone verification. |
| AC06 | partial / pending | EmbeddedRouteTest and MainViewModelConnectionTest cover current-route-first admission, including external VPN reuse; physical external route remains pending. |
| AC07 | partial / pending | EmbeddedRouteTest covers competing VPN refusal. ArchiveSession classifies missing configuration/permission/conflict. Simultaneous cross-app establishment remains a platform limitation. |
| AC08 | partial / pending | BridgeOperationTest awaits cancellation cleanup; OwnedTeardownTest rejects revocation as teardown. ArchiveSession cleans the lease after work. Native success/failure/cancel matrix still requires device and injected-native-hang coverage. |
| AC09 | partial / pending | ManualVpnActivityTest covers rotation retaining in-memory drafts and disabled view state. Real process-loss recreation remains pending. |
| AC10 | partial / pending | Delete confirmation and coordinated owned stop precede clear. Receiver credentials are separate. Confirm/cancel deletion integration fixture remains missing. |
| AC11 | partial / pending | Editor result and import initiate foreground consent without receiver credentials. External VPN guard exists. Actual Android consent denial/revocation and device return path remain pending. |
| AC12 | partial / pending | ManualVpnActivityTest proves confirmation precedes cancellation and writes. OwnedTeardownTest and BridgeOperationTest cover fail-closed stop/quarantine. Import/delete/receiver timeout matrix still needs integration coverage. |
| AC13 | partial / pending | Import validates before confirmation and mutation. Invalid-import active-operation regression fixture remains missing. |
| AC14 | partial / pending | BridgeLiveStatusTest verifies independent VPN/service state, timestamp and stale check rejection. Network callbacks invalidate observations; Home collects live state. Receiver/VPN saved pages and actionable blockers need fuller live-status integration. |
| AC15 | partial / pending | ApprovedVpnUiTest verifies no manual connect toggle. Home observes Test ownership; Receiver has Cancel. Test notification/native teardown end-to-end matrix remains pending. |
| AC16 | partial / pending | Worker uses committed settings for scheduled attempts. No credentials are requested by the worker. Actual hourly execution and upgrade continuity remain pending. |
| AC17 | partial / pending | MainActivityModernUiTest covers automatic-operation Cancel without a manual UUID. AttemptStoreTest covers separate category successes. ManualAttemptHistoryTest now restores due queued automatic work and cancels its exact request. SyncSchedulerTest observes retry waiting even before backoff expires, cancels that occurrence and defers the replacement for one hour. Category-specific actionable failures still need completion. |
| AC18 | partial / pending | AttemptStoreTest retains independent encrypted attempt records; HistoryUiTest exercises history controls. Keystore-backed restart on device remains pending. |
| AC19 | partial / pending | AttemptLifecycleTest covers periodic attempt identity and retry continuation. History stores only acknowledged deltas. ManualAttemptHistoryTest verifies durable manual/preflight rejection and retry parent/trigger association. Manual cancellation before the worker ever starts still needs a durable attempt record. |
| AC20 | partial / pending | BridgeNotificationsTest covers immediate actionable alerts, quiet transient retries, one updating issue, clear-on-resolution and exact cancel identity. Worker integration exists; full device/deep-link and partial-resolution matrix remains pending. |
| AC21 | partial / pending | AttemptStoreTest verifies 30-day pruning and local clear preserving known identity and per-category success. Hardware encryption remains pending. |
| AC22 | partial / pending | AttemptStore uses the existing Keystore protector without extra login. Credential tests preserve unavailable envelopes; history-specific transient Keystore and process restart verification remain pending. |
| AC23 | partial / pending | ArchiveProtocolTest covers individual unknown calls; ArchiveProvider uses individual rows. Full same-name/withheld provider fixture remains pending. |
| AC24 | partial / pending | ArchiveProviderTest traverses more than 500 old SMS rows. Bounded provider pages/64-record uploads exist; cancelled large traversal/resume integration remains pending. |
| AC25 | partial / pending | ArchiveEngineTest continues the working category after provider failure; independent permissions are used. Full permission-revocation fixture with remote archive readback remains pending. |
| AC26 | partial / pending | Receiver test_archive.py covers transactional replay/reconciliation; exact ack contract is in ArchiveProtocolTest. ArchiveRecoveryTest verifies durable pending fingerprints, lost-ack recovery after reopening storage even when the phone record disappeared, explicit recovery linked to the original attempt, and no new upload count or rewritten old outcome. |
| AC27 | partial / pending | Receiver upserts never delete absent observations. Receiver tests cover archive retention. Phone-deletion plus empty-category end-to-end fixture remains pending. |
| AC28 | partial / pending | ArchiveProtocol models all SMS states and recipientless drafts without inferring delivery. Full state-transition and provider-reconstruction audit remains required. |
| AC29 | partial / pending | Local artifact inspection found no RECORD_AUDIO permission, WebRTC/native voice filenames. Complete dex/dependency scope inspection remains required before release. |
| AC30 | partial / pending | SyncSchedulerTest verifies one-hour initial delay and CONNECTED constraint. Actual quota/doze/cellular scheduling is unverified. |
| AC31 | partial / pending | Archive engine keeps verified acknowledgements and worker bounds retries. Exact work-id cancel exists. SyncSchedulerTest verifies retry-wait cancellation preserves confirmed deltas and defers the next hourly attempt; BridgeNotificationsTest exercises queued notification cancellation without a live coroutine owner. BridgeOperationTest distinguishes explicit user cancellation from system interruption. ArchiveRecoveryTest keeps unresolved batches partial. Native cancellation/admission-race testing remains pending. |
| AC32 | partial / pending | ReceiverActivity has saved/editor states and Test uses committed config. ReceiverSaveIntegrationTest verifies rejected candidate preservation; full blank-token draft/cancel workflow remains pending. |
| AC33 | partial / pending | Candidate origin-change confirmation exists; history stores original destination. Server logical identity/token alias/known-progress reconciliation audit remains incomplete. |
| AC34 | partial / pending | Optional Contacts permission and matching-record enrichment are implemented. Denied/granted enrichment provider fixtures remain required. |
| AC35 | partial / pending | Receiver and VPN mutations share BridgeOperation; manual VPN confirmation/cleanup is tested. Due old job, queued job and receiver mutation atomic-barrier integration audit remains. |
| AC36 | partial / pending | ReceiverSaveIntegrationTest captures successful candidate auth and reconcile without upload. Save currently probes empty progress, not all known records; full progress reconciliation remains incomplete. |
| AC37 | partial / pending | ArchiveEngine reconciles every phone record and receiver handles CAS. ArchiveRecoveryTest detects rollback gaps for records no longer on the phone, reports partial rather than Up to date, preserves old acknowledgements, and recovers later when the provider record returns. Physical restart/backup-restore testing remains pending. |
| AC38 | partial / pending | ReceiverSaveIntegrationTest verifies validate-before-commit, no upload and prior settings on failure. VPN-first consent-dependent setup still needs integration and phone verification. |
| AC39 | component verified | ReceiverActivity has manual HTTPS origin/token editor and no browser/account login. |
| AC40 | partial / pending | Provider identity uses Android ID plus source row ID. ArchiveRecoveryTest and receiver tests preserve multiplicity after supported stable-ID reinstall. Changed-ID observations remain separate and explicitly ambiguous. Actual Android-ID/signer continuity still needs device verification. |
| AC41 | partial / pending | ReceiverSaveIntegrationTest verifies auth/reconcile-only requests; SyncSchedulerTest verifies one-hour initial delay. Pending-sync feedback exists. Concurrent due periodic-job barrier still needs stress testing. |
| AC42 | partial / pending | SyncSchedulerTest uses CONNECTED, not UNMETERED; no Wi-Fi-only control was added. Actual cellular remains unverified. |
| AC43 | partial / pending | HistoryUiTest covers category/outcome/search controls. AttemptStore exposes acknowledged details. Functional search/filter/detail tests and pagination audit remain required. |
| AC44 | component verified | MainActivityModernUiTest covers Home/History/Settings selection and recreation. New destinations are wired. |
| AC45 | partial / pending | EmbeddedVpnThemeTest verifies system-night dark surface and readable text. DayNight resources/system bars apply globally. Every screen and OEM rendering still needs inspection; no design-tool redesign was performed. |
| AC46 | partial / pending | Additive history schema migration and existing encrypted identities are preserved. Stable Bridge Bitwarden signing integration, historical signer continuity, migration-failure and installed-upgrade tests are not completed. Release APKs are unsigned. |
| AC47 | partial / pending | Server progress is reconciled by per-record identity. Stable-ID reinstall and changed-ID draft fixtures now pass on both sides; no uncertain observation is silently merged. Durable logical-phone identity across real reinstall remains unverified. |
| AC48 | component verified | ArchiveEngineTest verifies one failed provider does not block the other. Partial outcome is returned and archived data is never replaced by an empty snapshot. |
| AC49 | partial / pending | ArchiveEngineTest verifies second scan is up to date. AttemptStoreTest confirms category-specific last success. Home readiness uses permissions; full missing/provider-error presentation remains pending. |
| AC50 | partial / pending | Active worker progress notification and exact Cancel exist; screen switches leave WorkManager owner intact. Physical screen-off, quotas, process death and durable recovery remain unverified. |
| AC51 | partial / pending | OwnedTeardownTest and EmbeddedServiceTest prove notification denial does not prevent foreground service admission in Robolectric. Permissions/Home explain denial and do not auto-prompt. OEM/service verification remains pending. |
| AC52 | partial / pending | Provider validates/skips malformed rows and engine reports incomplete categories. Per-record inspectable skip reasons and comprehensive malformed-between-valid fixtures remain incomplete. |
| AC53 | partial / pending | Existing ConnectionDiagnostics tests verify allowlisted Test export without secrets. Sync has safe stored stage/count events but unified sync diagnostic export is still missing. |
| AC54 | partial / pending | Receiver v2 only offers identity/reconcile/upsert routes and app has no remote deletion action. Complete action/request audit remains pending. |
| AC55 | partial / pending | Production/sandbox application IDs and protocol environment checks are implemented; ArchiveClientTest/receiver tests reject wrong environment. Isolated test receiver deployment and real side-by-side VPN/data noninterference are not verified. |
| AC56 | component verified | AttemptStoreTest verifies 30-day local delta retention without erasing known progress. History is not a full server archive browser. |
| AC57 | partial / pending | HistoryPanel provides summary, Calls, SMS and Activity log sections. Actual detail/filter fixture coverage remains pending. |
| AC58 | partial / pending | SettingsDestinationsTest verifies separate receiver/permissions/VPN/help links. Superseded hidden MainActivity form/receipt/preview code still needs removal, not merely hiding. |
| AC59 | partial / pending | Home now shows receiver, category and notification readiness. A concise actionable checklist with Contacts optional and VPN only when required still needs completion. |
| AC60 | partial / pending | BridgeOperationTest rejects concurrent owners; Retry UI creates later work. Retry now passes its distinct trigger/parent into durable history. WorkerAdmissionTest verifies BUSY returns bounded retry rather than success. Exhausted pre-admission BUSY still lacks a durable failed attempt; full double-tap/due-job integration remains pending. |
| AC61 | partial / pending | Receiver CAS upserts current representation; local attempts keep acknowledged deltas. Known SMS identity tests exist receiver-side. Receiver fixtures preserve changed-ID draft/sent observations with changed timestamps separately and flag both as ambiguous. Full provider-reconstruction audit remains required. |
| AC62 | partial / pending | BridgeNotificationsTest verifies resolution clears issues without a success alert. Worker success writes history/category status and only removes progress. Full automatic-work fixture remains pending. |
| AC63 | partial / pending | Receiver flags matching uncertain observations and does not heuristically merge them. Changed-ID draft/changed-time and supported reinstall-multiplicity fixtures pass. ArchiveRecoveryTest verifies acknowledged ambiguity appears in the activity log, including the first upload. Actual provider-reconstruction/device validation remains pending. |
| AC64 | partial / pending | Reusable production/sandbox environments exist in protocol/CLI and separate packages compile. No test receiver was deployed; isolated storage/service/VPN physical acceptance remains pending. |
