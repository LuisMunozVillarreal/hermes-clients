"""Real receiver with test-only request counters and controlled upload failure and identity delay.

The control is a host filesystem flag, never an unauthenticated HTTP endpoint.
No bearer value, request body, or production data is logged.
"""
import asyncio
import json
import os
from pathlib import Path
import time

from call_log_receiver.main import build_app

state = Path(os.environ['BRIDGE_ACCEPTANCE_STATE'])
receiver = build_app(os.environ['BRIDGE_ACCEPTANCE_TOKEN'],
                     archive_path=state / 'archive.sqlite', environment='sandbox')


async def app(scope, receive, send):
    if scope['type'] != 'http':
        return await receiver(scope, receive, send)
    path = scope['path']
    phase_file = state / 'phase'
    phase = phase_file.read_text() if phase_file.exists() else 'setup'
    held = path == '/archive' and (state / 'hold-identity').exists()
    if held:
        (state / 'identity-held').touch()
        # Bounded and longer than the UI cancellation journey, but no upload is held.
        deadline = time.monotonic() + 90
        while (state / 'hold-identity').exists() and time.monotonic() < deadline:
            await asyncio.sleep(0.1)

    async def counted_send(message):
        if message['type'] == 'http.response.start':
            with (state / 'requests.jsonl').open('a') as log:
                log.write(json.dumps({'path': path, 'status': message['status'], 'phase': phase}) + '\n')
        await send(message)

    if phase == '12-existing-vpn-unavailable' and path == '/archive':
        await counted_send({'type': 'http.response.start', 'status': 503})
        await counted_send({'type': 'http.response.body', 'body': b''})
        return
    if phase == '04-sync' and path == '/batches' and scope['method'] == 'POST':
        try:
            (state / 'fail-first-upload').unlink()  # Only one request can consume the flag.
        except FileNotFoundError:
            pass
        else:
            await counted_send({'type': 'http.response.start', 'status': 503})
            await counted_send({'type': 'http.response.body', 'body': b''})
            return
    await receiver(scope, receive, counted_send)
    if held:
        # Completion is distinct from entering the hold or merely deleting its flag.
        (state / 'identity-released').touch()
