"""Pin the native entry point and device state for every installed-APK journey."""
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

import run


NOTIFY = {'POST_NOTIFICATIONS'}
SMS = NOTIFY | {'READ_SMS'}
PERMISSIONS = SMS | {'READ_CALL_LOG', 'READ_CONTACTS', 'RECORD_AUDIO'}
# None preserves permissions. Cancellation and resume must also preserve the process.
CONTRACT = {
    '01-configuration': ('Setup#configuration', set()),
    '01-bootstrap': ('Setup#bootstrap', set()),
    '02-upgrade': ('Setup#upgrade', set()),
    '03-connection': ('Setup#connection', set()),
    '03-rejection': ('Setup#rejection', set()),
    '04-sync': ('Sync#sync', SMS),
    '05-cancellation': ('Sync#cancellation', None),
    '06-resume': ('Sync#resume', None),
    '06-persistence': ('Sync#persistence', SMS),
    '07-recording-failure': ('Probe#failure', None),
    '08-vpn-setup': ('Vpn#setup', NOTIFY),
    '09-vpn-test': ('Vpn#connection', NOTIFY),
    '10-vpn-sync': ('Vpn#sync', SMS),
    '11-existing-vpn': ('Vpn#existing', SMS | {'READ_CALL_LOG'}),
    '12-existing-vpn-unavailable': ('Vpn#unavailable', NOTIFY),
}


class AutomationTests(unittest.TestCase):
    def test_all_journeys_have_unique_native_methods_and_matching_permissions(self):
        expected = [name for shard, names in run.JOURNEYS.items() if shard for name in names]
        self.assertCountEqual(list(CONTRACT), expected)
        self.assertEqual(run.METHODS, {name: method for name, (method, _) in CONTRACT.items()})
        self.assertEqual(len(set(run.METHODS.values())), len(expected))
        for name, (method, grants) in CONTRACT.items():
            with self.subTest(name=name), patch.object(run, 'run') as adb:
                cls, test = method.split('#')
                source = run.ROOT / f'automation/src/main/java/com/lm3labs/automation/{cls}.kt'
                self.assertRegex(source.read_text(), rf'@Test\s+fun {test}\(')
                run.prepare_native(name)
                if name in ('05-cancellation', '06-resume'):
                    adb.assert_not_called()
                    body = source.read_text().split(f'fun {test}()', 1)[1].split('\n    }', 1)[0]
                    self.assertNotRegex(body, r'\b(?:restart|launch)\(')
                    continue
                calls = [c.args for c in adb.call_args_list]
                initial = [('adb', 'shell', 'am', 'force-stop', run.PACKAGE)]
                if name in ('01-configuration', '01-bootstrap'):
                    initial.append(('adb', 'shell', 'pm', 'clear', run.PACKAGE))
                self.assertEqual(calls[:len(initial)], initial)
                changes = [] if grants is None else [
                    ('adb', 'shell', 'pm', 'grant' if p in grants else 'revoke',
                     run.PACKAGE, 'android.permission.' + p) for p in PERMISSIONS]
                self.assertCountEqual(calls[len(initial):], changes)

    def test_failure_still_collects_video_and_fails_journey(self):
        with (tempfile.TemporaryDirectory() as tmp, patch.object(run, 'OUT', Path(tmp)),
              patch.object(run, 'run'),
              patch('native.execute', side_effect=AssertionError('unexpected')) as execute,
              patch.object(run, 'verify_video', return_value={'file': 'evidence.mp4'}) as video):
            row = run.journey('03-connection', 'synthetic')
            self.assertEqual(row['engine'], 'uiautomator')
            self.assertGreaterEqual(row['journey_seconds'], 0)
            self.assertFalse(row['passed'])
            self.assertEqual(row['error'], 'unexpected')
            execute.assert_called_once_with(Path(tmp) / 'journeys/03-connection', 'Setup#connection', 'synthetic', False)
            video.assert_called_once()
