# Talk to Hermes

Open the separate Talk to Hermes icon to record a single message. Grant microphone access on first use. After speech, the panel counts down during silence. Resume speaking to reset it or use Send now or Cancel. Adjust the delay in Hermes Clients, initially three seconds. This does not replace the system assistant.

## Private setup

Use a single Discord gateway and receiver on the same host and network namespace. The receiver alone cannot start conversations. Use a gateway with `register_platform_handler`, `spawn_task`, the Discord adapter and configured speech transcription. Install the `talk_bridge` directory as the `talk-bridge` plugin in the intended Hermes profile and enable it. No Hermes core changes are required.

- Configure `VOICE_NOTE_OWNER_ID` in the gateway as the authorized Discord user and `VOICE_NOTE_CHANNEL_ID` as the intended private server's text channel. The bot needs permission to create public threads there, add the owner, send in threads and attach files. Everyone who can see those public threads can see the note. Discord notification settings still apply.
- Configure both services with the same `VOICE_NOTE_PLUGIN_PORT` and `VOICE_NOTE_PLUGIN_TOKEN`. Use a new random secret of at least 32 ASCII characters. The plugin listens only on IPv4 loopback. Do not expose the plugin port to the network.
- Configure the receiver and phone with a different random `VOICE_NOTE_TOKEN`. Keep both secrets separate from archive credentials. Anyone with this phone credential and network access can submit requests as the configured owner. Revoke it at the receiver if the phone is lost. Never put gateway credentials on the phone.
- Restart the configured services for activation. Use the existing private HTTPS receiver address. Test with a harmless phrase and check for one thread, the original M4A, transcript and a reply. Verify that a follow-up in Discord continues the same conversation.

The plugin transcribes with the gateway's speech provider. It names the thread from the opening words, mentions the owner, posts the recording and transcript as the bot and submits the text to the Discord adapter. Long transcripts are attached. Acknowledgement means the adapter accepted the turn, not that the model finished. Discord and Hermes retain their normal conversation history. The temporary transcription file closes after transcription. The gateway keeps per-note IDs, destination, digest and delivery progress under its profile's `state/talk-bridge` to resume retries. Do not remove receipts while retries are pending. A crash between a remote action and its local receipt can repeat that action.

The receiver and the loopback listener both use `POST /voice-notes/{uuid}`.
See the [receiver contract](../receiver/README.md#optional-voice-notes) for upload limits and retries.

## Local checks

From the repository root, use a Hermes runtime with Discord support and aiohttp. Run the [receiver setup](../receiver/README.md#installation-and-tests) with the same Python major and minor version. The relay command loads those dependencies for this process only. The tests use temporary storage and a loopback listener. They do not contact Discord or a transcription provider.

```bash
python -m unittest discover -s gateway
clip=$(mktemp --suffix=.m4a)
ffmpeg -y -loglevel error -f lavfi -i 'sine=frequency=440:duration=1' -c:a aac "$clip"
deps=$(receiver/.venv/bin/python -c 'import sysconfig; print(sysconfig.get_path("purelib"))')
PYTHONPATH="receiver/src:$deps${PYTHONPATH:+:$PYTHONPATH}" python gateway/check_relay.py "$clip"
rm -f "$clip"
```

The relay check uploads the same synthetic recording twice. It verifies that the plugin receives the original bytes and submits one Discord message and one gateway turn at the mocked boundaries.
