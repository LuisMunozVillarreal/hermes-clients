# Hermes Clients

The [Android app](android/README.md) archives calls and SMS through a [private HTTPS receiver](receiver/README.md), with optional WireGuard routing.

Hermes opens to [Conversations](docs/conversations.md) on desktop, Android and web. All clients use the Hermes Clients plugin for history, new chats and replies.

- [Desktop](desktop/README.md): run `npm ci` in `desktop/`, then `npm run dev` for live updates or `npm start` for normal use.
- [Android](android/README.md): native Kotlin views, with build instructions in `android/` and APK checks in `android/tools/`.
- [Web](web/): shared renderer for the browser and desktop. See [gateway setup](docs/conversations.md).

Run `make help` for build and test commands. The Android application IDs, receiver environment variables and `X-Bridge-Environment` header stay unchanged for compatibility with existing installations.
