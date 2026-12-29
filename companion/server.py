"""Single-profile Hermes Webapp plugin. See docs/conversations.md for trust boundaries."""
import asyncio
from collections import deque
from contextlib import asynccontextmanager, suppress
import hashlib
import logging
import json
import math
import os
from pathlib import Path
import sqlite3
import time
from urllib.parse import quote
import uuid

from fastapi import APIRouter, HTTPException, Request
from fastapi.responses import FileResponse, JSONResponse, Response, StreamingResponse

NATIVE = {'https://appassets.androidplatform.net', 'bridge://app'}
WEB = Path(__file__).resolve().parents[1] / 'web'
MAX_UPLOAD = 32 * 1024 * 1024


def required(value, limit=512):
    if not isinstance(value, str) or not value.strip() or len(value) > limit or '\0' in value:
        raise ValueError
    return value


def validate(body):
    key = str(uuid.UUID(required(body.get('requestId'), 36)))
    if body.get('session') is not None:
        required(body['session'])
    if body.get('mode', 'queue') not in ('queue', 'steer', 'interrupt'):
        raise ValueError
    if body.get('replyTo') is not None:
        required(body['replyTo'])
        required(body.get('session'))
    files, text = body.get('files', []), body.get('text', '')
    if not isinstance(files, list) or len(files) > 16:
        raise ValueError
    for item in files:
        required(item)
    if not isinstance(text, str) or len(text) > 65536 or (not files and not text.strip()):
        raise ValueError
    at = body.get('at') or 0
    if type(at) not in (int, float) or not math.isfinite(at) or not 0 <= at < 253402300800:
        raise ValueError
    return key, at


class Conflict(Exception):
    pass


