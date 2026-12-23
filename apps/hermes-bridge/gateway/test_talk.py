import asyncio
import tempfile
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import AsyncMock, Mock
from uuid import uuid4

from aiohttp.test_utils import TestClient, TestServer
import talk_bridge as talk


class TalkTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.thread = SimpleNamespace(id=22, add_user=AsyncMock(), send=AsyncMock(return_value=SimpleNamespace(id=33)))
        self.channel = SimpleNamespace(id=11, guild=SimpleNamespace(id=55), create_thread=AsyncMock(return_value=self.thread))
        self.bot = Mock()
        self.bot.get_channel.side_effect = {11:self.channel, 22:self.thread}.get
        self.adapter = Mock()
        async def admit(event):
            event._gateway_accepted = True
        self.adapter.handle_message = AsyncMock(side_effect=admit)
        self.key = 'k' * 40
        self.note = str(uuid4())
        self.audio = b'\x00\x00\x00\x18ftypmp42' + bytes(50)
        self.stt = Mock(return_value='Can you check my diary?')
        self.client = TestClient(TestServer(talk.application(self.bot, self.adapter, self.key, 11, 44, Path(self.tmp.name), self.stt)))
        await self.client.start_server()
        self.addAsyncCleanup(self.client.close)

    async def post(self, token=None, audio=None):
        return await self.client.post('/v1/voice-notes/' + self.note, data=audio or self.audio,
                                      headers={'Authorization':'Bearer ' + (token or self.key), 'Content-Type':'audio/mp4'})

    async def test_one_thread_per_recording(self):
        responses = await asyncio.gather(self.post(), self.post())
        for response in responses:
            self.assertEqual(response.status, 200)
            self.assertEqual(await response.json(), {'id':self.note, 'thread_id':'22'})
        self.channel.create_thread.assert_awaited_once()
        self.assertEqual(self.channel.create_thread.call_args.kwargs['name'], self.stt.return_value)
        self.assertEqual(self.thread.add_user.call_args.args[0].id, 44)
        self.thread.send.assert_awaited_once()
        self.assertIn(self.stt.return_value, self.thread.send.call_args.args[0])
        self.assertEqual(self.thread.send.call_args.kwargs['file'].fp.getvalue(), self.audio)
        self.adapter.handle_message.assert_awaited_once()
        event = self.adapter.handle_message.call_args.args[0]
        self.assertFalse(event.allow_gateway_control)
        self.assertIn(self.stt.return_value, event.text)
        self.assertEqual(self.adapter.build_source.call_args.kwargs['thread_id'], '22')
        self.assertEqual(self.adapter.build_source.call_args.kwargs['user_id'], '44')
        self.assertEqual((await self.post(audio=self.audio+b'x')).status, 409)

    async def test_reject_untrusted_or_bad_audio(self):
        self.assertEqual((await self.post(token='invalid')).status, 401)
        self.assertEqual((await self.post(audio=b'not audio')).status, 400)
        self.stt.assert_not_called()

    async def test_retry_after_gateway_rejection(self):
        self.adapter.handle_message.side_effect = None
        self.assertEqual((await self.post()).status, 503)
        self.adapter.handle_message.side_effect = lambda e: setattr(e, '_gateway_accepted', True)
        self.assertEqual((await self.post()).status, 200)
        self.channel.create_thread.assert_awaited_once()
        self.thread.send.assert_awaited_once()
    async def test_gateway_adapter_accepts_thread_turn(self):
        from gateway.config import PlatformConfig
        from plugins.platforms.discord.adapter import DiscordAdapter
        from unittest.mock import patch

        adapter = DiscordAdapter(PlatformConfig(enabled=True, typing_indicator=False))
        adapter.set_message_handler(AsyncMock())
        self.adapter.build_source = adapter.build_source
        self.adapter.handle_message = adapter.handle_message
        with patch.object(adapter, '_start_session_processing', return_value=True) as start:
            self.assertEqual((await self.post()).status, 200)
            event, session = start.call_args.args
            self.assertEqual(event.source.parent_chat_id, '11')
            self.assertEqual(event.source.chat_type, 'thread')
            self.assertIn('22', session)

    async def test_discord_connect_starts_loopback_listener(self):
        from hermes_cli.plugins import PluginManager, PluginManifest
        from hermes_cli.plugins_context import PluginContext
        from unittest.mock import patch
        from aiohttp import ClientSession, web

        manager = PluginManager(owner_home=Path(self.tmp.name))
        ctx = PluginContext(PluginManifest(name='talk-bridge'), manager)
        addresses = asyncio.get_running_loop().create_future()
        original = web.TCPSite.start

        async def start(site):
            await original(site)
            addresses.set_result(site._runner.addresses)

        with (patch.dict('os.environ', VOICE_NOTE_CHANNEL_ID='11', VOICE_NOTE_OWNER_ID='44',
                         VOICE_NOTE_PLUGIN_PORT='0', VOICE_NOTE_PLUGIN_TOKEN=self.key),
              patch('hermes_constants.get_hermes_home', return_value=Path(self.tmp.name)),
              patch.object(web.TCPSite, 'start', start)):
            talk.register(ctx)
            factory, _ = manager.get_platform_handler_factories('discord')[0]
            factory(self.bot, self.adapter)
            task = next(t for t in asyncio.all_tasks() if t.get_name() == 'talk-bridge')
            try:
                host, port = (await asyncio.wait_for(addresses, 3))[0]
                self.assertEqual(host, '127.0.0.1')
                async with ClientSession() as client:
                    async with client.post(f'http://{host}:{port}/v1/voice-notes/{self.note}') as res:
                        self.assertEqual(res.status, 401)
            finally:
                task.cancel()
                await asyncio.gather(task, return_exceptions=True)

    async def test_failed_transcription_does_not_post(self):
        self.stt.side_effect = RuntimeError('unavailable')
        with self.assertLogs(talk.log, level='WARNING'):
            self.assertEqual((await self.post()).status, 503)
        self.channel.create_thread.assert_not_awaited()

    async def test_long_transcript_as_attachment(self):
        self.stt.return_value = 'hello ' * 500
        self.assertEqual((await self.post()).status, 200)
        audio, transcript = self.thread.send.call_args.kwargs['files']
        self.assertEqual(audio.fp.getvalue(), self.audio)
        self.assertEqual(transcript.fp.getvalue().decode(), self.stt.return_value)
