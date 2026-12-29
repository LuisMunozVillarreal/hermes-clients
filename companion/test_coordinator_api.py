import asyncio
import os
from pathlib import Path
import sys
import tempfile
import unittest
import uuid
from unittest.mock import AsyncMock, Mock, patch

import httpx
from fastapi import FastAPI, HTTPException

from .server import Workspace, make_router


class CoordinatorTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.directory = Path(tmp.name)
        self.interpret = AsyncMock(return_value={'action':'message', 'topic':None})
        self.consolidate = AsyncMock(return_value='')
        self.gateway, self.activity, self.history, self.media = [AsyncMock() for _ in range(4)]
        self.gateway.send.return_value = {'session': 'main', 'status': 'accepted'}
        self.history.history.return_value = {'messages': [], 'before': None}
        self.board = Mock()
        self.task: dict = dict(task_id='native', title='Keyboard', status='running', worker='dev',
                         text='Plan: add shortcuts', updates=['Status: started'])
        self.board.list_tasks.return_value = [self.task]
        self.app = app = FastAPI()
        app.state.session_authority = object()
        self.restart()

        def authenticate(request):
            if request.headers.get('authorization') != 'Bearer test':
                raise HTTPException(401)

        app.include_router(make_router(authenticate=authenticate))
        self.client = await self.enterAsyncContext(httpx.AsyncClient(
            transport=httpx.ASGITransport(app=app), base_url='https://local.test'))

    def restart(self):
        space = Workspace(self.directory, self.gateway, self.activity, self.history, self.media)
        self.addCleanup(space.db.close)
        space.coordinator._board = self.board
        space.coordinator.interpret = self.interpret
        space.coordinator.consolidate = self.consolidate
        self.app.state.hermes_clients_runtime = (self.app.state.session_authority, space)

    async def api(self, status=200, **body):
        response = await self.client.request('POST' if body else 'GET', '/v1/coordinator',
                                             json=body, headers={'Authorization': 'Bearer test'})
        self.assertEqual(response.status_code, status, response.text)
        return response.json()

    async def test_natural_routing_and_clarification(self):
        self.interpret.return_value = {'action':'clarify', 'text':'Which topic?'}
        view = await self.api(action='message', text='What about the other one?')
        self.assertEqual(view['messages'][-1]['text'], 'Which topic?')
        self.gateway.send.assert_not_called()
        self.interpret.return_value = {'action':'message', 'topic':1}
        await self.api(action='message', text='Use arrows for navigation')
        self.board.comment.assert_called_once_with('native', 'Use arrows for navigation')
        self.interpret.return_value = {'action':'create', 'text':'Consider mouse support', 'run':False}
        self.board.create.side_effect = lambda *args: self.board.list_tasks.return_value.append(
            dict(self.task, task_id='next', status='triage')) or 'next'
        view = await self.api(action='message', text='Put mouse support on my backlog')
        self.assertEqual(view['messages'][-1]['topic'], 2)
        self.assertEqual(self.board.create.call_args.args[:2], ('Consider mouse support', False))
        self.interpret.return_value = {'action':'start','topic':2}
        await self.api(action='message', text='Go ahead with mouse support')
        self.board.start.assert_called_once_with('next')

    async def test_merge_is_cached_and_never_rewrites_a_reading_card(self):
        original, = (await self.api())['topics']
        await self.api(action='reading', topic=1, version=1)
        self.consolidate.return_value = 'Blue instead of red, because of contrast.'
        self.task['updates'].extend(['Use red', 'Change to blue for contrast'])
        await self.api()
        await asyncio.sleep(0)
        pinned, = (await self.api())['topics']
        self.assertEqual(pinned['text'], original['text'])
        self.assertIn('Blue instead', pinned['updates'][-1]['text'])
        current, = (await self.api(action='read', topic=1, version=1))['topics']
        self.assertEqual(current['text'], self.consolidate.return_value)
        self.restart()
        reopened, = (await self.api())['topics']
        self.assertEqual(reopened, current)
        self.consolidate.assert_awaited_once()

    async def test_routing_after_context_loss(self):
        await self.api(action='message', text='Regarding topic one, keep the original colours')
        self.restart()
        self.history.history.return_value = {'messages':[], 'before':None}
        view = await self.api(action='message', text='What is outstanding?')
        prompt = self.gateway.send.await_args.args[1]
        self.assertIn('hermes-clients:coordinator-mode', prompt)
        self.assertIn('keep the original colours', prompt)
        self.assertIn('native', prompt)
        self.assertEqual(len(view['messages']), 2)

    async def test_worker_session_and_steering(self):
        self.task['sessions'] = [{'id': 'run-1', 'active': True}]
        view = await self.api()
        self.assertEqual(view['topics'][0].get('sessions'), self.task['sessions'])
        with patch('companion.coordinator_workers.inspect_session', return_value={'messages': [], 'before': None}) as inspect:
            await self.api(404, action='session', topic=1, session='unrelated')
            inspect.assert_not_called()
            await self.api(action='session', topic=1, session='run-1')
            inspect.assert_awaited_once()
        with patch('companion.coordinator_workers.steer', return_value={'delivery':'queued', 'detail':'Pending'}) as steer:
            result = await self.api(action='steer', topic=1, session='run-1', text='Pause')
            self.assertEqual(result['delivery'], 'queued')
            self.gateway.send.assert_not_called()
            view = await self.api(action='message', topic=1, text='Use Ctrl')
            self.assertIn('Pending', view['topics'][0]['delivery'])
            self.assertEqual(steer.await_count, 2)

    async def test_native_topic_end_to_end(self):
        if root := os.getenv('HERMES_CLIENTS_TEST_HERMES'):
            self.enterContext(patch.object(sys, 'path', [str(Path(root).resolve(strict=True)), *sys.path]))
        home = str(self.directory)
        with patch.dict(os.environ, {
            'HOME': home, 'HERMES_HOME': home, 'HERMES_KANBAN_HOME': home,
            'HERMES_DISABLE_LAZY_INSTALLS': '1', 'PATH': os.defpath,
        }, clear=True):
            from hermes_cli import kanban_db as db
            self.assertEqual(db.kanban_db_path(board='default'), self.directory/'kanban.db')
            self.app.state.hermes_clients_runtime[1].coordinator._board = None
            original, = (await self.api(action='create', text='Check CI', run=False))['topics']
            self.assertEqual(original['status'], 'triage')
            await self.api(action='reading', topic=1, version=1)
            view = await self.api(action='message', text='Start topic one.')
            self.assertEqual(view['topics'][0]['status'], 'triage')
            self.assertIn('ready', view['topics'][0]['updates'][0]['text'])
            current, = (await self.api(action='read', topic=1, version=1))['topics']
            self.assertEqual(current['status'], 'ready')
            self.assertEqual(current['task_id'], original['task_id'])
            self.assertEqual(current['version'], 2)
            self.assertEqual(view['messages'][-1]['text'], 'Start topic one.')
            self.gateway.send.assert_not_called()

    async def test_private_view_and_persistent_numbering(self):
        self.assertEqual((await self.client.get('/v1/coordinator')).status_code, 401)
        self.assertEqual((await self.client.post('/v1/coordinator')).status_code, 401)
        self.board.list_tasks.assert_not_called()
        view = await self.api()
        self.assertEqual(view['messages'], [])
        topic, = view['topics']
        self.assertEqual((topic['id'], topic['version'], topic['state']), (1, 1, 'unread'))
        self.restart()
        self.board.list_tasks.return_value.insert(0, dict(self.task, task_id='other'))
        self.assertEqual({t['task_id']: t['id'] for t in (await self.api())['topics']},
                         {'native': 1, 'other': 2})
    async def test_reading_freezes_revision_until_acknowledged(self):
        original, = (await self.api())['topics']
        await self.api(action='reading', topic=1, version=1)
        self.task.update(status='blocked', updates=['Status: started', 'Blocked: need layout'])
        first, = (await self.api())['topics']
        self.assertEqual(first['text'], original['text'])
        self.assertIn('need layout', first['updates'][0]['text'])
        self.restart()
        self.task.update(status='done', updates=[*self.task['updates'], 'Result: shortcuts verified'])
        latest, = (await self.api())['topics']
        self.assertEqual((latest['state'], latest['version']), ('reading', 1))
        self.assertEqual(latest['updates'][:1], first['updates'])
        self.assertEqual(latest, (await self.api())['topics'][0])
        current, = (await self.api(action='read', topic=1, version=1))['topics']
        self.assertEqual(current['state'], 'unread')
        self.assertIn('add shortcuts', current['text'])
        self.assertIn('verified', current['text'])
        self.assertNotIn('need layout', current['text'])
        self.assertNotIn('started', current['text'])
        self.assertEqual(current['history'][0], {'version': 1, 'text': original['text']})
        self.assertEqual(current['updates'], [])
        await self.api(409, action='read', topic=1, version=1)
        read, = (await self.api(action='read', topic=1, version=current['version']))['topics']
        self.assertEqual(read['state'], 'read')
        self.task['updates'].append('Result: keyboard and mouse verified')
        new, = (await self.api())['topics']
        self.assertEqual(new['state'], 'unread')
        self.assertGreater(new['version'], current['version'])
    async def test_dormant_and_immediate_creation(self):
        def create(text, run, key):
            self.assertTrue(key)
            self.board.list_tasks.return_value.append(dict(self.task, task_id=text, status='ready' if run else 'draft'))
            return text

        self.board.create.side_effect = create
        await self.api(400, action='create', text='unsafe', run='false')
        self.board.create.assert_not_called()
        draft = await self.api(action='create', text='later', run=False)
        self.assertEqual(draft['topics'][-1]['status'], 'draft')
        self.board.start.assert_not_called()
        await self.api(action='start', topic=draft['topics'][-1]['id'])
        self.board.start.assert_called_once_with('later')
        ready = await self.api(action='create', text='now', run=True)
        self.assertEqual(ready['topics'][-1]['status'], 'ready')
        self.gateway.send.assert_not_called()

    async def test_snapshots_identify_the_coordinator_session(self):
        self.assertIsNone((await self.api())['session'])
        view = await self.api(action='message', text='Check priorities')
        self.assertEqual(view['session'], 'main')
        self.restart()
        self.assertEqual((await self.api())['session'], 'main')

    async def test_composer_forwards_files_mode_and_request_id(self):
        files = {'clip': dict(id='clip', type='audio/webm', transcript='Use Ctrl'),
                 'plan': dict(id='plan', type='application/pdf', name='plan.pdf')}
        self.media.get.side_effect = files.__getitem__
        key = str(uuid.uuid4())
        view = await self.api(action='message', topic=1, text='Keyboard', files=list(files),
                              mode='queue', requestId=key)
        session, prompt, sent, mode, request = self.gateway.send.await_args.args
        self.assertIsNone(session)
        self.assertEqual((sent, mode, request), (list(files.values()), 'queue', key))
        self.assertEqual(view['messages'][-1]['text'], 'Keyboard\nUse Ctrl')
        self.assertTrue(prompt.endswith('Keyboard\nUse Ctrl'))
        self.media.link.assert_awaited_once_with('main', key, list(files), prompt)
        self.board.comment.assert_called_once_with('native', 'Keyboard\nUse Ctrl')
        await self.api(action='message', files=['clip'], mode='interrupt')
        self.assertEqual(self.gateway.send.await_args.args[3], 'interrupt')

    async def test_invalid_composer_input_cannot_trigger_intent(self):
        for invalid in ({'mode': 'later'}, {'requestId': 'invalid'}, {'files': 'clip'},
                        {'files': ['clip'] * 17}, {'files': [None]}, {'files': ['']}):
            with self.subTest(invalid=invalid):
                await self.api(400, action='message', text='Start topic one.', **invalid)
        self.media.get.assert_not_called()
        self.board.start.assert_not_called()
        self.gateway.send.assert_not_called()

    async def test_attachments_reach_chat_instead_of_being_consumed_as_intents(self):
        item = self.media.get.return_value = dict(id='doc', name='topic 77.pdf', type='application/pdf')
        self.interpret.return_value = {'action': 'clarify', 'text': 'Which task?'}
        for text in ('', 'Create a topic: size', 'Start topic one.', 'Check the file'):
            with self.subTest(text=text):
                view = await self.api(action='message', text=text, files=['doc'], mode='queue')
                self.assertEqual(view['messages'][-1]['text'], text or 'Attached: topic 77.pdf')
                self.assertEqual(self.gateway.send.await_args.args[2], [item])
        self.assertEqual(self.gateway.send.await_count, 4)
        self.interpret.assert_not_called()
        self.board.create.assert_not_called()
        self.board.start.assert_not_called()

    async def test_explicit_create_rejects_other_attachments(self):
        files = {'voice': dict(id='voice', type='audio/webm', transcript='Check shortcuts'),
                 'music': dict(id='music', type='audio/wav', name='song.wav'),
                 'doc': dict(id='doc', type='application/pdf', name='plan.pdf')}
        self.media.get.side_effect = files.__getitem__
        self.board.create.return_value = 'native'
        for ids in (['doc'], ['voice', 'doc'], ['music']):
            with self.subTest(ids=ids):
                await self.api(415, action='create', text='Plan', files=ids)
        self.board.create.assert_not_called()
        self.gateway.send.assert_not_called()

    async def test_explicit_create_from_voice(self):
        self.media.get.return_value = dict(id='voice', type='audio/webm', transcript='Check shortcuts')
        self.board.create.return_value = 'native'
        await self.api(action='create', files=['voice'], run=True)
        self.assertEqual(self.board.create.call_args.args[:2], ('Check shortcuts', True))
        self.gateway.send.assert_not_called()

    async def test_shared_session_voice_and_native_comments(self):
        await self.api(404, action='message', text='no', topic=999)
        await self.api(400, action='message', text='no', topic=True)
        self.media.get.return_value = {'id': 'clip', 'type': 'application/pdf'}
        await self.api(400, action='message', audio='clip', topic=1)
        self.gateway.send.assert_not_called()
        self.board.comment.assert_not_called()
        self.media.get.return_value = {'id': 'clip', 'type': 'audio/webm', 'transcript': 'Use Ctrl'}
        view = await self.api(action='message', audio='clip', topic=1)
        session, text, files, mode, key = self.gateway.send.await_args.args
        self.assertIsNone(session)
        self.assertIn('native', text)
        self.assertIn('Use Ctrl', text)
        self.assertEqual(mode, 'steer')
        self.assertEqual(files, [self.media.get.return_value])
        self.media.link.assert_awaited_once_with('main', key, ['clip'], text)
        self.board.comment.assert_called_once_with('native', 'Use Ctrl')
        self.assertEqual(view['messages'], [{'id': 1, 'text': 'Use Ctrl', 'role': 'user', 'topic': 1}])
        self.restart()
        self.history.history.return_value['messages'] = [
            dict(id='a', role='user', text=text), dict(id='b', role='assistant', text='Checking', toolCalls=['x']),
            dict(id='c', role='assistant', text='Updated')]
        view = await self.api(action='message', text='List priorities', topic=None)
        self.assertEqual(self.gateway.send.await_args.args[0], 'main')
        self.board.comment.assert_called_once()
        self.assertEqual(view['messages'][1:], [dict(id=2, text='Updated', role='assistant', topic=1),
                                              dict(id=3, text='List priorities', role='user', topic=None)])
        self.assertEqual((await self.api())['messages'], view['messages'])

    async def test_numbered_voice_and_message_references(self):
        self.media.get.return_value = {'id': 'clip', 'type': 'audio/webm', 'transcript': 'Regarding topic one, use blue'}
        view = await self.api(action='message', audio='clip')
        self.assertEqual(view['messages'][0]['topic'], 1)
        self.assertIn('add shortcuts', self.gateway.send.await_args.args[1])
        self.board.comment.assert_called_once()
        self.task['updates'].append('Status: finished layout')
        await self.api(action='message', text='Regarding message 1 and version 1, check contrast')
        prompt = self.gateway.send.await_args.args[1]
        self.assertIn('use blue', prompt)
        self.assertIn('started', prompt)
        await self.api(404, action='message', text='Regarding topic 888, do it')

    async def test_voice_create_does_not_launch_without_start(self):
        def create(text, run, key):
            self.board.list_tasks.return_value.append(dict(self.task, task_id=key, title=text, status='triage'))
            return key
        self.board.create.side_effect = create
        self.media.get.return_value = {'id': 'clip', 'type': 'audio/webm',
                                       'transcript': "Let's create a new topic: Review the build"}
        view = await self.api(action='message', audio='clip')
        self.assertEqual(self.board.create.call_args.args[:2], ('Review the build', False))
        self.assertEqual(view['messages'][-1]['topic'], 2)
        self.assertIn('Review the build', view['messages'][-1]['text'])
        self.gateway.send.assert_not_called()

    async def test_reply_appends_to_pinned_card(self):
        await self.api(action='reading', topic=1, version=1)
        await self.api(action='message', text='Reconsider shortcut', topic=1)
        self.history.history.return_value['messages'] = [dict(id='a', role='assistant', text='Use F2 instead')]
        view = await self.api()
        self.assertIn('Use F2 instead', view['topics'][0]['updates'][0]['text'])
        self.assertNotIn('Use F2 instead', view['topics'][0]['text'])

    async def test_concurrent_first_messages_do_not_fork(self):
        await asyncio.gather(*(self.api(action='message', text=t) for t in ('A', 'B')))
        self.assertEqual([call.args[0] for call in self.gateway.send.await_args_list], [None, 'main'])
        self.assertEqual(len((await self.api())['messages']), 2)
    async def test_multiline_facts_drop_superseded_status(self):
        self.task.update(text='Plan: map keys\n- test accessibility\nStatus: waiting', status='done',
                         updates=['Blocked: waiting on spec', 'Result: accessibility passed'])
        topic, = (await self.api())['topics']
        self.assertIn('map keys', topic['text'])
        self.assertIn('test accessibility', topic['text'])
        self.assertNotIn('waiting', topic['text'])
        self.assertIn('accessibility passed', topic['text'])

    async def test_partial_delivery_is_uncertain_and_not_replayed(self):
        self.board.comment.side_effect = ValueError('private')
        result = await self.api(503, action='message', topic=1, text='Check keys')
        self.assertEqual(result, {'uncertain': True})
        self.restart()
        self.assertEqual((await self.api())['messages'][0]['text'], 'Check keys')
        self.gateway.send.assert_awaited_once()
        self.board.comment.assert_called_once()
