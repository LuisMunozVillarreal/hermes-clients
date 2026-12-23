"""Authenticated phone recordings delivered into the connected Discord adapter."""
import asyncio
import hashlib
import hmac
import io
import json
import logging
import os
import tempfile
from pathlib import Path
from uuid import UUID

log = logging.getLogger(__name__)
LIMIT = 8 * 1024 * 1024


def transcribe(audio):
    from speech.transcription.transcriber import transcribe_audio

    with tempfile.NamedTemporaryFile(suffix='.m4a') as clip:
        clip.write(audio)
        clip.flush()
        result = transcribe_audio(clip.name, source='gateway')
    if not result.get('success') or not result.get('transcript', '').strip():
        raise ValueError('No transcript')
    return result['transcript'].strip()


def application(bot, adapter, key, channel_id, user_id, directory, stt=transcribe):
    import discord
    from aiohttp import web
    from gateway.platforms.base import MessageEvent

    if len(key) < 32 or not key.isascii() or min(channel_id, user_id) <= 0:
        raise ValueError('Invalid Talk configuration')
    directory.mkdir(mode=0o700, parents=True, exist_ok=True)
    lock = asyncio.Lock()

    async def deliver(note, audio):
        # The receiver never chooses a Discord destination or a gateway identity.
        receipt = directory / f'{note}.json'
        digest = hashlib.sha256(audio).hexdigest()
        state = json.loads(receipt.read_text()) if receipt.exists() else {
            'digest': digest, 'channel': channel_id, 'owner': user_id}
        if (state['digest'], state['channel'], state['owner']) != (digest, channel_id, user_id):
            raise web.HTTPConflict()
        if state.get('accepted'):
            return state['thread']

        def save(**fields):
            state.update(fields)
            tmp = receipt.with_suffix('.tmp')
            tmp.write_text(json.dumps(state))
            tmp.replace(receipt)

        channel = bot.get_channel(channel_id)
        if not channel or not bot.is_ready():
            raise web.HTTPServiceUnavailable()
        text = await asyncio.to_thread(stt, audio)
        if 'thread' not in state:
            title = ' '.join(text.split())[:90].strip() or 'Voice note'
            thread = await channel.create_thread(name=title, type=discord.ChannelType.public_thread)
            save(thread=str(thread.id))
        else:
            tid = int(state['thread'])
            thread = bot.get_channel(tid) or await bot.fetch_channel(tid)
        if 'message' not in state:
            await thread.add_user(discord.Object(id=user_id))
            owner = f'<@{user_id}>'
            options = {'allowed_mentions': discord.AllowedMentions(users=[discord.Object(id=user_id)])}
            clip = discord.File(io.BytesIO(audio), filename='message.m4a')
            if len(text.encode('utf-16-le')) <= 3800:
                message = await thread.send(f'{owner}\n{text}', file=clip, **options)
            else:
                transcript = discord.File(io.BytesIO(text.encode()), filename='transcript.txt')
                message = await thread.send(owner, files=[clip, transcript], **options)
            save(message=str(message.id))
        source = adapter.build_source(
            chat_id=state['thread'], thread_id=state['thread'], chat_type='thread',
            guild_id=str(channel.guild.id), parent_chat_id=str(channel_id),
            user_id=str(user_id), message_id=state['message'])
        event = MessageEvent(text=text, source=source, message_id=state['message'],
                             allow_gateway_control=False, metadata={'bridge_voice_note': note})
        await adapter.handle_message(event)
        if not event._gateway_accepted:
            raise web.HTTPServiceUnavailable()
        save(accepted=True)
        return state['thread']

    async def receive(request):
        auth = request.headers.getall('Authorization', [])
        if len(auth) != 1 or not hmac.compare_digest(auth[0].encode(), f'Bearer {key}'.encode()):
            raise web.HTTPUnauthorized()
        note = request.match_info['note']
        try:
            if str(UUID(note)) != note:
                raise ValueError
        except ValueError:
            raise web.HTTPBadRequest() from None
        if request.content_type != 'audio/mp4' or 'Content-Encoding' in request.headers:
            raise web.HTTPUnsupportedMediaType()
        audio = await request.read()
        if len(audio) < 12 or audio[4:8] != b'ftyp':
            raise web.HTTPBadRequest()
        async with lock:
            try:
                thread_id = await deliver(note, audio)
            except web.HTTPException:
                raise
            except Exception as exc:
                log.warning('Talk delivery failed: %s', type(exc).__name__)
                raise web.HTTPServiceUnavailable() from None
        return web.json_response({'id': note, 'thread_id': thread_id})

    app = web.Application(client_max_size=LIMIT + 1)
    app.router.add_post('/v1/voice-notes/{note}', receive)
    return app


def register(ctx):
    from aiohttp import web
    from hermes_constants import get_hermes_home

    task = None
    directory = Path(get_hermes_home()) / 'state' / 'talk-bridge'

    async def serve(bot, adapter, previous):
        if previous:
            previous.cancel()
            await asyncio.gather(previous, return_exceptions=True)
        app = application(bot, adapter, os.environ['VOICE_NOTE_PLUGIN_TOKEN'],
                          int(os.environ['VOICE_NOTE_CHANNEL_ID']),
                          int(os.environ['VOICE_NOTE_OWNER_ID']), directory)
        runner = web.AppRunner(app, access_log=None, auto_decompress=False)
        await runner.setup()
        try:
            await web.TCPSite(runner, '127.0.0.1', int(os.environ['VOICE_NOTE_PLUGIN_PORT'])).start()
            await asyncio.Future()
        finally:
            await runner.cleanup()

    def connect(bot, adapter):
        nonlocal task
        task = ctx.spawn_task(serve(bot, adapter, task), name='talk-bridge')

    ctx.register_platform_handler('discord', connect)
