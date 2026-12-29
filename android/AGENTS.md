# Hermes Bridge development and acceptance

Load the `android-app-delivery` skill when available. These repository requirements also apply to agents without that skill.

## Required testing

- Update the relevant automated acceptance journeys whenever user-visible behavior changes. Keep UI Automator tests in `automation/src/main/java/com/lm3labs/automation` and receiver-side assertions aligned with actual behavior.
- Follow `docs/emulator-acceptance.md` for setup, commands, coverage and limitations. Run host guards with `python3 -m unittest discover -s tools/acceptance -v` from this directory.
- Keep Android unit tests, flavor-specific lint/build checks, APK scope checks and receiver tests passing. Emulator acceptance supplements these checks rather than replacing them.
- Use a fresh disposable emulator and synthetic records, never a personal phone or existing receiver archive. Exercise the installed APK through the UI and verify receiver outcomes; visible success text alone is insufficient.
- Record passing journeys and failure evidence as named MP4s. Validate actual decoding and test outcomes. Keep deliberate failure probes distinct from passing product tests.
- Preserve cancellation assertions after the held response is released and before restarting the process. Verify pending data does not upload until a separately requested sync.

## CI and delivery

- Use the standalone AndroidX UI Automator driver, not a required paid cloud service. GitHub Actions is the authoritative source of this workflow's tested APK and evidence; duplicate local builds and Drive uploads are not required.
- Retain APKs, videos and reports for seven days. Publish source identity, package, version, certificate and APK hash. Publish the exact installed and tested bytes without rebuilding or re-signing after acceptance.
- Never provide private signing credentials to ordinary PR jobs or put credentials in source, logs or artifacts. Preserve existing user application identities and signing certificates; allocate monotonically increasing user build codes against retained history.
- The public-test-signed `.ci` emulator flavor is a fixture, not a secure user distributable or an upgrade for the established `.testing` or production app. Do not present fixture acceptance as testing-signed delivery.
- Keep same-source package replacement distinct from historical upgrade validation. Report physical-device, live receiver, VPN and OEM lifecycle gaps explicitly.
- Check actual hosted results at the final PR SHA before delivery. Do not merge without owner authorization.