class Workspace:
    def __init__(self, directory, gateway, activity, history, media):
        from .coordinator import Coordinator

        self.gateway, self.activity = gateway, activity
        self.history, self.media = history, media
        self.db = sqlite3.connect(directory / 'delivery.sqlite', isolation_level=None)
        self.db.executescript("""
            CREATE TABLE IF NOT EXISTS instance(id INTEGER PRIMARY KEY, identity TEXT);
            INSERT OR IGNORE INTO instance VALUES(1, lower(hex(randomblob(16))));
            CREATE TABLE IF NOT EXISTS delivery(
                id TEXT PRIMARY KEY, digest TEXT, due REAL, payload TEXT, result TEXT
            );
        """)
        self.identity = self.db.execute('SELECT identity FROM instance').fetchone()[0]
        self.coordinator = Coordinator(self)
        self.seq = time.time_ns() // 1000
        self.events = deque(maxlen=512)
        self.changed = asyncio.Event()
        self.readers = {}
        self.streams = 0
        self.tails = self.requests = None
        self.signalled = set()
        self.watching = set()

    def presence(self, device, session):
        required(device, 128)
        self.readers.pop(device, None)
        if session is not None:
            self.readers[device] = (required(session), time.monotonic() + 40)

    def emit(self, event):
        kind = event.get('type')
        if kind not in ('done', 'attention', 'delta', 'refresh', 'reset'):
            return
        self.seq += 1
        row = {'seq': self.seq, 'session': event.get('session'), 'type': kind}
        if kind == 'delta':
            row['text'] = str(event.get('text') or '')[:65536]
        if kind == 'attention' and event.get('request') is True:
            row['request'] = True
        if kind in ('done', 'attention'):
            if not event.get('observed'):
                self.signalled.add((row['session'], 'request' if row.get('request') else kind))
            now = time.monotonic()
            self.readers = {k: v for k, v in self.readers.items() if v[1] > now}
            if any(s == row['session'] for s, _ in self.readers.values()):
                row['quiet'] = True
        self.events.append(row)
        self.changed.set()
        self.changed = asyncio.Event()

    def for_device(self, event, device):
        return {**event, 'type': 'refresh'} if event.get('quiet') else event

    async def stream(self, cursor, device):
        self.streams += 1
        try:
            while True:
                changed = self.changed
                if cursor > self.seq or cursor < self.seq - len(self.events):
                    updates = [{'type': 'reset', 'seq': self.seq, 'session': None}]
                else:
                    updates = [self.for_device(e, device) for e in self.events if e['seq'] > cursor]
                for event in updates:
                    yield ('data: ' + json.dumps(event) + '\n\n').encode()
                    cursor = event['seq']
                try:
                    await asyncio.wait_for(changed.wait(), 15)
                except TimeoutError:
                    yield b': ping\n\n'
        finally:
            self.streams -= 1

    async def observe(self):
        # Activity from a scheduler or another client need not have a local
        # subscription. Compare visible messages, not tool or token counts.
        rows = (await self.history.sessions())['sessions']
        tails = {r['id']: r.get('lastId') for r in rows}
        if self.tails is not None:
            for row in rows:
                sid = row['id']
                if not tails[sid] or self.tails.get(sid) == tails[sid]:
                    continue
                if (sid, 'done') in self.signalled:
                    continue
                kind = 'refresh'
                if row.get('unread') and (row.get('snooze') or 0) <= time.time():
                    messages = (await self.history.history(sid))['messages']
                    if (messages and messages[-1]['role'] == 'assistant' and not messages[-1].get('toolCalls')
                            and messages[-1]['id'] == tails[sid]):
                        kind = 'done'
                self.emit({'type': kind, 'session': sid, 'observed': True})
        self.tails = tails
        snapshot = (await self.activity.snapshot())['sessions']
        # Waiting can be visible before the viewer has attached to see request IDs.
        # Resolving those IDs after attachment is not a second question.
        requests = {sid: {item['id'] for item in state.get('requests') or []}
                    for sid, state in snapshot.items() if state.get('requests') or state.get('status') == 'waiting'}
        if self.requests is not None:
            for sid, ids in requests.items():
                previous = self.requests.get(sid)
                if (previous is None or (previous and ids - previous)) and (sid, 'request') not in self.signalled:
                    self.emit({'type': 'attention', 'session': sid, 'observed': True, 'request': True})
        self.requests = requests
        self.signalled.clear()

    async def monitor(self):
        while True:
            if self.streams:
                with suppress(OSError, RuntimeError, ValueError):
                    await self.observe()
                await asyncio.sleep(15)
            else:
                await asyncio.sleep(1)

    async def prepare_text(self, body, files):
        text = body.get('text', '').strip()
        for item in files:
            transcript = item.get('transcript')
            if transcript and transcript not in text:
                text = (text + '\n' + transcript).strip()
        if not text:
            text = 'Attached: ' + ', '.join(item['name'] for item in files)
        title = ' '.join(text.split())[:90]
        if body.get('replyTo'):
            before = ''
            while True:
                page = await self.history.history(body['session'], before)
                for msg in page['messages']:
                    if msg['id'] == body['replyTo']:
                        excerpt = msg['text'][:1024].replace('\n', '\n> ')
                        return f"> {excerpt}\n\n{text}", title
                if not page.get('before') or before == page['before']:
                    raise ValueError
                before = page['before']
        return text, title

    async def send(self, body, *, due=False):
        key, when = validate(body)
        encoded = json.dumps(body, sort_keys=True, allow_nan=False)
        digest = hashlib.sha256(encoded.encode()).hexdigest()
        if due:
            # Claim once before admission. Never replay interrupted admissions.
            if not self.db.execute('UPDATE delivery SET payload=NULL,due=NULL WHERE id=? AND payload IS NOT NULL', (key,)).rowcount:
                return
        else:
            schedule = when > time.time()
            inserted = self.db.execute('INSERT OR IGNORE INTO delivery VALUES(?,?,?,?,NULL)',
                (key, digest, when if schedule else None, encoded if schedule else None)).rowcount
            if not inserted:
                previous, pending, result = self.db.execute(
                    'SELECT digest,due,result FROM delivery WHERE id=?', (key,)).fetchone()
                if previous != digest or not (pending or result):
                    raise Conflict
                if result:
                    return json.loads(result)
            if schedule or not inserted:
                return {'session': body.get('session'), 'status': 'scheduled'}
        ids = body.get('files', [])
        files = [await self.media.get(f) for f in ids]
        text, title = await self.prepare_text(body, files)
        result = await self.gateway.send(body.get('session'), required(text, 65536), files,
                                         body.get('mode', 'queue'), key)
        sid = required(result['session'])
        result = {'session': sid, 'status': result['status']}
        self.db.execute('UPDATE delivery SET result=? WHERE id=?', (json.dumps(result), key))
        # An accepted turn must never be resubmitted because a presentation update failed.
        if ids:
            try:
                await self.media.link(sid, key, ids, text)
            except Exception:
                result['warning'] = 'Sent, but the attachment preview is unavailable.'
        if not body.get('session'):
            try:
                await self.history.meta(sid, {'title': title})
            except Exception:
                result['warning'] = 'Sent, but the title could not be saved.'
        self.emit({'session': sid, 'type': 'refresh'})
        return result

    async def dispatch_due(self, now):
        for (raw,) in self.db.execute('SELECT payload FROM delivery WHERE due<=? ORDER BY due LIMIT 20', (now,)).fetchall():
            body = json.loads(raw)
            try:
                await self.send(body, due=True)
            except Exception:
                self.emit({'session': body.get('session'), 'type': 'attention'})

    async def background(self):
        while True:
            await self.dispatch_due(time.time())
            await asyncio.sleep(1)

    async def route(self, request, headers):
        path, q = '/' + request.path_params['path'], request.query_params
        if request.method == 'GET':
            if path == '/coordinator':
                return await self.coordinator.view()
            if path == '/hello':
                return {'version': 1, 'identity': self.identity, 'seq': self.seq}
            if path == '/sessions':
                return await self.history.sessions(q.get('query', ''), q.get('scope', 'all'), q.get('session', ''))
            if path == '/history':
                sid = required(q.get('session'))
                page = await self.history.history(sid, q.get('before', ''))
                page['messages'] = await self.media.decorate(sid, page['messages'])
                return page
            if path == '/activity':
                return await self.activity.snapshot()
            if path == '/events':
                events = self.stream(int(q.get('after', '0')), q.get('device'))
                return StreamingResponse(events, media_type='text/event-stream',
                                         headers={**headers, 'X-Accel-Buffering': 'no'})
            if path == '/preview':
                from .previews import preview
                return await preview(await self.media.get(required(q.get('id'))), int(q.get('page', '1')))
            if path.startswith('/files/'):
                item = await self.media.get(required(path[7:]))
                return FileResponse(item['path'], headers={**headers, 'Content-Type': 'application/octet-stream',
                    'Content-Disposition': "attachment; filename*=UTF-8''" + quote(item['name'], safe=''),
                    'Content-Security-Policy': "default-src 'none'; sandbox"})
        if request.method == 'POST':
            mime = request.headers.get('content-type', '').partition(';')[0].lower()
            limit = MAX_UPLOAD if path == '/files' else 1024 * 1024
            raw = bytearray()
            async for chunk in request.stream():
                if len(raw) + len(chunk) > limit:
                    raise HTTPException(413)
                raw.extend(chunk)
            if path == '/files':
                return await self.media.save(required(q.get('name'), 255), mime,
                                             bytes(raw), q.get('voice') == '1')
            if mime != 'application/json':
                raise ValueError
            body = json.loads(raw)
            if not isinstance(body, dict):
                raise ValueError
            if path == '/coordinator':
                return await self.coordinator.view(body)
            if path == '/send':
                return await self.send(body)
            if path == '/presence':
                self.presence(body.get('device'), body.get('session'))
                sid = body.get('session')
                if sid and sid not in self.gateway.bindings and sid not in self.watching:
                    self.watching.add(sid)
                    try:
                        await self.gateway.resume(sid)
                    finally:
                        self.watching.discard(sid)
                return {}
            if path == '/meta':
                sid = required(body.get('session'))
                if not isinstance(body.get('patch'), dict):
                    raise ValueError
                result = await self.history.meta(sid, body['patch'])
                self.emit({'session': sid, 'type': 'refresh'})
                return result or {}
            if path == '/action':
                result = await self.activity.action(body)
                self.emit({'session': body.get('session'), 'type': 'refresh'})
                return result or {}
        raise HTTPException(404)


