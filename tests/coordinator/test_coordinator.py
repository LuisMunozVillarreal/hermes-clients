"""Exercise the packaged plugin with Hermes discovery and a disposable default board."""
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

APP = Path(__file__).resolve().parents[2]
ROUTE = dict(owner_id='11', thread_id='22', guild_id='33', parent_chat_id='44')
SKILL = 'hermes-clients:coordinator-mode'


class TestCoordinator(unittest.TestCase):
    def setUp(self):
        tmp = self.enterContext(tempfile.TemporaryDirectory())
        self.home = Path(tmp)
        self.enterContext(patch.dict(os.environ, clear=True, HOME=tmp, HERMES_HOME=tmp,
                                     HERMES_KANBAN_HOME=tmp, TMPDIR=tmp, PATH=os.environ['PATH'],
                                     HERMES_DISABLE_LAZY_INSTALLS='1'))
        from hermes_cli import kanban_db as kb
        self.board = self.home / 'kanban.db'
        self.assertEqual(kb.kanban_db_path(board='default'), self.board)
        self.plugin = self.home / 'plugins' / 'hermes-clients'
        subprocess.run([sys.executable, '-B', APP / 'tools/package_plugin.py', self.plugin],
                       cwd=tmp, check=True)
        (self.home / 'config.yaml').write_text('plugins:\n  isolation: in_process\n  enabled: [hermes-clients]\n')
        self.config = self.home / 'bridge-coordinator.json'

    def turn(self, session='s1', thread='22', owner='11', platform='discord', **kwargs):
        from gateway.session_context import set_session_vars, clear_session_vars
        from hermes_cli.plugins import invoke_hook
        tokens = set_session_vars(platform=platform, thread_id=thread, chat_id=thread,
                                  user_id=owner, session_id=session)
        try:
            return invoke_hook('pre_llm_call', session_id=session, platform=platform, **kwargs)
        finally:
            clear_session_vars(tokens)

    def test_packaged_route(self):
        from hermes_cli.plugins import discover_plugins, get_plugin_manager
        from tools.skills_tool import skill_view
        manager = get_plugin_manager()
        for config in (None, {'owner_id': '11'}, dict(ROUTE, guild_id='invalid')):
            if config:
                self.config.write_text(json.dumps(config))
                with self.assertLogs(level='WARNING') as log:
                    discover_plugins(force=True)
                self.assertIn('coordinator disabled', ' '.join(log.output))
            else:
                discover_plugins(force=True)
            self.assertIsNone(manager.find_plugin_skill(SKILL))
            self.assertEqual(self.turn(), [])
        self.config.write_text(json.dumps(ROUTE))
        discover_plugins(force=True)
        self.assertEqual(manager.find_plugin_skill(SKILL), self.plugin / 'skills/coordinator-mode/SKILL.md')
        skill = json.loads(skill_view(name=SKILL))
        self.assertTrue(skill['success'], skill)
        self.assertIn('manage.py', skill['content'])
        self.assertTrue((Path(skill['skill_dir']).parents[1] / 'manage.py').is_file())
        self.assertTrue((self.plugin / 'dashboard/manifest.json').is_file())
        for args in (dict(thread='other'), dict(owner='other'), dict(platform='telegram'),
                     dict(parent_session_id='s1'), dict(sender_id='other')):
            self.assertEqual(self.turn(**args), [])
        with patch.dict(os.environ, HERMES_KANBAN_TASK='worker'):
            self.assertEqual(self.turn(), [])
        self.assertFalse(self.board.exists())
        result, = self.turn()
        self.assertIn(SKILL, result['context'])
        self.assertIn('No linked tasks', result['context'])

    def helper(self, action, payload=None):
        from hermes_cli import kanban_db as kb
        env = dict(os.environ, PYTHONPATH=str(Path(kb.__file__).resolve().parents[1]))
        # Verify resolution in the fresh interpreter too, before the helper can open a board.
        guard = ('import runpy, sys; from pathlib import Path; from hermes_cli import kanban_db as kb; '
                 'assert kb.kanban_db_path(board="default") == Path.cwd() / "kanban.db"; '
                 'sys.argv.pop(0); sys.path.insert(0, str(Path(sys.argv[0]).parent)); '
                 'runpy.run_path(sys.argv[0], run_name="__main__")')
        return subprocess.run([sys.executable, '-B', '-c', guard, self.plugin / 'manage.py', action],
                              env=env, cwd=self.home, input=json.dumps(payload), text=True,
                              capture_output=True, timeout=30)

    def test_helper_and_refresh_after_compaction(self):
        from hermes_cli import kanban_db as kb, kanban_db_notify as notify
        from hermes_cli.kanban_db_connect import connect
        from hermes_cli.plugins import discover_plugins
        request = dict(key='123:1', title='Investigate deployment', body='Read only. Find the cause.')
        disabled = self.helper('start', request)
        self.assertIn('disabled', disabled.stderr)
        self.assertNotEqual(disabled.returncode, 0)
        self.assertFalse(self.board.exists())
        self.config.write_text(json.dumps(ROUTE))
        discover_plugins(force=True)
        self.assertIn('No linked tasks', self.turn()[0]['context'])
        conn = connect(self.board)
        self.addCleanup(conn.close)
        other = kb.create_task(conn, title='private other task')
        notify.add_notify_sub(conn, task_id=other, platform='discord', chat_id='22',
                              thread_id='22', user_id='99')
        first = self.helper('start', request)
        self.assertEqual(first.returncode, 0, first.stderr)
        tid, status = first.stdout.split()
        self.assertEqual(status, 'ready')
        self.assertEqual(self.helper('start', request).stdout, first.stdout)
        self.assertEqual(json.loads(self.helper('list').stdout), [tid])
        task = kb.get_task(conn, tid)
        assert task is not None
        self.assertEqual(task.assignee, 'default')
        self.assertEqual(task.body, request['body'] + '\nSource: https://discord.com/channels/33/22/123')
        sub, = notify.list_notify_subs(conn, tid)
        self.assertEqual((sub['platform'], sub['chat_id'], sub['thread_id'], sub['user_id'],
                          sub['chat_type'], sub['notifier_profile'], sub['delivery_mode']),
                         ('discord', '22', '22', '11', 'thread', 'default', 'notify'))
        self.assertEqual(sub['delivery_metadata'], {'parent_chat_id': '44', 'guild_id': '33',
                                                    'chat_type': 'thread'})
        for session in ('s2', 's3'):
            decision = f'Decision: read only because CI is active in {session}'
            kb.add_comment(conn, tid, 'owner', decision)
            result, = self.turn(session)
            text = result['context']
            self.assertIn(tid, text)
            self.assertIn(decision, text)
            self.assertNotIn(other, text)
            self.assertNotIn('private other task', text)
            self.assertTrue(text.endswith(self.helper('status').stdout.strip()))
