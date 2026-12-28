# Approved Hermes Clients behaviour

Implementation authorized by user message [private reference removed]. This supersedes the earlier specification-only restrictions. Scope is Q1–Q64, Android and receiver, local commits and verification only. No voice, deployment, phone installation/mutation, push, PR or upload is authorized. Detailed styling stays in the separate design thread.

## Final decision addendum

- Q63 / D1: Approved. Merge/update only with reliable identity or proven linkage. Preserve uncertain observations separately and flag ambiguity rather than risk silently merging genuine records. Do not promise universal duplicate-free recovery after provider reconstruction.
- Q64 / D2: Approved. Use a persistent side-by-side testing app and reusable isolated test receiver, with separate credentials/storage and no intentional displacement of a production VPN. The same phone records may be used. No server per branch is required. Deployment and isolation verification remain implementation gates.
- AC63: Exercise changed-ID restore and ambiguous draft-to-sent fixtures. Proven identities update; uncertain observations remain separate with an explicit ambiguity indication, without silently merging distinct records.
- AC64: Verify the reusable test receiver and testing app reject wrong-environment access, isolate production storage/service changes, and respect a competing production VPN.
- Approval source: user message [private reference removed]
- Consolidated specification and implementation are now approved.

## 2. Corrections that take precedence

| Earlier interpretation | Authoritative behaviour |
|---|---|
| Q5 suggested an automatic-use enable/disable option. | Q6–Q7 reject it. There is no fallback toggle and no manual connect control. Saving valid VPN configuration makes it eligible for the next operation, subject to consent and platform admission. |
| A saved/connected tunnel is the same thing as automatic eligibility. | Configuration, Android permission, current tunnel state and receiver reachability are distinct facts. |
| Q33 suggested resetting progress on receiver change. | Q36–Q37 replace this. Authenticate and reconcile server-held records on every sync, including after changing receiver or reinstalling. Token replacement for the same receiver does not reset progress. |
| Q36 left Save versus upload unclear. | Q41 settles it. Receiver Save authenticates and reconciles only. Upload occurs on a later explicit sync or hourly attempt. |
| The Synced page shows the latest payload or the whole archive. | Q18, Q43 and Q56 require multiple recent attempts and their deltas, retained locally for 30 days. It is not a full server archive browser. |
| SMS history means an unlimited server-side version log. | Q61 requires the latest known state per SMS record. Local attempt history retains changes for 30 days. |
| Side-by-side apps alone make testing safe. | Q55 requires no damage to production data or service. Package separation is necessary but insufficient. The backend and VPN need isolation too. |
| Interview answers alone did not authorize coding. | Consolidated implementation was separately authorized in message [private reference removed]. |

## 3. Product and data contract

### 3.1 Normal use

Configure the receiver once, grant either or both data permissions, and configure the private VPN only if the current route cannot reach the receiver. The app then attempts sync approximately hourly over Wi-Fi or cellular. Android controls actual execution time. There is no Wi-Fi-only switch.

The user normally opens the app to inspect current work, last successful sync per category, fix a blocker, inspect recent history, or select Sync now. Successful automatic sync is quiet. Active background work has progress and Cancel where the platform permits notifications. Failures follow the notification rules in section 5.

### 3.2 Calls

Upload individual call records, including unnamed, unknown and withheld-number calls. Do not aggregate by contact name. Preserve a number when available, an optional cached/current contact label, time, direction and duration. A missing number or name does not make a call invalid.

Contacts permission is optional enrichment for records already being synced. Do not upload an address book. Denial does not block either category. Cached labels may be stale; a cached label must not be represented as a verified current contact name.

### 3.3 SMS

Sync all SMS records exposed by the permitted provider, including received, sent, outbox, failed, queued and draft records. Preserve actual message state separately from direction. Drafts are unsent. Delivery status must not be inferred from outgoing direction or from lack of a delivery report. Include the message content and available address, time, read state and optional contact label. Drafts without a recipient need representation rather than silent exclusion.

The receiver keeps the latest known state of an identified SMS record, rather than an unlimited archive of every edit. A changed Android row ID does not itself prove that a draft and a later sent row are the same message. Section 9 describes the unresolved identity boundary.

### 3.4 Archive versus local history

Initial sync covers all available permitted source history, in bounded, cancellable batches. There is no total 500-record limit and no 30-day source-history cutoff. Provider or installer restrictions must be reported honestly.