def _default_directory(home):
    # Only the new plugin runs at startup. Move the entire private store,
    # including its instance ID, attachments and pending delivery receipts.
    directory = home / 'hermes-clients'
    previous = home / 'hermes-bridge'
    if previous.is_symlink() or directory.is_symlink():
        raise ValueError('Choose an explicit private HERMES_CLIENTS_DATA directory.')
    if previous.exists():
        if (directory.exists() or not previous.is_dir() or previous.stat().st_mode & 0o077
                or not (previous / 'delivery.sqlite').is_file()):
            raise ValueError('Cannot migrate automatically. Set HERMES_CLIENTS_DATA explicitly.')
        previous.rename(directory)
    return directory


def configured_workspace(authority):
    from .activity import ActivityService
    from .gateway import Gateway
    from .history import History
    from .media import Media

    home = authority.persistence.scope.profile_dir
    override = os.environ.get('HERMES_CLIENTS_DATA')
    directory = Path(override).expanduser() if override is not None else _default_directory(home)
    directory.mkdir(mode=0o700, parents=True, exist_ok=True)
    if not directory.is_absolute() or directory.stat().st_mode & 0o077:
        raise ValueError('HERMES_CLIENTS_DATA must be absolute and private (0700).')
    gateway = Gateway(authority, lambda event: space.emit(event))
    history = History(authority, directory)
    space = Workspace(directory, gateway, ActivityService(gateway), history, Media(directory))
    return space


