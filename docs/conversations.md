# Conversations in Hermes

Open **Connections** on the sign-in screen. Once connected on desktop, use **Settings** to manage the server. Under **Hermes server**, enter the **Server address** (the root HTTPS URL) and **Access token**. The app saves the address, not the foreground token. After a failed desktop connection, you can retry with the same token until you edit the address, forget it or close the window. Return to **Connections** to edit the address, disconnect or forget it. On Android, **Calls & SMS** connects to its own receiver with separate credentials, even when disconnected from Hermes.

After connecting, Hermes Clients opens **Conversations**. Select a conversation to continue it or choose **New conversation**. Android uses Kotlin and native Android views. Web and desktop share a separate browser interface that keeps the list beside the chat on wide screens. The `hermes-clients` plugin runs in the gateway's Webapp. It reads the active profile's history and uses Hermes's session authority for new turns, live controls and events. There is no second conversation service, listening port or upstream API key. It doesn't sign in to Discord, mirror your input into Discord or fork a conversation to get around a refusal. Hermes decides which sessions can resume. Only an explicit new conversation or branch asks for a new ID.

Conversations does not use the calls/SMS receiver or its credentials. Recording a voice note does not enable live calls or background microphone capture.

## Desktop Coordinator

Select **Coordinator** beside **Chats** on desktop. This replaces the chat list with active workers and notices. A single coordinator session handles messages. Its numbered topics are native Kanban tasks created in this workspace's profile, not imported chats or Discord threads. Install the matching plugin and keep the native Kanban dispatcher enabled for execution.

Choose **New topic** to save a plan in triage, or check **Start immediately** to queue it. You can also say “Create a topic: review the build” and later “Start topic one”. **Steer** sends a message to the coordinator and adds a task comment. A comment is not a guaranteed live interruption. Refer back with “Regarding topic 1, version 2…” or “Regarding message 7…”. The coordinator receives a fresh, bounded board summary with each message.

**Pin for reading** freezes the current version. Changes appear underneath it until **Mark read** releases the pin. If updates arrived, the newest version is unread. Earlier versions remain in history. New progress, status, blocker and result labels replace superseded facts. Free-form notes aren't automatically fact-checked.

**Send as I speak** keeps the microphone open until stopped or you leave the view. Four seconds of silence after speech sends a segment. Wait for pending sends before leaving. Voice messages require server transcription; the numbered log keeps the text. Busy-turn steering uses the transcript rather than a second audio attachment.

## Install the Webapp plugin

Use a trusted single-owner gateway Webapp with session authority and durable admission, not a standalone dashboard. Use the launch profile only. This plugin needs `plugins.isolation: in_process` (the default on the tested build); an isolated plugin host has neither the authority nor a streaming response path. Do not change isolation for unrelated plugins just to enable Hermes Clients. No core patch is required.

From the repository root, with the intended Hermes installation on PATH and `HERMES_HOME` pointing at the installation's plugin root (default `~/.hermes`):

```sh
python3 tools/package_plugin.py "${HERMES_HOME:-$HOME/.hermes}/plugins/hermes-clients"
hermes plugins enable hermes-clients
hermes plugins info hermes-clients
```

The packager creates a new directory and refuses to overwrite one. For upgrades stage a fresh copy outside the plugins directory, then replace the installed code while stopped. Restart the gateway after installing, upgrading or disabling the plugin: streaming and scheduled delivery use the Webapp lifespan. To remove it, disable `hermes-clients`, restart and remove only its code directory. Keep the data directory separate.

