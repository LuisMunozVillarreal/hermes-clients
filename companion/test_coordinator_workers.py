"""Use a disposable native board and authority. No model, gateway or dispatcher."""
import json
import os
import tempfile
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import patch

from companion import coordinator_board as board


class WorkerTest(unittest.IsolatedAsyncioTestCase):
    def setUp(self):
        home = self.enterContext(tempfile.TemporaryDirectory())
        self.enterContext(patch.dict(os.environ, {
            'HOME': home, 'HERMES_HOME': home, 'HERMES_KANBAN_HOME': home,
            'HERMES_DISABLE_LAZY_INSTALLS': '1', 'PATH': os.defpath,
        }, clear=True))
        from hermes_cli import kanban_db as db
        from persistence.authority.bindings import local_session_id
        self.db = db
        self.home = Path(home).resolve()
        self.assertEqual(db.kanban_db_path(board='default'), self.home / 'kanban.db')
        self.conn = self.enterContext(board._connection())
        self.key = board.create('Check backups', True, 'one')
        task = db.claim_task(self.conn, self.key)
        assert task and task.current_run_id and task.claim_lock
        self.lock = task.claim_lock
        self.run_id = task.current_run_id
        self.request = 'kanban:' + json.dumps(['default', self.key, self.run_id], separators=(',', ':'))
        self.sid = local_session_id(str(self.home), 'dispatcher', self.request)
        self.marker = dict(session_id=self.sid, request_id=self.request, db=str(self.home / 'state.db'))
        with db.write_txn(self.conn):
            db._append_event(self.conn, self.key, 'owner_admitted', self.marker, run_id=self.run_id)

    def finish(self):
        self.assertTrue(self.db.complete_task(self.conn, self.key, result='Done',
                                             expected_run_id=self.run_id, fire_lifecycle_hook=False))

    async def test_list_admitted_attempt_not_creator(self):
        self.conn.execute("UPDATE tasks SET session_id='creator' WHERE id=?", (self.key,))
        self.assertEqual(board.list_tasks()[0]['sessions'], [{'id': self.sid, 'active': True}])
        self.finish()
        self.assertEqual(board.list_tasks()[0]['sessions'], [{'id': self.sid, 'active': False}])
    def workspace(self, **overrides):
        from companion.history import History
        from gateway.session_authority import SessionAuthority
        from persistence.authority.bindings import NewSessionBinding
        from persistence_assembly import open_persistence, profile_scope, store_location

        store = self.enterContext(open_persistence(profile_scope(home=self.home)))
        self.assertEqual(str(store_location(store.scope)), self.marker['db'])
        epoch = store.runtime.begin_epoch(instance_id='test')
        authority = SessionAuthority(None, profile_id=str(self.home), instance_id='test',
                                     persistence=store, epoch=epoch)
        context = dict(board='default', task_id=self.key, run_id=self.run_id,
                       claim_lock=self.lock, db=str(self.home / 'kanban.db'))
        context.update(overrides)
        stamp = '2026-01-01T00:00:00+00:00'
        store.bindings.reserve(epoch=epoch, owner=None, binding=NewSessionBinding(
            profile_id=str(self.home), principal_id='dispatcher', request_id=self.request,
            session_id=self.sid, route='local:' + self.sid, created_source='kanban',
            entry=dict(session_id=self.sid, created_at=stamp, updated_at=stamp,
                       origin={'chat_id': self.sid, 'platform': 'local'}),
            policy=dict(source='kanban', model=None, cwd=None, request_json='{}',
                        kanban_json=json.dumps(context))))
        history = History(authority, self.home / 'bridge')
        self.addAsyncCleanup(history.close)
        return SimpleNamespace(history=history)

    async def test_inspect_real_paged_transcript(self):
        space = self.workspace()
        from persistence.conversation.messages import NewMessage
        for i in range(103):
            space.history._store.messages.append(self.sid, NewMessage('assistant', f'row {i}'))
        space.history._store.messages.append(self.sid, NewMessage('system', 'private'))
        self.finish()
        from companion import coordinator_workers as workers
        page = await workers.inspect_session(space, self.key, self.sid)
        self.assertTrue(page['before'])
        older = await workers.inspect_session(space, self.key, self.sid, page['before'])
        self.assertIsNone(older['before'])
        self.assertEqual(older['messages'] + page['messages'],
                         [{'role': 'assistant', 'text': f'row {i}'} for i in range(103)])
        for task, sid in [(self.key, 'creator'), (board.create('Other', True, 'other'), self.sid)]:
            with self.assertRaises(ValueError):
                await workers.inspect_session(space, task, sid)
    async def test_no_hook_or_finished_worker_persists_only_one_comment_per_send(self):
        from companion import coordinator_workers as workers
        space = self.workspace()
        response = await workers.steer(space, self.key, self.sid, 'Check Tuesday')
        self.assertEqual(response['delivery'], 'comment')
        self.finish()
        response = await workers.steer(space, self.key, self.sid, 'What changed?')
        self.assertEqual(response['delivery'], 'comment')
        self.assertIn('closed', response['detail'])
        self.assertEqual(board.list_tasks()[0]['updates'], ['Check Tuesday', 'What changed?'])
        self.assertEqual(self.db.get_task(self.conn, self.key).status, 'done')
        self.assertEqual(len(self.db.list_runs(self.conn, self.key)), 1)
    async def test_native_worker_picks_up_once_at_tool_boundary(self):
        from agent.interrupt_control import InterruptControlMixin
        from agent.session_worktrees import recording_nested_calls
        from agent.turn_iteration_prep import _deliver_pending_steer_at_tool_tail
        from hermes_cli.plugins import PluginContext, PluginManager, PluginManifest
        from tools.calls import _apply_transform_tool_result_hook
        from tools.context import CallIds
        from companion import coordinator_workers as workers

        space = self.workspace()
        lock = self.lock
        with self.db.write_txn(self.conn):
            self.db._append_event(self.conn, self.key, 'worker_bound',
                                  dict(pid=os.getpid(), claim_lock=lock), run_id=self.run_id)
        self.enterContext(patch.dict(os.environ, HERMES_KANBAN_TASK=self.key,
            HERMES_KANBAN_RUN_ID=str(self.run_id), HERMES_KANBAN_CLAIM_LOCK=lock,
            HERMES_KANBAN_BOARD='default', HERMES_KANBAN_DB=str(self.home / 'kanban.db')))
        manager = PluginManager(str(self.home))
        self.enterContext(patch('hermes_cli.plugins._delivery_manager', return_value=manager))
        class Worker(InterruptControlMixin):
            platform = 'kanban'
            session_id = ''

        agent = Worker()
        agent.session_id = self.sid

        def tool_result():
            with recording_nested_calls(agent):
                result = _apply_transform_tool_result_hook('read_file', {}, 'original', 1,
                    CallIds(session_id=agent.session_id, conversation_id=self.sid))
                self.assertEqual(result, 'original')

        workers.register_worker(PluginContext(PluginManifest('test'), manager))
        manager.invoke_hook('pre_llm_call', session_id=self.sid, platform='kanban')
        response = await workers.steer(space, self.key, self.sid, 'Check Tuesday')
        self.assertEqual(response['delivery'], 'queued')
        agent.session_id = 'another'
        tool_result()
        self.assertIsNone(agent._drain_pending_steer())
        agent.session_id = self.sid
        tool_result()
        messages = [{'role': 'tool', 'content': 'original'}]
        self.assertTrue(_deliver_pending_steer_at_tool_tail(agent, messages))
        self.assertEqual(messages[-1]['role'], 'user')
        self.assertIn('Check Tuesday', messages[-1]['content'])
        tool_result()
        self.assertIsNone(agent._drain_pending_steer())
        self.assertEqual(board.list_tasks()[0]['updates'], ['Check Tuesday'])
        await workers.steer(space, self.key, self.sid, 'Too late')
        self.finish()
        tool_result()
        self.assertIsNone(agent._drain_pending_steer())

    async def test_persisted_steer_shows_user_words(self):
        from agent.prompt_builder import steer_user_row
        from persistence.conversation.messages import NewMessage
        from companion import coordinator_workers as workers
        space = self.workspace()
        space.history._store.messages.append(self.sid, NewMessage(**steer_user_row('Tuesday')))
        page = await workers.inspect_session(space, self.key, self.sid)
        self.assertEqual(page['messages'], [{'role': 'user', 'text': 'Tuesday'}])

    async def test_expired_worker_is_not_live(self):
        self.conn.execute('UPDATE task_runs SET claim_expires=1 WHERE id=?', (self.run_id,))
        self.assertFalse(board.list_tasks()[0]['sessions'][0]['active'])

    async def test_mismatched_authority_receipt_refuses_read_and_write(self):
        from companion import coordinator_workers as workers
        space = self.workspace(task_id='unrelated')
        with self.assertRaises(ValueError):
            await workers.inspect_session(space, self.key, self.sid)
        with self.assertRaises(ValueError):
            await workers.steer(space, self.key, self.sid, 'Do not deliver')
        self.assertEqual(board.list_tasks()[0]['updates'], [])
