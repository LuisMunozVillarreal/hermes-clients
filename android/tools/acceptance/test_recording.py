"""Exercise the journey evidence gate with real clean/corrupt encoded packets."""
from contextlib import nullcontext
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import threading
import unittest
from unittest.mock import patch

import run as acceptance


class RecordingTests(unittest.TestCase):
    def test_corrupt_packet_fails_even_when_ffmpeg_recovers_frames(self):
        self.check_recording(corrupt=True)

    def test_clean_recording_passes(self):
        self.check_recording(corrupt=False)

    def test_decoder_error_with_zero_exit_is_rejected(self):
        # FFmpeg 6.1 can report a decoder-thread error under -xerror yet exit 0.
        self.check_recording(corrupt=False, zero_exit_error=True)

    def check_recording(self, corrupt, zero_exit_error=False):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            video = root / 'input.mp4'
            subprocess.run(['ffmpeg', '-v', 'error', '-f', 'lavfi', '-i',
                'testsrc2=size=64x64:rate=10', '-t', '2', '-c:v', 'mpeg4',
                '-g', '1', str(video)], check=True)
            if corrupt:
                packets = json.loads(subprocess.check_output(['ffprobe', '-v', 'error',
                    '-show_packets', '-of', 'json', str(video)], text=True))['packets']
                packet = packets[4]
                data = bytearray(video.read_bytes())
                start, size = int(packet['pos']), int(packet['size'])
                data[start:start + size] = bytes(size)
                video.write_bytes(data)
                # This is a recoverable decoder error, not a missing MP4 header.
                loose = subprocess.run(['ffmpeg', '-v', 'error', '-i', str(video),
                    '-f', 'null', '-'], capture_output=True, text=True)
                self.assertEqual(loose.returncode, 0)
                self.assertTrue(loose.stderr)
            real_run = subprocess.run

            def execute(args, **kwargs):
                if zero_exit_error and args[0] == 'ffmpeg':
                    return subprocess.CompletedProcess(args, 0, stderr='Error processing packet in decoder')
                if args[0] != 'maestro':
                    return real_run(args, **kwargs)
                report = Path(args[args.index('--output') + 1])
                report.write_text('<testsuites><testsuite><testcase name="fixture"/></testsuite></testsuites>')
                recordings = Path(args[args.index('--test-output-dir') + 1])
                recordings.mkdir()
                shutil.copyfile(video, recordings / 'recording.mp4')
                return subprocess.CompletedProcess(args, 0)

            with patch.object(acceptance, 'OUT', root / 'out'), patch.object(subprocess, 'run', side_effect=execute):
                result = acceptance.journey('recording-regression', 'synthetic-token')
            self.assertEqual(result['passed'], not (corrupt or zero_exit_error), result)
            if corrupt or zero_exit_error:
                self.assertIn('video_error', result)
            else:
                self.assertGreater(int(result['video']['streams'][0]['nb_read_frames']), 0)


