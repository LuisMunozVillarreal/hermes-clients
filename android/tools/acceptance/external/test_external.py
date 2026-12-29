import subprocess
import unittest
from unittest.mock import patch

import external


class FixtureTest(unittest.TestCase):
    @patch('subprocess.run')
    def test_config_only_on_stdin(self, run):
        run.return_value = subprocess.CompletedProcess([], 0, '')
        external._send(('-s', 'emulator-5554'), 'sensitive input')
        self.assertNotIn('sensitive input', str(run.call_args.args))
        self.assertEqual(run.call_args.kwargs['input'], 'sensitive input')

    @patch('subprocess.run')
    def test_active_requires_owner_report(self, run):
        for report, expected in [('ServiceRecord external', False), ('  EXTERNAL_VPN_UP', True)]:
            run.side_effect = [subprocess.CompletedProcess([], 0, s)
                               for s in ('emulator-5554', '1', '35', report)]
            self.assertEqual(external.active(), expected)

    @patch('subprocess.run')
    def test_refuses_other_targets_before_mutation(self, run):
        for replies in [('phone',), ('emulator-5554', '0'), ('emulator-5554', '1', '34')]:
            run.reset_mock()
            run.side_effect = [subprocess.CompletedProcess([], 0, s) for s in replies]
            with self.assertRaises(RuntimeError):
                external.stop()
            self.assertEqual(run.call_count, len(replies))
