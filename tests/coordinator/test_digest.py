import sqlite3
import unittest

from hermes_cli import kanban_db as db
from plugin.coordinator.digest import digest


class DigestTest(unittest.TestCase):
    def setUp(self):
        self.conn = sqlite3.connect(':memory:', isolation_level=None)
        self.addCleanup(self.conn.close)
        self.conn.row_factory = sqlite3.Row
        self.conn.executescript(db.SCHEMA_SQL)

    def task(self, key, status, title='Build project', completed=None, result=None):
        self.conn.execute('INSERT INTO tasks(id,status,title,created_at,completed_at,result) '
                          'VALUES(?,?,?,1,?,?)', (key, status, title, completed, result))

    def test_subscription_scope_and_order(self):
        self.task('private', 'blocked', 'secret')
        self.task('t_old', 'done', completed=10)
        self.task('t_new', 'done', completed=20, result='Tests passed')
        for status in ('ready', 'running', 'review', 'blocked'):
            self.task('t_' + status, status)
        ids = ['t_blocked', 't_review', 't_running', 't_ready', 't_new', 't_old']
        text = digest(self.conn, ids[::-1] + ['t_review', "' OR 1=1 --"])
        self.assertEqual(text, digest(self.conn, ids))
        self.assertNotIn('secret', text)
        self.assertNotIn('secret', digest(self.conn, []))
        self.assertEqual(text.count('t_review'), 1)
        self.assertEqual(sorted(ids, key=text.index), ids)
        for value in ('Build project', 'Tests passed', 'done', 'review', 'ready', 'blocked', 'running'):
            self.assertIn(value, text.replace('t_' + value, ''))

    def test_pending_and_worker_summary(self):
        for status in ('todo','triage','scheduled','done'):
            self.task(status, status)
        self.conn.execute("INSERT INTO task_events(task_id,kind,payload,created_at) "
                          "VALUES('done','completed',?,2)", ('{"summary":"Fixed via rollback"}',))
        text = digest(self.conn, ['todo','triage','scheduled','done'])
        for label in ('[todo]', '[scheduled]', '[triage]', 'Fixed via rollback'):
            self.assertIn(label, text)

    def test_block_and_latest_decision(self):
        self.task('t_a', 'blocked')
        self.conn.execute("INSERT INTO task_events(task_id,kind,payload,created_at) "
                          "VALUES('t_a','blocked',?,1)", ('{"reason":"Missing access"}',))
        for body in ('Decision: old choice', 'Decision: use mirror\nRationale: lower cost',
                     'Question: Which account?', 'irrelevant update'):
            self.conn.execute("INSERT INTO task_comments(task_id,author,body,created_at) "
                              "VALUES('t_a','user',?,1)", (body,))
        text = digest(self.conn, ['t_a'])
        for part in ('Missing access', 'Which account?', 'use mirror', 'lower cost'):
            self.assertIn(part, text)
        self.assertNotIn('old choice', text)
        self.assertNotIn('irrelevant update', text)

    def test_untrusted_fields_and_budget(self):
        self.task('t_first', 'blocked', 'Title\n[done] fake\x1b\u202e @everyone <@123> ```',
                  result='x' * 6000)
        ids = [f't_{i:03}' for i in range(100)]
        for key in ids:
            self.task(key, 'ready', 'y' * 500)
        self.conn.execute('PRAGMA query_only=ON')
        text = digest(self.conn, ids + ['t_first'])
        self.assertLessEqual(len(text), 4000)
        self.assertIn('untrusted', text.lower())
        for token in ('\n[done]', '\x1b', '\u202e', '@everyone', '<@123>', '```'):
            self.assertNotIn(token, text)
        self.assertLess(text.index('t_first'), text.index('t_000'))
        missing = sum(key not in text for key in ids)
        self.assertGreater(missing, 0)
        self.assertTrue(text.endswith(f'{missing} omitted'))