class RecordingPipelineTests(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)
        (self.root / 'apk').mkdir()
        (self.root / 'apk/tested.apk').write_bytes(b'tested')
        self.video = self.root / 'input.mp4'
        subprocess.run(['ffmpeg', '-v', 'error', '-f', 'lavfi', '-i',
            'testsrc2=size=64x64:rate=10', '-t', '1', '-c:v', 'mpeg4', str(self.video)], check=True)
        self.started = threading.Event()
        self.next_flow = threading.Event()
        self.workers = set()
        self.requests = []
        self.bad_video = None
        self.failed_flow = None
        self.drivers = set()
        self.driver_installs = []
        self.maestro_commands = []
        self.real_run = subprocess.run
        self.enterContext(patch.dict(os.environ, BRIDGE_SHARD='setup', GITHUB_ACTIONS='true'))
        self.enterContext(patch.object(acceptance, 'OUT', self.root))
        self.enterContext(patch.object(acceptance, 'STATE', self.root))
        self.enterContext(patch.object(acceptance, 'receiver', return_value=nullcontext()))
        self.enterContext(patch.object(acceptance, 'events', return_value=self.requests))
        self.enterContext(patch.object(subprocess, 'run', side_effect=self.execute))

    def execute(self, args, **kwargs):
        if args[0] == 'adb':
            if args[1:] == ['shell', 'pm', 'list', 'packages', 'dev.mobile.maestro']:
                return subprocess.CompletedProcess(args, 0, stdout=''.join(f'package:{p}\n' for p in self.drivers))
            if args[1] == 'pull':
                Path(args[-1]).write_bytes(b'tested')
            output = {'get-serialno': 'emulator-5554', 'getprop': '1', 'pm': 'package:/installed.apk', 'pidof': '123'}
            return subprocess.CompletedProcess(args, 0, stdout=output.get(args[2] if args[1] == 'shell' else args[1]))
        if args[0] == 'maestro':
            report = Path(args[args.index('--output') + 1])
            self.maestro_commands.append(args)
            # 2.12.0 installs missing APKs even with reinstall disabled.
            # Default close() removes both, so a later flag alone cannot reuse them.
            for package in ('dev.mobile.maestro', 'dev.mobile.maestro.test'):
                if package not in self.drivers:
                    self.driver_installs.append((report.parent.name, package))
                    self.drivers.add(package)
            if '--reinstall-driver=false' not in args:
                self.drivers.clear()
            if report.parent.name in ('02-upgrade', '04-sync', '08-vpn-setup'):
                self.assertTrue(self.started.wait(5))
                self.next_flow.set()
            trace = {
                '03-rejection': [('/archive', 401), ('/archive', 200), ('/reconcile', 200)],
                '04-sync': [('/archive', 200), ('/batches', 503), ('/archive', 200), ('/batches', 200)],
            }.get(report.parent.name, [('/archive', 200)])
            self.requests.extend({'phase': report.parent.name, 'path': path, 'status': code}
                                 for path, code in trace)
            report.write_text('<testsuite><testcase name="fixture"/></testsuite>')
            recordings = Path(args[args.index('--test-output-dir') + 1])
            recordings.mkdir()
            shutil.copyfile(self.video, recordings / 'recording.mp4')
            if report.parent.name == acceptance.PROBE:
                report.write_text('<testsuite><testcase><failure>RECORDING_FAILURE_SENTINEL_NOT_A_REAL_CONTROL'
                                  '</failure></testcase></testsuite>')
                return subprocess.CompletedProcess(args, 1)
            return subprocess.CompletedProcess(args, int(report.parent.name == self.failed_flow))
        self.workers.add(threading.current_thread())
        if threading.current_thread() is not threading.main_thread():
            self.assertEqual(args[args.index('-threads') + 1], '1')
            if args[0] == 'ffmpeg':
                self.assertEqual(args[args.index('-filter_threads') + 1], '1')
        if args[0] == 'ffprobe' and not self.started.is_set():
            self.started.set()
            if threading.current_thread() is not threading.main_thread():
                self.assertTrue(self.next_flow.wait(5), 'Video verification blocked the next flow')
        if args[0] == 'ffmpeg' and Path(args[args.index('-i') + 1]).parent.parent.name == self.bad_video:
            return subprocess.CompletedProcess(args, 0, stderr='decoder failed with zero exit')
        return self.real_run(args, **kwargs)

    def summary(self):
        rows = json.loads((self.root / 'summary.json').read_text())
        for row in rows:
            folder = self.root / 'journeys' / row['journey']
            self.assertEqual(row, json.loads((folder / 'result.json').read_text()))
            if 'video' in row:
                named = folder / f"{row['journey']}.mp4"
                self.assertEqual(row['video']['file'], named.name)
                self.assertEqual(row['video']['sha256'], hashlib.sha256(named.read_bytes()).hexdigest())
        return rows

    def test_actions_overlaps_one_verifier_and_awaits_ordered_evidence(self):
        acceptance.main()
        self.assertNotIn(threading.main_thread(), self.workers)
        self.assertEqual(len(self.workers), 1)
        rows = self.summary()
        self.assertEqual([row['journey'] for row in rows], list(acceptance.SETUP))
        self.assertTrue(all(row['passed'] and row['video'] for row in rows))

    def test_actions_installs_driver_pair_once(self):
        acceptance.main()
        self.assertEqual(self.driver_installs, [('01-configuration', 'dev.mobile.maestro'),
                                               ('01-configuration', 'dev.mobile.maestro.test')])
        self.assertTrue(all(cmd[:3] == ['maestro', 'test', '--reinstall-driver=false']
                            for cmd in self.maestro_commands))

    def test_cancellation_releases_ui_automation_for_independent_dump(self):
        # A retained Maestro instrumentation owns Android's single UiAutomation slot.
        self.started.set()
        for name in ('04-sync', '05-cancellation'):
            self.assertTrue(acceptance.journey(name, 'synthetic')['passed'])
        self.assertIn('--reinstall-driver=false', self.maestro_commands[0])
        self.assertFalse(self.drivers, 'Maestro still owns UI automation before the cancellation dump')

    def test_actions_refuses_preexisting_driver_before_any_flow(self):
        self.drivers.add('dev.mobile.maestro.test')
        with self.assertRaisesRegex(AssertionError, 'preinstalled Maestro'):
            acceptance.main()
        self.assertFalse(self.maestro_commands)

    def test_probe_retains_driver_and_vpn_guard_drains_pending_videos(self):
        os.environ['BRIDGE_SHARD'] = 'probe'
        self.bad_video = '08-vpn-setup'
        traffic = iter([(0, 0), (1, 0), (1, 0), (1, 0)])
        with (patch.object(acceptance.vpn, 'peers', return_value=nullcontext(('config', traffic.__next__))),
              patch.object(acceptance.vpn, 'cmd', return_value=''),
              self.assertRaisesRegex(AssertionError, 'No inbound traffic')):
            acceptance.main()
        probe, setup, connection = self.summary()
        self.assertTrue(probe['passed'] and probe['expected_failure_probe'])
        self.assertEqual(self.driver_installs, [(acceptance.PROBE, 'dev.mobile.maestro'),
                                               (acceptance.PROBE, 'dev.mobile.maestro.test')])
        self.assertIn('decoder failed', setup['video_error'])
        self.assertFalse(setup['passed'])
        self.assertTrue(connection['passed'] and connection['video'])
        self.assertNotIn(threading.main_thread(), self.workers)
        self.assertEqual(len(self.workers), 1)

    def test_actions_times_journeys_and_stages_on_failure(self):
        self.bad_video = '02-upgrade'
        with self.assertRaisesRegex(AssertionError, 'One or more journeys failed'):
            acceptance.main()
        for row in self.summary():
            self.assertIn('timings_seconds', row)
            times = row['timings_seconds']
            self.assertGreater(times['maestro'], 0)
            self.assertGreater(times['video'], 0)
            self.assertGreaterEqual(times['total'], times['maestro'] + times['video'])
        stages = json.loads((self.root / 'timings.json').read_text())['stages_seconds']
        for stage in ('receiver_start', 'baseline_install', 'tested_install_and_verify', 'setup',
                      'video_drain', 'diagnostics'):
            self.assertGreater(stages[stage], 0)
            self.assertGreaterEqual(stages['total'], stages[stage])

    def test_local_shard_stays_serial(self):
        os.environ.pop('GITHUB_ACTIONS')
        acceptance.main()
        self.assertEqual(self.workers, {threading.main_thread()})
        self.assertFalse((self.root / 'timings.json').exists())
        self.assertTrue(all('timings_seconds' not in row for row in self.summary()))
        self.assertTrue(all('--reinstall-driver=false' not in cmd for cmd in self.maestro_commands))
        self.assertTrue(all(row['passed'] and row['video'] for row in self.summary()))

    def test_worker_error_fails_gate_and_preserves_later_evidence(self):
        self.bad_video = '01-configuration'
        with self.assertRaisesRegex(AssertionError, 'One or more journeys failed'):
            acceptance.main()
        first, second, third, fourth = self.summary()
        self.assertFalse(first['passed'])
        self.assertIn('decoder failed with zero exit', first['video_error'])
        self.assertTrue(second['passed'] and third['passed'] and fourth['passed'])

    def test_receiver_guard_failure_still_collects_video_and_maestro_errors(self):
        self.bad_video = '01-configuration'
        self.failed_flow = '02-upgrade'
        with patch.object(acceptance, 'assert_no_uploads', side_effect=[None, AssertionError('upload')]):
            with self.assertRaisesRegex(AssertionError, 'upload'):
                acceptance.main()
        first, second = self.summary()
        self.assertFalse(first['passed'])
        self.assertIn('decoder failed with zero exit', first['video_error'])
        self.assertFalse(second['passed'])
        self.assertIn('Maestro failed', second['error'])
        self.assertIn('video', second)
        self.assertTrue((self.root / 'android-diagnostics.log').exists())

    def test_cancellation_still_requires_valid_video_before_release_and_resume(self):
        os.environ['BRIDGE_SHARD'] = 'sync'
        self.bad_video = '05-cancellation'
        with patch.object(acceptance, 'assert_archive'), patch.object(acceptance, 'finish_cancellation') as finish:
            with self.assertRaisesRegex(AssertionError, 'Cancellation UI journey failed'):
                acceptance.main()
        finish.assert_not_called()
        self.assertFalse((self.root / 'hold-identity').exists())
        rows = self.summary()
        self.assertEqual([row['journey'] for row in rows], ['01-bootstrap', '04-sync', '05-cancellation'])
        self.assertIn('decoder failed with zero exit', rows[-1]['video_error'])

    def test_actions_refuses_previous_journey_output_instead_of_reusing_evidence(self):
        previous = self.root / 'journeys/01-configuration'
        previous.mkdir(parents=True)
        (previous / 'result.json').write_text('{"passed":true}')
        with self.assertRaises(FileExistsError):
            acceptance.main()
        self.assertEqual(self.summary(), [])
        self.assertFalse(self.started.is_set())

    def test_result_write_error_does_not_hide_other_video_results(self):
        original = Path.write_text

        def write(path, *args, **kwargs):
            if path.name == 'result.json' and path.parent.name == '01-configuration':
                raise OSError('cannot save result')
            return original(path, *args, **kwargs)

        with patch.object(Path, 'write_text', write):
            with self.assertRaisesRegex(AssertionError, 'One or more journeys failed'):
                acceptance.main()
        first, second, third, fourth = json.loads((self.root / 'summary.json').read_text())
        self.assertFalse(first['passed'])
        self.assertIn('cannot save result', first['result_error'])
        self.assertTrue(second['passed'] and third['passed'] and fourth['passed'])


if __name__ == '__main__':
    unittest.main()
