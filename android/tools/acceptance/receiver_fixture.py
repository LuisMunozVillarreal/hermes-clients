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

    # A deduplicated SQLite archive alone cannot prove that the app sent only
    # the new row. Count accepted batch entries without logging their contents.
    batch = bytearray()

    async def counted_receive():
        message = await receive()
        if path == '/batches' and message['type'] == 'http.request':
            batch.extend(message.get('body', b''))
        return message

    async def counted_send(message):
        if message['type'] == 'http.response.start':
            event = {'path': path, 'status': message['status'], 'phase': phase}
            if path == '/archive':
                device = dict(scope['headers']).get(b'x-bridge-device', b'').strip()
                event['device_get'] = scope['method'] == 'GET' and bool(device)
            if path == '/batches' and scope['method'] == 'POST' and message['status'] == 200:
                event['posted_records'] = len(json.loads(batch)['records'])
            with (state / 'requests.jsonl').open('a') as log:
                log.write(json.dumps(event) + '\n')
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
    await receiver(scope, counted_receive, counted_send)
    if held:
        # Completion is distinct from entering the hold or merely deleting its flag.
        (state / 'identity-released').touch()
