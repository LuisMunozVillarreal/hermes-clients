"""The installed app and receiver contract must be the same under either driver."""
import os
from pathlib import Path
import re
import tempfile
import unittest
from unittest.mock import patch

import run


class AutomationTests(unittest.TestCase):
    def test_all_journeys_have_unique_native_methods_and_matching_permissions(self):
        expected = [name for shard, names in run.JOURNEYS.items() if shard for name in names]
        self.assertCountEqual(run.METHODS, expected)
        self.assertEqual(len(set(run.METHODS.values())), len(expected))
        for name, method in run.METHODS.items():
            cls, test = method.split('#')
            source = run.ROOT / f'automation/src/main/java/com/lm3labs/automation/{cls}.kt'
            self.assertRegex(source.read_text(), rf'@Test\s+fun {test}\(')
            flow = (run.ROOT / f'tools/acceptance/flows/{name}.yaml').read_text()
            if 'shared/save-receiver' in flow:
                flow += (run.ROOT / 'tools/acceptance/flows/shared/save-receiver.yaml').read_text()
            with self.subTest(name=name), patch.object(run, 'run') as adb:
                run.prepare_native(name)
                calls = [c.args[2:] for c in adb.call_args_list]
                if name in ('05-cancellation', '06-resume'):
                    self.assertEqual(calls, [])
                    continue
                self.assertIn(('am', 'force-stop', run.PACKAGE), calls)
                self.assertEqual(('pm', 'clear', run.PACKAGE) in calls, 'clearState: true' in flow)
                self.assertEqual({c[-1] for c in calls if c[:2] == ('pm', 'grant')},
                                 set(re.findall(r'(android\.permission\.\w+): allow', flow)))
                if 'all: deny' in flow:
                    self.assertEqual({c[-1] for c in calls if c[:2] in [('pm', 'grant'), ('pm', 'revoke')]},
                                     {'android.permission.' + p for p in ('READ_SMS', 'READ_CALL_LOG',
                                          'READ_CONTACTS', 'POST_NOTIFICATIONS', 'RECORD_AUDIO')})

    def test_failure_still_collects_video_and_fails_journey(self):
        with (tempfile.TemporaryDirectory() as tmp, patch.object(run, 'OUT', Path(tmp)),
              patch.dict(os.environ, BRIDGE_ENGINE='uiautomator'), patch.object(run, 'run'),
              patch('native.execute', side_effect=AssertionError('unexpected')) as execute,
              patch.object(run, 'verify_video', return_value={'file': 'evidence.mp4'}) as video):
            row = run.journey('03-connection', 'synthetic')
            self.assertFalse(row['passed'])
            self.assertEqual(row['error'], 'unexpected')
            execute.assert_called_once_with(Path(tmp) / 'journeys/03-connection', 'Setup#connection', 'synthetic', False)
            video.assert_called_once()

    def test_invalid_engine_rejected_before_adb(self):
        with patch.dict(os.environ, BRIDGE_ENGINE='typo'), patch.object(run.subprocess, 'check_output') as adb:
            with self.assertRaisesRegex(ValueError, 'BRIDGE_ENGINE'):
                run.main()
            adb.assert_not_called()
