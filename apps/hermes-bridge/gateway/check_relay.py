"""Local receiver to gateway contract check. Pass a synthetic M4A, never a personal note."""
import asyncio
from pathlib import Path
import secrets
import sys
import tempfile
from types import SimpleNamespace
from unittest.mock import AsyncMock, Mock, patch
from uuid import uuid4

from aiohttp.test_utils import TestServer
import httpx
from call_log_receiver.main import build_app
from talk_bridge import application


async def check(directory, audio):
    phone, plugin, archive = (secrets.token_hex(32) for _ in range(3))
    thread = SimpleNamespace(id=222222222222222222, add_user=AsyncMock(), send=AsyncMock(return_value=SimpleNamespace(id=333)))
    channel = SimpleNamespace(guild=SimpleNamespace(id=555), create_thread=AsyncMock(return_value=thread))
    bot = Mock()
    bot.get_channel.return_value = channel
    adapter = Mock()
    adapter.handle_message = AsyncMock(side_effect=lambda e: setattr(e, '_gateway_accepted', True))
    stt = Mock(return_value='Synthetic note')
    app = application(bot, adapter, plugin, 111, 444, directory, stt)
    async with TestServer(app, host='127.0.0.1') as server:
        with patch.dict('os.environ', VOICE_NOTE_TOKEN=phone, VOICE_NOTE_PLUGIN_TOKEN=plugin,
                        VOICE_NOTE_PLUGIN_PORT=str(server.port)):
            receiver = build_app(archive, directory / 'snapshot.json')
        async with httpx.AsyncClient(transport=httpx.ASGITransport(app=receiver), base_url='https://example.com') as client:
            note = str(uuid4())
            for _ in range(2):
                response = await client.post('/v1/voice-notes/' + note, content=audio, headers={
                    'Authorization': 'Bearer ' + phone, 'Content-Type': 'audio/mp4'})
                response.raise_for_status()
                assert response.json() == {'id': note, 'thread_id': '222222222222222222'}
        stt.assert_called_once_with(audio)
        adapter.handle_message.assert_awaited_once()
        thread.send.assert_awaited_once()
        assert thread.send.call_args.kwargs['file'].fp.getvalue() == audio
        print(f'{len(audio)} bytes preserved, two uploads, one Discord submission and one gateway turn at test boundaries')


if __name__ == '__main__':
    with tempfile.TemporaryDirectory() as tmp:
        asyncio.run(check(Path(tmp), Path(sys.argv[1]).read_bytes()))
