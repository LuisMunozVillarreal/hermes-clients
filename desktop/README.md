# Hermes Clients desktop

Drag the title bar to move a window. Open the menu at the left for **Settings…** (Ctrl+, or Cmd+, on Mac), chat activity, downloads and pinning. Use the arrow keys to move through the menu and Escape to close it. The operating system handles the window buttons.

From `desktop/` with Node 22.12 or later, run `npm ci` and then `npm start`. In **Connections**, enter the Hermes server address and access token. Chats opens once connected. Desktop does not use browser cookies. The gateway must have the Hermes Clients plugin enabled and allow `bridge://app` as an exact CORS origin on `/api/plugins/hermes-clients/v1`. Each window signs in separately. Starting at login does not sign you in.

If the issuer is unknown, compare the SHA-256 fingerprint with the server owner through another channel before selecting **Trust and connect**. Hermes Clients remembers that certificate for this HTTPS hostname and port only. It sends no token before approval. An expired certificate or wrong hostname is not eligible. If the certificate changes, verify the replacement first, then disconnect, select **Forget server and certificate** and reconnect. This never changes system trust.

Test with temporary certificates using `xvfb-run -a ./node_modules/.bin/electron trust-smoke.cjs` on Linux with OpenSSL.

## Upgrading

Hermes Clients uses the previous Electron profile in place when the new profile is absent or empty. This keeps certificate pins, voice preferences and drafts tied to the same `bridge://app` origin. If both profiles contain data, the app uses the new one without merging or deleting either. An explicit profile path stays separate.

Existing login and file manager shortcuts for this installation still work. Turn the corresponding tray setting off and back on to recreate them with the new name. The app will not install a duplicate over a conflicting previous shortcut.

## Live development

Quit Hermes Clients fully, including the tray, then run `npm run dev` instead of `npm start`. Edit the checkout or pull changes into it. The watcher does not run Git. No global development tools or separate server are needed.

- Saving an existing stylesheet in `web/` updates styles in place. Other renderer changes reload the window. Changes to Electron code in `desktop/` restart Electron.
- The development process keeps each connected Hermes Clients window's credentials in memory and restores its chat across automatic reloads and restarts. Disconnect or quit to clear them. Finish recordings before updating.
- Restart the command after changing the watcher itself. Run `npm ci` again when the lockfile changes. Gateway plugin changes are separate.

Electron Vite runs in middleware mode. The app still loads local files through `bridge://app`, not an HTTP port. Run `npm run smoke:dev` on an isolated display to exercise the update cycle with a test server fixture. On Linux use `xvfb-run -a npm run smoke:dev`.

## Quick actions

These global shortcuts work while Hermes Clients runs. The tray’s **Capture** menu flags shortcuts already claimed by the desktop. Use the menu action instead if one conflicts. Capture actions target the last focused window and need a connected workspace. They stage drafts, never press Send.

| Shortcut | Action |
| --- | --- |
| Ctrl+Alt+Space | Show the window and start a new draft. |
| Ctrl+Alt+V (default) | Hold the letter to record a voice draft. Release it to stop. A hold stops after two minutes at most. |
| Ctrl+Alt+T | Draft the clipboard text. On X11 the menu also offers the primary selection. |
| Ctrl+Alt+I | Attach a clipboard image. |
| Ctrl+Alt+O | Choose local files. |
| Ctrl+Alt+S | Attach a screenshot of the display under the pointer. A desktop portal may ask you to select a source. |
| Ctrl+Alt+R | Select a region on a still preview of that display. Drag in either direction and release to attach only the crop. Escape or Close cancels. |

In the tray, choose **Desktop > Voice hold shortcut** to use Ctrl+Alt with V, M, B or H, or select **Off**. Hermes Clients saves the choice in its app profile. If another app already uses a new shortcut, Hermes Clients keeps the current one. Changing the shortcut stops an active hold. Voice hold needs `/usr/bin/python3` and libX11 on Debian X11, or Windows PowerShell with Add-Type available on Windows. The release helper runs only during a hold and checks only the selected letter's bit. It never logs input or installs a keyboard hook.

Use **Toggle always on top** to pin the current window. Adjust opacity under **Window** in the tray. On Debian, opacity needs X11, `xprop` and a compositor. Wayland does not expose release state or X11 opacity. Use the composer microphone there. Other global shortcuts depend on the desktop portal.

## Drag files out

Save a download in the workspace. Choose **Window > Drag downloaded files…** or the same tray command, then drag a filename into another app or file manager. The receiving app decides whether to copy or move the file.

The list shows up to ten recent completed downloads from that connected window, newest first. Disconnecting or reloading clears the list, not the saved files. Hermes Clients checks the saved file's identity and metadata again when you drag. Missing, changed, empty or linked files are unavailable. The isolated panel receives only filenames, never paths. The workspace cannot request a drag or access the full screen preview.

## Tray and settings

In a connected workspace, open **Settings** to change the Quick voice silence delay (3 seconds by default), manage notifications or edit and disconnect the current server under **Connections**. The delay survives reconnecting. The tray’s **Desktop** menu controls system integration and shortcuts.

The tray reports activity for the active window. Open **Chat activity and requests** for running tasks, approvals and questions or **Switch window** for individual window counts. Enable reply alerts in the workspace. Clicking a notification opens its chat in the originating connected window. OS notification policies and tray support apply. Windows may require an installed Start menu shortcut with the matching application ID for toasts.

**Keep running when the last window closes** hides that window until you reopen it. Choose **Quit** to end the session. Background and notification menu switches last for this run. **Start in tray at login** and **Add Send to Hermes Clients to file manager** are separate, persistent opt-ins for your account. Disable them before moving or deleting the app. They do not change default file associations.

- Windows: Startup and Explorer's Send To shortcuts under the roaming profile.
- Debian: XDG autostart, a desktop entry for Open With, Thunar Send To and Nautilus Scripts. Availability depends on the file manager. You may need to reopen it.

Send to Hermes Clients asks before reading files into a connected draft. Review the destination and attachments before sending. Desktop file actions accept up to ten regular, nonempty local files totaling at most 16 MiB per operation. The Hermes Clients plugin may impose additional limits.

## Checks

`npm test` uses temporary fixtures for file actions and desktop launchers. `npm run smoke` checks the local workspace in a fresh Electron profile, using a fake microphone. On Debian, `npm run smoke -- --xvfb` also tests X11 shortcut changes, clipboard, file forwarding, full and cropped screenshots, download dragging and window opacity inside a private Xvfb display. It intercepts `startDrag` rather than dropping into another app. It needs Xvfb, xauth, libXtst, xprop and Python 3. No gateway, credentials or live messages are required.