The server archive retains records deleted from the phone. An empty read, permission revocation or category read failure must never instruct the receiver to delete archived records. The app has no server-delete action.

Local History contains attempts and their acknowledged changes for the last 30 days. It is encrypted automatically with Android Keystore and requires no additional login. Clearing it is local-only. Historical acknowledgements describe what the receiver accepted at that time; a subsequent server backup restore does not rewrite history to pretend those acknowledgements never happened.

## 4. Screens and workflows

### 4.1 Navigation

The top-level destinations are Home, History and Settings. Preserve the selected destination across rotation and ordinary activity recreation. Follow system light/dark mode. Colour and detailed visual styling remain outside this review.

Settings contains separate destinations for Receiver, VPN, Permissions and Help/About, with separate editors rather than one persistent connection form. Short contextual help is appropriate. Do not put the unsolicited "How private VPN works" tutorial back into the operational VPN page.

### 4.2 Home

Home shows:

- Current operation and stage, including queued, reading, reconciling, uploading, retry waiting, cancelling and stopping the owned connection where applicable.
- Last confirmed successful sync for Calls and SMS separately.
- Category readiness and actionable problems, including unavailable provider access, rejected authentication and unavailable local encrypted state.
- Sync now while idle and Cancel while work is active, including automatic work. Do not offer two concurrently active upload attempts.
- A concise setup checklist during incomplete setup. Receiver, data permissions and notifications are visible; VPN appears only when needed, and Contacts is optional. Its exact mockup is provisional.

Never equate "no successful sync yet", "previous attempt failed" and "up to date". A no-delta attempt is logged as Up to date only for categories actually read and reconciled. Missing or unreadable categories remain explicit.

### 4.3 History list and attempt detail

List attempts newest first. Support Calls/SMS filters, outcome filters and search by names/numbers contained in retained details. Each entry identifies time, trigger, destination, outcome and per-category counts. Outcomes include successful, up to date, partial, failed and cancelled, with interrupted work distinguished when the system ended it.

An attempt detail contains a summary and separate Calls, SMS and Activity log sections. Show actual receiver-acknowledged records, timestamps and operation events. Do not present a local preview or merely transmitted bytes as acknowledged data. Show confirmed progress separately from remaining, skipped and uncertain work. If remaining records cannot yet be counted, say that the count is unknown rather than inventing a total.

Retry remaining creates a new attempt, reconciles first and preserves the earlier attempt. It cannot start alongside another active operation. Records already present on the receiver are not falsely counted as newly uploaded. When a lost acknowledgement is later resolved, record the recovery explicitly rather than silently changing the original outcome or double-counting a new upload.

### 4.4 Receiver saved view and editor

The saved view shows the committed origin, that a token is stored, and validation/reachability status. It has Edit and Test actions. The token is masked and is not replaced merely because an editor field is blank. Test always uses saved configuration, not a half-edited draft. Candidate validation on Save is a separate operation.

The editor supports manual origin/token entry. No new browser or password login is introduced. Cancel or leaving without saving keeps the committed configuration authoritative. Background work never reads a draft.

Saving a candidate follows this sequence:

1. Validate origin and token syntax and preserve the stored token if the user did not replace it.
2. If a connection-changing operation is active, confirm cancellation and await full stop before changing connection authority. Merely opening or editing fields does not interrupt work.
3. Confirm a destination change. Prior history stays labelled with its original destination.
4. Authenticate the candidate through the agreed route policy and read/reconcile its server progress without uploading records.
5. Commit the candidate atomically only after successful validation and reconciliation. Return to the saved view with pending sync visible.
6. On failure, keep the former saved configuration and the draft. First-time setup remains incomplete.

A token rotation for the same authenticated receiver must not reset server progress. The server's logical archive identity should distinguish a destination change from a token change or address alias; the exact protocol is a recommendation, not an implemented capability.

Save does not trigger an immediate upload by accidentally scheduling newly created periodic work. A concurrently due old operation must not bypass the candidate-commit barrier. The next eligible explicit or scheduled attempt uses the new committed configuration and reconciles again.

### 4.5 VPN saved view, editor and import

With no configuration, show Create and Import. With a saved configuration, show current values and Edit. Display private and preshared keys masked, with explicit Show/Hide in the editor. Preserve each key unless the user deliberately changes it. Opening the saved view or editor does not connect, disconnect or cancel work.

