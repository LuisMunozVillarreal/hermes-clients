# Hermes Clients

The [Android app](android/README.md) archives calls and SMS through a [private HTTPS receiver](receiver/README.md), with optional WireGuard routing.

Each client lives at the repository root. `desktop/` and `web/` are reserved for the desktop and browser clients. The Android project lives in `android/`. `docs/` contains the acceptance criteria and `android/tools/` contains the APK checks.

Run `make help` for build and test commands. The Android application IDs, receiver environment variables and `X-Bridge-Environment` header stay unchanged for compatibility with existing installations.
