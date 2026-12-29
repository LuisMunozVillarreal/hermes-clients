import os
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch
from contextlib import closing


class BoardTest(unittest.TestCase):
    def test_real_board(self):
        from hermes_cli import kanban_db as db
        from hermes_cli.kanban_db_connect import connect
        from companion import coordinator_board as board
        with tempfile.TemporaryDirectory() as home, patch.dict(os.environ, HERMES_HOME=home,
                HERMES_KANBAN_HOME=home, HERMES_KANBAN_DB=''):
            self.assertEqual(db.kanban_db_path(board='default'), Path(home)/'kanban.db')
            with closing(connect(board='default')) as conn:
                other = db.create_task(conn, title='Unrelated')
                key = board.create('Check backups', False, 'one')
                self.assertEqual(key, board.create('Check backups', False, 'one'))
                self.assertEqual(board.list_tasks()[0]['status'], 'triage')
                for action in [board.start, lambda task: board.comment(task, 'test')]:
                    with self.assertRaises(ValueError):
                        action(other)
                board.comment(key, 'Look at Tuesday')
                board.start(key)
                planned = db.get_task(conn, key)
                assert planned is not None
                self.assertEqual(planned.status, 'ready')
                self.assertEqual(planned.assignee, 'default')
                running = board.create('Check logs', True, 'two')
                queued = db.get_task(conn, running)
                assert queued is not None
                self.assertEqual(queued.status, 'ready')
                tasks = {t['task_id']:t for t in board.list_tasks()}
                self.assertEqual(set(tasks), {key,running})
                self.assertIn('Look at Tuesday', tasks[key]['updates'])
                self.assertIn('Check backups', tasks[key]['text'])