Editor drafts survive rotation and switching apps in memory. Do not put secrets in saved-state bundles, autofill or persistent draft storage. Process death discards the draft and leaves the previous durable configuration intact. Back/Cancel with changed fields asks before discarding. A successful Save returns to the saved view with updated values.

Validate imports before asking to replace an existing configuration and before interrupting active work. Invalid imports preserve both the old configuration and current work. A valid replacement requires confirmation. If applying an edit, replacement or deletion would affect owned active work, confirm cancellation and await stop before committing the mutation. A stop timeout must block mutation, not count as successful teardown.

Saving does not connect. The first valid saved tunnel initiates the foreground Android-consent workflow if no competing VPN is active. Never call prepare while an external VPN is observed or from unattended work. If consent is denied, revoked, deferred because of another VPN, or otherwise unavailable, retain the saved tunnel and show a permission-required action. There is no separate re-enable step after a later edit. Requesting permission is not a manual connection toggle.

Deleting configuration requires confirmation, stops only owned work and its owned tunnel, then deletes VPN configuration. Receiver origin/token remain saved. Never stop or delete another app's VPN.

### 4.6 First-setup dependency, without a deadlock

Receiver validation may require a private route before a receiver can be saved. VPN creation, import, local save and Android consent must therefore be available without a saved receiver. This follows from Q11 and Q38; it is not a new setup choice.

The setup workflow must allow the user to retain an in-memory receiver draft, open VPN setup, save a valid tunnel without testing the receiver, grant consent where allowed, return and retry candidate Receiver Save. Candidate validation passes its own origin/token to the route policy. It cannot depend on `loadForSync()` returning already-saved receiver credentials. No phone data is uploaded during either save.

If another VPN is active and candidate authentication fails, show that conflict and do not displace it. The user can change that external VPN themselves and retry. The app must not resolve the setup problem by silently persisting unvalidated receiver credentials or silently taking over the VPN.

### 4.7 Status and diagnostics

Maintain two distinct status models:

- VPN: not configured, disconnected, connecting, connected, disconnecting, with separate permission/configuration blockers.
- Service: not checked, checking, reachable, cannot connect, with the check timestamp and reason category.

Refresh from actual operation, network and lifecycle observations. Invalidate stale reachability after relevant network/configuration changes. A historical successful check is not a guarantee that the service is currently reachable. Passive observation must not become a hidden manual-connect feature or repeatedly bring up an idle owned tunnel. Refresh cadence and safe probing are engineering details to validate.

Test is a diagnostic action and never uploads phone records. Cancel is visible while Test or sync is active. Diagnostic export contains stages, counts, timestamps and allowlisted error enums only. It excludes tokens, keys, private origins, network/tunnel identifiers, names, numbers, message bodies, raw exceptions and server response bodies. Detailed private history and copyable diagnostics are separate representations.

## 5. Operation lifecycle and notifications

### 5.1 Route policy for sync, Test and candidate validation

1. Authenticate the service over the current Android network, including a currently usable external VPN.
2. If authentication succeeds, use that network without changing VPN ownership.
3. If it fails and any competing VPN is connected, or ownership is uncertain, fail with actionable guidance. Do not try embedded fallback or send commands to the competing VPN.
4. If no competing VPN exists, use the saved owned embedded VPN when its configuration, consent and platform admission permit it. Authenticate again before transmitting data.
5. Report missing configuration, missing/revoked permission and admission failures distinctly.
6. Release the owned VPN at the end of success, failure, cancellation or interrupted cleanup. Do not tear down an external VPN used by the operation.

Bind DNS and sockets to the selected network and handle handoffs. Use an operation-owned connection lease or equivalent to avoid one operation disconnecting a tunnel another operation still needs. A shared admission/cancellation coordinator is a recommendation for enforcing this across sync, Test and saves.

Android does not offer an atomic "check all other VPNs, then prepare/establish only if none changed" transaction. Checks can prevent intentional replacement of an observed VPN, but cannot guarantee zero cross-app displacement under simultaneous actions. Preserve this limitation in acceptance evidence and concise Help. Do not promise that an in-process mutex eliminates it.

### 5.2 Sync lifecycle