def require_owner(request):
    from hermes_cli.web_server import _require_token
    from hermes_cli.web_server_sessions import _session_mutation_context

    _require_token(request)
    owner, _ = _session_mutation_context(request, None)
    if owner is not request.app.state.session_authority:
        raise HTTPException(403)


def make_router(create=configured_workspace, authenticate=require_owner):
    # The gateway mounts the Webapp after binding its authority. A standalone
    # dashboard, isolated plugin host or late hot-mount must not open a second store.
    # A dashboard refresh replaces routes without restarting the host lifespan.

    @asynccontextmanager
    async def lifespan(app):
        space = binding = None
        authority = getattr(app.state, 'session_authority', None)
        workers = []
        try:
            if authority is not None and getattr(app.state, 'hermes_clients_runtime', None) is None:
                try:
                    space = create(authority)
                    await space.gateway.open()
                    workers = [asyncio.create_task(space.background()), asyncio.create_task(space.monitor())]
                    binding = (authority, space)
                    app.state.hermes_clients_runtime = binding
                except Exception as exc:
                    # Plugin configuration errors must not take down the gateway.
                    logging.getLogger(__name__).error('Hermes Clients unavailable (%s)', type(exc).__name__)
            yield
        finally:
            if binding is not None and getattr(app.state, 'hermes_clients_runtime', None) is binding:
                del app.state.hermes_clients_runtime
            for worker in workers:
                worker.cancel()
            await asyncio.gather(*workers, return_exceptions=True)
            if space is not None:
                await asyncio.gather(space.coordinator.close(), space.gateway.close(), space.history.close(),
                                     return_exceptions=True)
                space.db.close()

    router = APIRouter(lifespan=lifespan)

    def check(request):
        binding = getattr(request.app.state, 'hermes_clients_runtime', None)
        if binding is None or getattr(request.app.state, 'session_authority', None) is not binding[0]:
            raise HTTPException(503, 'Hermes Clients is unavailable. Check the plugin and restart the gateway.')
        if 'profile' in request.query_params:
            raise HTTPException(403)
        authenticate(request)
        return binding[1]

    @router.api_route('/v1/{path:path}', methods=['GET', 'POST'], include_in_schema=False)
    async def api(request: Request):
        space = check(request)
        headers = {'Cache-Control': 'no-store', 'X-Content-Type-Options': 'nosniff', 'Vary': 'Origin'}
        origin = request.headers.get('origin')
        if origin in NATIVE:
            if not request.headers.get('authorization', '').startswith('Bearer '):
                raise HTTPException(403)
            headers['Access-Control-Allow-Origin'] = origin
        elif origin and origin != str(request.base_url).rstrip('/') and request.headers.get('sec-fetch-site') != 'same-origin':
            raise HTTPException(403)
        try:
            result = await space.route(request, headers)
            if isinstance(result, Response):
                return result
            return JSONResponse(result, headers=headers)
        except HTTPException as exc:
            status = exc.status_code
        except Conflict:
            status = 409
        except PermissionError:
            status = 403
        except FileNotFoundError:
            status = 404
        except (ValueError, KeyError, TypeError):
            status = 400
        except (RuntimeError, OSError):
            status = 503
        except Exception:
            status = 500
        uncertain = request.method == 'POST' and (status >= 500 or status == 409)
        return JSONResponse({'uncertain': uncertain}, status_code=status, headers=headers)

    @router.get('/ui/{path:path}', include_in_schema=False)
    async def assets(request: Request, path: str):
        check(request)
        file = (WEB / (path or 'workspace.html')).resolve()
        if (not file.is_relative_to(WEB) or not file.is_file() or '.test.' in file.name or
                file.suffix not in ('.html', '.js', '.css', '.woff', '.woff2', '.svg', '.png', '.ttf')):
            raise HTTPException(404)
        return FileResponse(file, headers={'Referrer-Policy': 'no-referrer', 'X-Frame-Options': 'DENY',
                                           'Cache-Control': 'no-store', 'X-Content-Type-Options': 'nosniff'})

    return router
