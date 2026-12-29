import asyncio
from pathlib import Path
import tempfile
import time
import unittest
import uuid
from unittest.mock import AsyncMock

import httpx
from fastapi import FastAPI, HTTPException, Request
from .server import Workspace, make_router


class DataUpgradeTest(unittest.TestCase):
    def test_upgrade_preserves_workspace_and_never_merges_two_stores(self):
        from .server import _default_directory
        with tempfile.TemporaryDirectory() as tmp:
            home = Path(tmp)
            old, new = home / 'hermes-bridge', home / 'hermes-clients'
            self.assertEqual(_default_directory(home), new)
            old.mkdir(mode=0o700)
            (old / 'delivery.sqlite').write_bytes(b'original')
            self.assertEqual(_default_directory(home), new)
            self.assertFalse(old.exists())
            self.assertEqual((new / 'delivery.sqlite').read_bytes(), b'original')
            old.mkdir(mode=0o700)
            (old / 'delivery.sqlite').write_bytes(b'other')
            with self.assertRaises(ValueError):
                _default_directory(home)
            self.assertEqual((new / 'delivery.sqlite').read_bytes(), b'original')
            self.assertEqual((old / 'delivery.sqlite').read_bytes(), b'other')


class WorkspaceTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.directory = Path(tmp.name)
        self.gateway, self.history, self.media, self.activity = [AsyncMock() for _ in range(4)]
        self.gateway.send.return_value = {'session': 'one', 'status': 'accepted'}
        self.history.sessions.return_value = {'sessions': [], 'matches': []}
        self.history.history.return_value = {'session': 'one', 'messages': [], 'before': None}
        self.activity.snapshot.return_value = {'sessions': {}, 'commands': []}
        self.media.decorate.return_value = []
        self.workspace = Workspace(self.directory, self.gateway, self.activity, self.history, self.media)
        self.key = uuid.uuid4().hex
        self.headers = {'Authorization': 'Bearer ' + self.key}
        self.app = app = FastAPI()

        def authenticate(request: Request):
            if request.headers.get('Authorization') != self.headers['Authorization']:
                raise HTTPException(401)

        app.state.session_authority = object()
        router = make_router(lambda authority: self.workspace, authenticate)
        app.include_router(router, prefix='/api/plugins/hermes-clients')
        await self.enterAsyncContext(app.router.lifespan_context(app))
        self.client = await self.enterAsyncContext(httpx.AsyncClient(
            transport=httpx.ASGITransport(app=app), base_url='https://local.test'))
        self.payload = {'session': 'one', 'text': 'hello', 'requestId': str(uuid.uuid4())}

    async def test_renderer_excludes_build_files(self):
        ui = '/api/plugins/hermes-clients/ui/'
        for path, status in [('workspace.html', 200), ('vendor/markdown.js', 200),
                             ('build/node_modules/marked/lib/marked.esm.js', 404)]:
            response = await self.client.get(ui + path, headers=self.headers)
            self.assertEqual(response.status_code, status, path)

    async def send(self, **changes):
        return await self.client.post('/api/plugins/hermes-clients/v1/send', json={**self.payload, **changes}, headers=self.headers)

    async def test_auth_and_cors(self):
        path = '/api/plugins/hermes-clients/v1/hello'
        self.assertEqual((await self.client.get(path)).status_code, 401)
        for origin in ('null', 'https://untrusted.invalid'):
            r = await self.client.get(path, headers={**self.headers, 'Origin': origin})
            self.assertEqual(r.status_code, 403)
        native = await self.client.get(path, headers={**self.headers, 'Origin': 'bridge://app'})
        self.assertEqual(native.headers['Access-Control-Allow-Origin'], 'bridge://app')
        self.assertEqual((await self.client.get(path + '?profile=other', headers=self.headers)).status_code, 403)
        self.assertEqual((await self.client.get('/bridge/v1/hello', headers=self.headers)).status_code, 404)
        r = await self.client.get(path, headers=self.headers)
        self.assertEqual(r.json()['version'], 1)
        self.assertNotIn(self.key, r.text)
        self.assertEqual((await self.client.get('/api/sessions')).status_code, 404)

    async def test_idempotent_send_and_content_conflict(self):
        self.assertEqual((await self.send()).status_code, 200)
        self.assertEqual((await self.send()).json()['session'], 'one')
        self.assertEqual((await self.send(text='another')).status_code, 409)
        self.gateway.send.assert_awaited_once()

    async def test_no_parallel_duplicate(self):
        entered, release = asyncio.Event(), asyncio.Event()
        async def slow(*args):
            entered.set()
            await release.wait()
            return {'session': 'one', 'status': 'accepted'}
        self.gateway.send.side_effect = slow
        task = asyncio.create_task(self.send())
        await asyncio.wait_for(entered.wait(), 1)
        try:
            self.assertEqual((await self.send()).status_code, 409)
        finally:
            release.set()
            await task
        self.gateway.send.assert_awaited_once()

    async def test_unknown_write_is_not_replayed(self):
        self.gateway.send.side_effect = TimeoutError('private diagnostics')
        r = await self.send()
        self.assertNotIn('private', r.text)
        self.assertTrue(r.json()['uncertain'])
        self.assertEqual((await self.send()).status_code, 409)
        self.gateway.send.assert_awaited_once()

    async def test_schedule_survives_restart_and_runs_once(self):
        future = time.time() + 3600
        self.assertEqual((await self.send(at=future)).json()['status'], 'scheduled')
        self.gateway.send.assert_not_called()
        fresh = Workspace(self.directory, self.gateway, self.activity, self.history, self.media)
        self.addCleanup(fresh.db.close)
        self.assertEqual(fresh.identity, self.workspace.identity)
        await fresh.dispatch_due(future + 1)
        await fresh.dispatch_due(future + 2)
        self.gateway.send.assert_awaited_once()
        self.assertEqual((await self.send(at=future)).json()['status'], 'accepted')

    async def test_explicit_refusal_does_not_fork(self):
        self.gateway.send.side_effect = PermissionError()
        self.assertEqual((await self.send()).status_code, 403)
        self.assertEqual(self.gateway.send.await_args.args[0], 'one')
        self.gateway.send.assert_awaited_once()

    async def test_malformed_request_never_sent(self):
        for changes in [{'session': ''}, {'text': ' '}, {'mode': 'arbitrary'}, {'requestId': '../unsafe'}, {'files': 'no'}, {'at': 'invalid'}]:
            self.assertEqual((await self.send(**changes)).status_code, 400)
        self.gateway.send.assert_not_called()

    async def test_voice_upload_sets_first_title(self):
        self.media.get.return_value = {'id': 'note', 'transcript': 'Build the keyboard shortcut', 'path': '/test'}
        self.assertEqual((await self.send(session=None, files=['note'], text='')).status_code, 200)
        self.assertIn('Build the keyboard shortcut', self.gateway.send.await_args.args[1])
        self.history.meta.assert_awaited_once_with('one', {'title': 'Build the keyboard shortcut'})

    async def test_nonempty_unknown_reply_does_not_become_a_new_message(self):
        self.assertEqual((await self.send(replyTo='missing')).status_code, 400)
        self.gateway.send.assert_not_called()

    async def test_suppress_push_when_already_reading(self):
        self.workspace.presence('desktop', 'one')
        self.workspace.emit({'type': 'done', 'session': 'one'})
        event = self.workspace.events[-1]
        self.assertEqual(self.workspace.for_device(event, 'phone')['type'], 'refresh')
        self.workspace.presence('desktop', None)
        self.workspace.emit({'type': 'attention', 'session': 'one'})
        self.assertEqual(self.workspace.for_device(self.workspace.events[-1], 'phone')['type'], 'attention')

    async def test_watch_subscribes_only_once_and_never_submits(self):
        self.gateway.bindings = {}
        for _ in range(2):
            r = await self.client.post('/api/plugins/hermes-clients/v1/presence', headers=self.headers,
                                       json={'device': 'test', 'session': 'one'})
            self.assertEqual(r.status_code, 200)
            self.gateway.bindings['one'] = 'one'
        self.gateway.resume.assert_awaited_once_with('one')
        self.gateway.send.assert_not_awaited()

    async def test_external_updates_alert_only_for_new_assistant_or_request(self):
        self.gateway.bindings = {}
        row = {'id': 'one', 'lastId': 'a', 'unread': 1}
        self.history.sessions.return_value = {'sessions': [row]}
        self.history.history.return_value = {'messages': [{'id': 'b', 'role': 'assistant'}]}
        await self.workspace.observe()
        self.assertFalse(self.workspace.events)
        row['lastId'] = 'b'
        await self.workspace.observe()
        self.activity.snapshot.return_value = {'sessions': {'one': {'requests': [{'id': 'x'}]}}}
        await self.workspace.observe()
        await self.workspace.observe()
        self.assertEqual([r['type'] for r in self.workspace.events], ['done', 'attention'])
        self.assertTrue(self.workspace.events[-1]['request'])
        row['lastId'] = 'c'
        self.history.history.return_value = {'messages': [{'id': 'c', 'role': 'user'}]}
        await self.workspace.observe()
        self.assertEqual(self.workspace.events[-1]['type'], 'refresh')

    async def test_waiting_before_attach_alerts_once_without_prompt_content(self):
        self.history.sessions.return_value = {'sessions': []}
        await self.workspace.observe()
        state = {'status': 'waiting', 'requests': None}
        self.activity.snapshot.return_value = {'sessions': {'one': state}}
        await self.workspace.observe()
        self.assertTrue(self.workspace.events[-1]['request'])
        state['requests'] = [{'id': 'x', 'question': 'private'}]
        await self.workspace.observe()
        alerts = [r for r in self.workspace.events if r['type'] == 'attention']
        self.assertEqual(len(alerts), 1)
        self.assertTrue(alerts[0]['request'])
        self.assertNotIn('private', str(alerts))

    async def test_tool_progress_is_not_a_finished_reply(self):
        self.workspace.tails = {'one': 'a'}
        self.history.sessions.return_value = {'sessions': [{'id':'one', 'lastId':'b', 'unread':1}]}
        self.history.history.return_value = {'messages': [{'id':'b', 'role':'assistant', 'toolCalls':['lookup']}]}
        await self.workspace.observe()
        self.assertEqual(self.workspace.events[-1]['type'], 'refresh')

    async def test_stream_and_reconnect(self):
        seq = self.workspace.seq
        self.workspace.emit({'type': 'delta', 'text': 'visible', 'session': 'one', 'reasoning': 'hidden'})
        events = self.workspace.stream(seq, 'one')
        line = await asyncio.wait_for(anext(events), 1)
        self.assertIn(b'visible', line)
        self.assertNotIn(b'hidden', line)
        await events.aclose()
        self.assertEqual(self.workspace.streams, 0)

    async def test_upload_limit_and_invalid_body(self):
        from unittest.mock import patch
        with patch('plugin.backend.server.MAX_UPLOAD', 3):
            r = await self.client.post('/api/plugins/hermes-clients/v1/files?name=doc',
                                       content=b'abcd', headers=self.headers)
            self.assertEqual(r.status_code, 413)
            self.media.save.assert_not_awaited()
        r = await self.client.post('/api/plugins/hermes-clients/v1/send', content=b'[]',
                                   headers={**self.headers, 'Content-Type': 'application/json'})
        self.assertEqual(r.status_code, 400)
        self.gateway.send.assert_not_awaited()

    async def test_remounted_routes_reuse_only_the_active_host_workspace(self):
        # The host builds replacement routes on a scratch app, without re-entering lifespan.
        scratch = FastAPI()
        scratch.include_router(make_router(lambda _: self.fail('second workspace'),
            lambda request: None), prefix='/api/plugins/hermes-clients')
        self.app.router.routes[:] = scratch.router.routes
        path = '/api/plugins/hermes-clients/v1/hello'
        self.assertEqual((await self.client.get(path, headers=self.headers)).status_code, 200)
        self.gateway.open.assert_awaited_once()
        self.app.state.session_authority = object()
        self.assertEqual((await self.client.get(path, headers=self.headers)).status_code, 503)

    async def test_disconnect_cannot_redirect_to_another_authority(self):
        self.app.state.session_authority = None
        self.assertEqual((await self.send()).status_code, 503)
        self.gateway.send.assert_not_awaited()
    async def test_plugin_start_failure_does_not_prevent_host_startup(self):
        app = FastAPI()
        app.state.session_authority = object()

        def broken(authority):
            raise RuntimeError('private configuration')

        app.include_router(make_router(broken), prefix='/api/plugins/hermes-clients')
        with self.assertLogs('plugin.backend.server') as captured:
            async with app.router.lifespan_context(app):
                async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url='https://local.test') as client:
                    r = await client.get('/api/plugins/hermes-clients/v1/hello')
                    self.assertEqual(r.status_code, 503)
            self.assertNotIn('private configuration', str(captured.output))