Every admitted manual, scheduled or Retry remaining attempt is durably identifiable and has its trigger, destination and outcome. A user-started attempt that fails preflight still has a failure record. Do not create fictional scheduled-at-exact-time attempts when Android did not execute work.

Each attempt authenticates and reconciles server state before deciding what to send. Reconciliation must detect missing older records, changed older records, acknowledgement loss and server rollback. A latest timestamp or count alone cannot satisfy this.

Read permitted categories independently. One category's read failure must not stop the other category. Report partial completion. Validate records individually, skip malformed records with inspectable safe reason codes, and continue valid records. Never report skipped work as fully complete. Do not silently truncate record contents to satisfy a transport bound.

Send bounded batches with idempotent acknowledgements. Commit confirmed local progress only from verified acknowledgement. Retry temporary failures with backoff and a finite exhaustion policy. Permanent failures require a fix. A lost HTTP acknowledgement must not duplicate server records on retry. Do not advance the acknowledged count for a batch whose acceptance is unknown.

Cancel stops new reads/uploads, cancels network activity, awaits owned cleanup, preserves confirmed progress and records the result. Already committed receiver data cannot be undone by cancelling the client. Any in-flight uncertain batch is reconciled on the next attempt. Cancellation does not immediately reschedule itself. A later explicit or hourly attempt resumes from reconciled state.

Continue while the screen is off or the user switches apps where Android allows it. On quota limits, process death, revocation or system interruption, report interruption honestly and resume durably. This is not an uninterrupted-execution guarantee.

### 5.3 Notifications

- Notify actionable background problems immediately when detected.
- Notify transient failures only after the retry policy is exhausted.
- Maintain one updating notification per unresolved issue, rather than one per retry. Clear it when resolved.
- Tap opens the relevant configuration, permission or history destination.
- Do not include phone data, secrets or private origins.
- Successful automatic sync produces no success alert.
- Active-work progress is separate from an error alert and includes Cancel when platform-visible.
- Notification denial produces an explanation, not repeated prompts. Permit work where Android permits it. A genuine VPN-specific notification/admission blocker must be explained accurately.

Android documentation explicitly says POST_NOTIFICATIONS permission is not required merely to launch a foreground service, although the service must supply a notification. With denial, foreground-service notices can appear in Task Manager rather than the notification drawer. The current code's blanket owned-VPN notification gate is an application policy, not proof of a universal Android requirement. Validate the exact service and OEM constraints before preserving or removing that gate.

## 6. Acceptance criteria, traceable to every decision

These are the acceptance contract. Execution evidence is recorded in acceptance-ledger.md, not inferred from this table. Each AC maps to the same-numbered Q. Later corrections are explicit.

