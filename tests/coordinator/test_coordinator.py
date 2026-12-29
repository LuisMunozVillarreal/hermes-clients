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

    def test_desktop_skill_without_thread_registration(self):
        from hermes_cli.plugins import discover_plugins, get_plugin_manager
        from tools.skills_tool import skill_view
        discover_plugins(force=True)
        self.assertEqual(get_plugin_manager().find_plugin_skill(SKILL),
                         self.plugin / 'skills/coordinator-mode/SKILL.md')
        skill = json.loads(skill_view(name=SKILL))
        self.assertTrue(skill['success'], skill)
        self.assertNotIn('manage.py', skill['content'])
        self.assertFalse((self.plugin / 'manage.py').exists())
        self.assertFalse((self.plugin / 'coordinator').exists())
        self.assertTrue((self.plugin / 'companion/coordinator.py').is_file())
        self.assertTrue(get_plugin_manager().has_hook('transform_tool_result'))
        self.assertFalse(self.board.exists())