- **Connection:** use the existing [Hermes Webapp sign-in](https://hermesagent.com/docs/user-guide/features/webapp-auth) over trusted private HTTPS, e.g. over WireGuard. Use the root of a dedicated origin. If already using a reverse proxy, pass through the Webapp routes, allow 32 MiB uploads and disable buffering for `/api/plugins/hermes-clients/v1/events`. No other port or API server is needed for Workspace. The archive receiver's private tunnel is not a general-purpose proxy.
- **Browser:** sign in to the Webapp with an interactive provider, then select **Conversations** or bookmark `/api/plugins/hermes-clients/ui/workspace.html` on the same origin. Hermes Clients uses the current Webapp session automatically. A token-only deployment has no browser login page that can authorize the initial HTML request.
- **Private certificates:** Desktop and Android can remember an unknown issuer’s server certificate for a specific HTTPS host and port. Verify the displayed SHA-256 fingerprint independently before accepting. A replacement blocks reconnection until you remove the old trust in Connections. Approval is local to Hermes Clients on that device, not the browser or system.
- **Desktop and Android:** use a bearer accepted by the Hermes server, such as a provisioned deployment session token. Do not paste a browser cookie here. The Webapp checks owner access, not a restricted client role. Use only trusted devices; revoking or rotating a shared token affects every device using it. No automatic bearer refresh. Android sends authenticated HTTPS requests directly with OkHttp. The plugin still accepts `bridge://app` for desktop and `https://appassets.androidplatform.net` for older Android builds.
- **Storage:** `HERMES_CLIENTS_DATA` defaults to `hermes-clients` inside the active profile home. Use an absolute private directory (0700) outside the web root for one profile only. On upgrade, disable the previous plugin before restarting. The new plugin moves the previous default data directory on startup. If both directories exist, choose the correct one explicitly. For custom storage, set the new variable to the existing absolute path. Never run two writers. It holds titles, read markers, reactions, bookmarks, folders, delivery receipts, scheduled messages, attachments and recorded-note transcriptions, not a second copy of chat history. Saved files have no automatic expiry.
- **Optional files:** `HERMES_CLIENTS_ARTIFACT_ROOTS` is a colon-separated list of dedicated absolute output directories. By default generated files on the host are not shared. Eligible files linked in assistant messages are copied to private storage for download. Never allow the entire home or profile. PDF page previews use Poppler's `pdftoppm`. Voice notes use the configured Hermes transcription backend.

Disconnect clears the window's in-memory token, not the Webapp login. Sign out of Hermes separately. Clearing site data removes local drafts, queued files and preferences; do not do that while a message is waiting to send.

- **Desktop:** use Node 22.12+ and run `npm ci` then `npm start` in `desktop`. See [desktop controls](../desktop/README.md) for the tray, shortcuts, clipboard, screenshots and opt-in file-manager and login integration. Wayland limits global key release and opacity.
- **Android:** build `android/gradlew -p android assembleSandboxDebug` using the [Android toolchain](../README.md). Launch Hermes Clients and unlock Conversations with biometrics or your device PIN, pattern or password. **Calls & SMS** is available on both the connection screen and the conversation list. Without a device lock, Hermes Clients opens the phone archive instead. The share sheet stages content for review. Launcher shortcuts and the Quick Settings tile provide quick access. Voice notes require microphone consent and an active signed-in workspace.
- **Alerts:** enable them in **Settings** on the conversation list. Web and desktop need an open workspace. Two falling notes mean a chat is ready for review. Three rising notes mean a question or approval needs your answer. Android can keep a separate Keystore-encrypted Webapp credential for its opt-in foreground listener. It uses authenticated server-sent events over HTTPS, not Firebase. It supports inline replies, unlocked approval review and a task widget. Turning off alerts stops background access. Disconnecting the chat alone does not. No automatic restart after a reboot. Network restrictions and Android power management can delay alerts.

## Optional Discord coordinator

Hermes Clients also ships the [coordinator skill](../plugin/skills/coordinator-mode/SKILL.md) and a local Kanban helper. They do not add a client screen or mirror conversations. By default Hermes Clients registers neither the skill nor the coordinator hook. To opt in, use the default Hermes profile with Discord, the default Kanban board, the native dispatcher and notification delivery configured. The gateway must support `register_skill`, `pre_llm_call` and native Kanban subscriptions.

Create `bridge-coordinator.json` in the active Hermes home, **outside** the repository and plugin directory. Restrict it to the profile owner. Replace all four placeholders with decimal strings. The parent is the channel containing the thread, not the thread itself.

```json
{
  "owner_id": "<Discord user ID>",
  "thread_id": "<Discord thread ID>",
  "guild_id": "<Discord server ID>",
  "parent_chat_id": "<Discord parent channel ID>"
}
```

If migrating, stop the gateway before switching. Disable the old `thread-coordinator` plugin and move its directory and the old unqualified `skills/coordinator-mode` directory outside discovery paths. Stage and install the single `hermes-clients` package as described above. Keep the same route, profile and board. Existing subscriptions and message keys still apply. Do not recreate cards or enable both hooks. Start the gateway with Hermes Clients enabled. Restart after changing the route or removing the file to opt out. Disabling coordination does not cancel tasks or remove their native subscriptions.

Only the configured owner's Discord thread gets the `hermes-clients:coordinator-mode` prompt and a fresh digest each turn, including after compaction. Workers and delegated sessions do not. The digest uses native notification subscriptions, not session IDs. To check without starting work, run the following with the same profile and Python environment that can import Hermes:

```sh
python "${HERMES_HOME:-$HOME/.hermes}/plugins/hermes-clients/manage.py" status
python "${HERMES_HOME:-$HOME/.hermes}/plugins/hermes-clients/manage.py" list
```

`list` includes IDs omitted from the digest. `start` accepts the skill's JSON request on stdin, assigns `default` and subscribes the thread to native task notifications. It is a local board write, not a way to test routing. Only the hook checks the active Discord session. Keep helper access private.

## Use and limits

- Above the chat list, **Chats** counts distinct chats matching the current filters and search. The live counts of unread messages, main agents, subagents and processes cover the whole workspace. Right-click a chat for its menu. Use the reply button on highlighted chats to see pending questions and approvals. Read markers sync between Hermes Clients on the same profile. Discord does not expose your personal read position to the bot. **Closed** includes manually closed chats, Hermes archives and confirmed Discord archives. **Discord archived** shows only confirmed Discord archives. The composer shows the model name and reasoning level, with a dash for unknown values. Select them to change settings.
- Type `/schedule` or `/quickvoice` in the composer. On desktop and web, select your preferred delivery mode beside Attach at any time. **Queue** (default) waits for the current turn to finish. **Steer** adds guidance to the current turn. **Interrupt** asks Hermes to stop and switch to the new message. The icon shows the saved selection for this account on this client. Idle sends still start a normal turn. The client also accepts `/queue`, `/steer` and `/interrupt` during a turn.
- On desktop and web, your messages can show 🕓 queued, 👀 processing, ✅ completed or ❌ failed. These reflect Hermes processing, not a copy of Discord reactions or a guarantee of delivery to Discord. Messages without a verified status show no icon.
- Expand tool calls to see their names, not arguments or results. Gateway recordings play inline when the plugin can verify and retrieve the original audio. Otherwise only the transcript or an attachment placeholder is available.
- Open, close, pin, rename, group, snooze or mark conversations unread without changing whether Hermes is working. On desktop, type to search titles and message text. Use **Advanced search** to narrow the search. History follows compression and rotation. Full-text search scans paged history rather than building another private index, so a large archive can take time. Unread tracking starts with the workspace, not the entire historical inbox.
- On desktop, right-click a message to access its actions. Reply, react, bookmark, edit and resend, copy or export selected messages, and open message links. These actions affect Hermes Clients, not Discord. Markdown includes tables, tasks, code, math, footnotes and supported Mermaid diagrams. Android shows source for unsupported math and diagrams, and displays HTML as inert text. Web and desktop default to static HTML previews. Their interactive mode allows CSS-driven controls, not arbitrary scripts or network access. PDF previews show one rendered page at a time. Word, Excel and PowerPoint previews extract text from DOCX, XLSX and PPTX files rather than reproducing the layout.
- On desktop and web, click the microphone once to record and again to send. You can pause, resume or cancel before sending. On Android, hold the microphone to stage a recording. Quick voice sends the recording automatically after speech followed by silence. Change the default three-second pause under **Settings** on desktop. Use Send now or Cancel to decide manually. Backgrounding attempts to save the interrupted clip as an unsent draft. Abrupt process death can lose an unfinished recording. Speech recognition uses the configured Hermes provider. Attach up to 16 files, 32 MiB each or 25 MiB for images. Platform share limits may be lower. Unsupported previews remain downloads.
- Web and desktop store drafts and pending sends in IndexedDB. Android uses private app storage scoped to the signed-in workspace. Before upgrading from a WebView build, finish pending sends and copy unsent drafts. Android cannot import that browser storage. Reconnect to drain offline messages. An upload needs the client process to remain available. A scheduled message accepted by the plugin can run with the client closed. If a send is uncertain, inspect the thread before retrying. Hermes Clients does not replay an ambiguous write. A queued receipt is not a completed answer.
- Use Activity to see work and requests across conversations. Available details include tools, agents, processes, model, reasoning effort, context and compression counts. Unknown values stay unknown. Process output is a tail, not a complete log. Only observed turns have reliable start times. The gateway may not report cost or past tool activity. An active reader suppresses duplicate reply alerts for that conversation.
- Use Ctrl+K or slash commands for gateway-supported actions, including model and reasoning settings. The gateway controls permissions. An attached viewer can list cron jobs but cannot change them on the tested gateway. A command that requires a different client action is not silently converted into a chat prompt. The client's own one-off scheduling is separate. While busy, queue a message or use steer or interrupt for text or transcribed voice. Queue other attachments separately.

## Verification

For the packaged coordinator, use a Hermes Python environment from the repository root. The tests use disposable homes and check the default board path before connecting. They need no Discord account or live dispatcher.

```sh
(
  sandbox=$(mktemp -d) || exit 1
  trap 'rm -rf "$sandbox"' EXIT
  unset HERMES_KANBAN_DB HERMES_KANBAN_TASK
  export HERMES_HOME="$sandbox" HERMES_KANBAN_HOME="$sandbox" HERMES_DISABLE_LAZY_INSTALLS=1
  python -B -m unittest discover -s tests/coordinator -v
)
```

From the repository root with Chrome, Node and `HERMES_REPO` pointing to the matching Hermes checkout including its Python environment and test fixtures:

```sh
(cd rich-build && npm ci --ignore-scripts)
(cd desktop && npm ci)
node --test --test-concurrency=2 desktop/*.test.cjs web/*.test.mjs rich-build/*.test.mjs tools/composer.browser.mjs
(cd desktop && npm run smoke -- --xvfb)
export HERMES_DISABLE_LAZY_INSTALLS=1 HERMES_CLIENTS_TEST_HERMES="$HERMES_REPO"
"$HERMES_REPO/venv/bin/python" -B -m unittest discover -s companion -t .
"$HERMES_REPO/venv/bin/python" -B tools/workspace_smoke.py
android/gradlew -p android --max-workers=2 test assembleDebug lintSandboxDebug lintProductionDebug
for flavor in production sandbox; do
  HERMES_CLIENTS_APK="android/app/build/outputs/apk/$flavor/debug/app-$flavor-debug.apk" python3 android/tools/test_apk_scope.py || exit 1
done
```

The browser smoke test uses two isolated contexts and disposable credentials, the packaged plugin, the real gateway Webapp mount, a test sign-in provider, the real history store and session authority, and a replacement for model inference. It checks the original Discord session identity, exactly one admission and a separate new conversation. It does not contact Discord, run a live model, verify Windows shell registration or qualify a physical Android device. Before moving ongoing work, check a noncritical conversation across real devices, including microphone, transcription, permissions, background notifications, reconnect and history after compression. Keep the existing interface available until those checks pass.