| ID | Decision | Acceptance test |
|---|---|---|
| AC01 | Q1 | Save a tunnel, leave and reopen VPN settings. Show saved values and Edit. A fresh install instead shows Create/Import. |
| AC02 | Q2 | Inspect the VPN operational page. The unsolicited "How private VPN works" tutorial block is absent. Help remains separately available. |
| AC03 | Q3 | Edit and Save returns to the updated saved view. Back/Cancel with changed fields prompts to discard; accepting discard leaves durable values unchanged. |
| AC04 | Q4 | Private/PSK fields are masked, support explicit Show/Hide and survive an unrelated-field edit unchanged. Blank-preserve behaviour never generates a replacement key. |
| AC05 | Q5 | Demonstrate saved configuration, eligibility/permission and live tunnel state as separate facts. No superseded fallback toggle is retained. |
| AC06 | Q6 | On an authenticated current route, including an external VPN, sync/Test use that route and make no VPN ownership change. No enable/disable fallback option appears. |
| AC07 | Q7 | A failed current-route check with a competing VPN fails without intentional displacement. With none, saved owned fallback is attempted. Missing config/permission is explicit, and editing does not require re-enabling. |
| AC08 | Q8 | For success, failure and cancellation of sync/Test/candidate validation, await teardown of the owned tunnel. An external VPN remains untouched. Include failure after route resolution, not just startup failure. |
| AC09 | Q9 | Rotate/switch apps with an unsaved VPN draft and retain it in memory. Verify no secret in saved state. Kill the process and reopen to the last durable configuration, not a persisted secret draft. |
| AC10 | Q10 | Cancel deletion leaves everything unchanged. Confirm deletion during owned work waits for stop, removes VPN config and preserves receiver credentials. |
| AC11 | Q11 | First valid VPN Save reaches Android consent without connecting and without requiring a saved receiver. An observed external VPN prevents prepare. Denial retains config and exposes a permission action. |
| AC12 | Q12 | Viewing does not interrupt work. Applying an edit/delete during owned active work confirms cancellation, awaits full stop and only then mutates. Simulate cleanup timeout and verify no mutation. |
| AC13 | Q13 | Invalid import leaves configuration and active work intact. A valid import replacing an existing tunnel requires explicit confirmation before replacement. |
| AC14 | Q14 | Drive network and operation transitions. VPN and timestamped service states update independently without a Test tap. Stale reachability is invalidated; blocker actions open the right destination. |
| AC15 | Q15 | There is no manual connect toggle. Test is separate and uploads no data. Cancel is visible while Test or sync is active. |
| AC16 | Q16 | After one complete setup, scheduled Calls/SMS attempts run without repeated credential entry. Opening the app provides status/fix/Sync now rather than another setup flow. |
| AC17 | Q17 | Start automatic work and reopen Home. Show current work, per-category last success/readiness and Cancel. Idle shows Sync now. Background failures reach the issue notification policy. |
| AC18 | Q18 | Complete several different attempts and restart the app. History retains multiple entries, not only the latest receipt. |
| AC19 | Q19 | Manual and automatic success/failure/cancel cases record time, trigger, outcome and counts. Only acknowledged records appear as confirmed data; failed preflight and uncertain uploads cannot look successful. |
| AC20 | Q20 | Simulate immediate actionable and repeatedly transient failures. Only the former alerts immediately; retries update one issue notification, exhaustion alerts, resolution clears it and taps deep-link correctly without PII. |
| AC21 | Q21 | Inspect encrypted local history and advance the retention clock beyond 30 days. Expired details are removed. Clear history changes no server data or sync identity. |
| AC22 | Q22 | Install/use without an extra history login. Keystore encryption/decryption is automatic; transient Keystore unavailability preserves ciphertext and produces an honest error. |
| AC23 | Q23 | Read fixtures with repeated same-name calls, unnamed and withheld calls. Each call is retained separately with available number/label, time, direction and duration. |
| AC24 | Q24 | Initial sync of more than 500 records and records older than 30 days traverses every available valid record in bounded batches. Cancel during traversal and resume without a total-history cap. |
| AC25 | Q25 | Run Calls-only and SMS-only permissions, then revoke either. The permitted category still syncs, and the other category's remote archive remains unchanged. |
| AC26 | Q26 | Resume after a confirmed batch and after a lost acknowledgement. Reconcile and upsert changes idempotently without duplicating confirmed records. |
| AC27 | Q27 | Delete records from the phone and sync, including an empty permitted category. Previously archived receiver records remain. |
| AC28 | Q28 | Exercise inbox/sent/outbox/failed/queued/draft records and state changes. Drafts remain unsent; unavailable delivery state remains unknown rather than "delivered". |
| AC29 | Q29 | Inspect permissions, provider reads and payloads. No MMS, RCS, WhatsApp, recordings or Live Voice is included. |
| AC30 | Q30 | Verify approximate hourly scheduling under OS constraints on Wi-Fi and cellular plus Sync now. No exact-time promise is shown. |
| AC31 | Q31 | Fail a later batch after earlier acknowledgement. Show confirmed and remaining work, retry temporary errors with backoff, stop on permanent errors, and do not immediately restart after Cancel. |
| AC32 | Q32 | Saved Receiver shows origin/token status and Edit. Untouched token is preserved, Cancel leaves saved config authoritative, and Test ignores a dirty draft. |
| AC33 | Q33 corrected by Q36–Q37 | Change origin after confirmation and reconcile the authenticated target archive. Keep old history destination-labelled. Rotate only the token for the same receiver without resetting progress. |
| AC34 | Q34 | Deny Contacts and sync both categories. Existing data still syncs; granting it enriches only matching call/SMS labels, never uploads the whole address book. |
| AC35 | Q35 | Attempt a receiver change during manual and automatic work. Confirm cancellation and await stop before commit. Concurrent background work never consumes an editor draft. |
| AC36 | Q36 clarified by Q37/Q41 | Switch to a receiver with existing records. Save authenticates/reconciles without upload or blind reset; the next sync uses the reconciled archive. |
| AC37 | Q37 | Before every sync, reconcile. Remove an old server record without changing its maximum timestamp or count, change an old record, and restore an older server backup. Each discrepancy is detected. |
| AC38 | Q38 | Candidate Save authenticates and reads progress before commit. Failure retains prior config and draft; first-time failure stays incomplete. A VPN-only first setup completes without requiring an already-saved receiver. |
| AC39 | Q39 | Receiver setup uses manual origin/token fields. No browser sign-in or account-password flow is introduced. |
| AC40 | Q40 | A single logical phone works without a phone-management UI. Reinstall and production/testing identity tests do not collide; source-row identity is not assumed globally stable. See D1. |
| AC41 | Q41 | Capture requests during successful Receiver Save. There are authentication/progress reads but no record uploads, including no immediate periodic-run side effect. Pending sync is visible until a later eligible attempt. |
| AC42 | Q42 | Both metered cellular and Wi-Fi admit work. No Wi-Fi-only setting appears. |
| AC43 | Q43 | History sorts newest first, filters by category/outcome, searches retained names/numbers and opens actual acknowledged records with timestamps and an activity log. |
| AC44 | Q44 | Top-level navigation is Home, History and Settings, including restoration after recreation. |
| AC45 | Q45 | System light/dark changes apply to all screens. Behaviour/screen structure remain in this spec; no palettes or Stitch-generated design is treated as already approved. |
| AC46 | Q46 | Upgrade production and testing separately with their established signers. Preserve settings, keys, scheduling and history. Inject migration failure and verify no erase. Future signing retrieves reusable Bitwarden identities without permanent Hermes-held key copies. |
| AC47 | Q47 | Reinstall, re-enter receiver credentials and reconcile existing server progress without duplicate archive entries in supported identity cases. Local history/settings may be lost; remote data is retained. Ambiguous re-keyed source rows remain the explicit D1 boundary. |
| AC48 | Q48 | Fail one provider read and successfully read the other. Upload the working category and report partial completion, never replace the failed category with an empty snapshot. |
| AC49 | Q49 | Reconcile with no changes and record Up to date. Missing permissions/read failure/never-synced states cannot be mistaken for that result. |
| AC50 | Q50 | Screen-off/app-switch work exposes progress and Cancel where permitted. Interrupt the process/job and demonstrate durable recovery without claiming uninterrupted execution. |
| AC51 | Q51 | Deny notifications. Explain the effect once without repeat prompts; continue allowed work. An actual VPN-specific admission blocker is separately and accurately described. |
| AC52 | Q52 | Put malformed records between valid records. Sync the valid ones, report inspectable skipped reasons and partial/incomplete status without leaking message data into diagnostics. |
| AC53 | Q53 | Copy diagnostics containing sync/Test stages and counts. Inject sensitive fixture values into inputs/errors; none appear in export, only allowlisted enums and safe metadata. |
| AC54 | Q54 | Inspect every app action and request path. There is no server-delete/reset-archive action. |
| AC55 | Q55 | Install testing beside production and use the same permitted phone data against an isolated test destination. Wrong-environment credentials and destinations fail closed; production records, service and VPN remain protected. The final approach needs D2 approval and real verification. |
| AC56 | Q56 | History displays only retained attempt/delta details for the last 30 days, not a browsable copy of the full server archive. Archive retention itself is unaffected. |
| AC57 | Q57 | Open an attempt and see a summary with separate Calls, SMS and Activity log sections. |
| AC58 | Q58 | Settings links to Receiver, VPN, Permissions and Help/About, and configuration edits have their own editor flow. |
| AC59 | Q59 | Incomplete setup shows a short checklist with optional Contacts and VPN only when needed. A required VPN can be configured before receiver validation. Detailed mockup remains provisional. |
| AC60 | Q60 | Retry remaining creates a new attempt, reconciles and preserves prior history. Double taps and a simultaneous hourly job cannot create duplicate concurrent operations. |
| AC61 | Q61 | A known SMS identity changes state/content and the server updates its current representation. Local history records acknowledged changes for 30 days without requiring infinite server edit versions. Changed-ID ambiguity follows D1, not heuristic silent merging. |
| AC62 | Q62 | A successful automatic attempt creates history and updates Home but no success alert. Active progress and genuine problem notifications remain available. |
