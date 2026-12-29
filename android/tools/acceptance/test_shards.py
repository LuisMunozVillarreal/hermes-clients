"""Host checks for the installed-APK runner's shard contract."""
import json
import os
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

import run as acceptance


class ShardTests(unittest.TestCase):
    def test_every_ci_journey_has_a_standalone_recording_step(self):
        workflow = acceptance.ROOT.parent / '.github/workflows/hermes-clients-acceptance.yml'
        steps = workflow.read_text().split('      - ')[1:]
        uploads = [s for s in steps if 'uses: ./android/tools/upload-recording' in s]
        expected = [name for shard, names in acceptance.JOURNEYS.items() if shard for name in names]
        self.assertCountEqual([s.split('journey: ')[-1].strip() for s in uploads], expected)

    def test_invalid_shard_fails_before_device_access(self):
        with patch.object(acceptance.subprocess, 'check_output', return_value='') as adb:
            for bad in ('', 'full', 'Sync', 'setup ', 'setup,sync'):
                with self.subTest(bad=bad), patch.dict(os.environ, BRIDGE_SHARD=bad):
                    with self.assertRaisesRegex(ValueError, 'BRIDGE_SHARD'):
                        acceptance.main()
            adb.assert_not_called()

    def test_journeys_installs_and_evidence_by_shard(self):
        setup = ['01-configuration', '02-upgrade', '03-connection', '03-rejection']
        sync = ['04-sync', '05-cancellation', '06-resume', '06-persistence']
        probe = ['07-recording-failure']
        for shard, expected in [(None, setup + sync + probe), ('setup', setup),
                                ('sync', ['01-bootstrap'] + sync), ('probe', probe + list(acceptance.vpn.JOURNEYS))]:
            with self.subTest(shard=shard), tempfile.TemporaryDirectory() as directory:
                root = Path(directory)
                installs = []
                requests = []
                device = iter(['emulator-5554', '1', 'package:/installed.apk',
                               'Row: 0 body=' + acceptance.SMS_BODY,
                               'Row: 1 body=' + acceptance.CANCEL_SMS_BODY, '123'])
                (root / 'apk').mkdir()
                (root / 'apk/tested.apk').write_bytes(b'tested')

                def adb(*args, **kwargs):
                    if args[1] == 'install':
                        installs.append(Path(args[-1]).name)
                    if args[1] == 'pull':
                        Path(args[-1]).write_bytes(b'tested')

                def flow(name, token, expected_failure=False, *, defer_video=None):
                    self.assertTrue((acceptance.ROOT / f'tools/acceptance/flows/{name}.yaml').exists())
                    self.assertEqual(expected_failure, name in probe)
                    self.assertEqual(installs[-1], 'baseline.apk' if name == setup[0] else 'tested.apk')
                    if name == '03-rejection':
                        requests.append({'path': '/archive', 'status': 401})
                    if name in setup or name == '01-bootstrap':
                        requests.append({'path': '/archive', 'status': 200})
                        if name == '03-rejection':
                            requests.append({'path': '/reconcile', 'status': 200})
                    elif name in ('06-resume', '06-persistence'):
                        phase = (root / 'phase').read_text()
                        requests.append({'path': '/archive', 'status': 200, 'phase': phase, 'device_get': True})
                        if name == '06-resume':
                            requests.append({'path': '/batches', 'status': 200, 'phase': phase, 'posted_records': 1})
                    return {'journey': name, 'passed': True, 'expected_failure_probe': expected_failure}

                def vpn_suite(state, token, results, journey, events):
                    results.extend(journey(name, token) for name in acceptance.vpn.JOURNEYS)
                    return {'verified_call_and_sms': True}

                with (patch.object(acceptance.vpn, 'run_vpn', vpn_suite), patch.dict(os.environ), patch.object(acceptance, 'OUT', root),
                      patch.object(acceptance, 'STATE', root), patch.object(acceptance, 'run', adb),
                      patch.object(acceptance.subprocess, 'check_output', side_effect=device),
                      patch.object(acceptance.subprocess, 'run'), patch.object(acceptance.subprocess, 'Popen') as server,
                      patch.object(acceptance.ssl, 'create_default_context'),
                      patch.object(acceptance.urllib.request, 'urlopen') as urlopen,
                      patch.object(acceptance, 'events', return_value=requests),
                      patch.object(acceptance, 'journey', flow),
                      patch.object(acceptance, 'finish_cancellation', return_value={}) as cancel,
                      patch.object(acceptance, 'assert_archive', return_value={}) as archive):
                    os.environ.pop('BRIDGE_SHARD', None)
                    if shard is not None:
                        os.environ['BRIDGE_SHARD'] = shard
                    urlopen.return_value.__enter__.return_value.status = 200
                    acceptance.main()
                summary = json.loads((root / 'summary.json').read_text())
                self.assertEqual([row['journey'] for row in summary], expected)
                self.assertEqual(installs, (['baseline.apk'] if setup[0] in expected else []) + ['tested.apk'])
                self.assertTrue(server.called)
                checks = json.loads((root / 'receiver-assertions.json').read_text())
                self.assertTrue(checks['installed_apk_hash_matches'])
                self.assertEqual('verified_call_and_sms' in checks, shard == 'probe')
                self.assertEqual('configuration_and_connection_no_upload' in checks, setup[0] in expected)
                self.assertEqual('bootstrap_no_upload' in checks, shard == 'sync')
                self.assertEqual('cancellation_no_upload' in checks, sync[0] in expected)
                self.assertEqual(cancel.called, sync[0] in expected)
                self.assertEqual(archive.call_count, 4 if sync[0] in expected else 0)
