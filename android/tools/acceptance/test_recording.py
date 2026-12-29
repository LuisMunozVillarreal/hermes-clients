"""Exercise the journey evidence gate with real clean/corrupt encoded packets."""
from contextlib import contextmanager, nullcontext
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
from test_native import output


@contextmanager
def capture(folder, video):
    recordings = folder / 'capture'
    recordings.mkdir()
    try:
        yield
    finally:
        shutil.copyfile(video, recordings / 'recording.mp4')


def instrument(log, method, token):
    cls, test = method.split('#')
    log.write_text(output().replace('Setup', cls).replace('configuration', test))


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
                return real_run(args, **kwargs)

            with (patch.object(acceptance, 'OUT', root / 'out'),
                  patch.object(acceptance, 'prepare_native'),
                  patch('native.recording', lambda folder: capture(folder, video)),
                  patch('native.instrument', instrument), patch.object(subprocess, 'run', side_effect=execute)):
                result = acceptance.journey('03-connection', 'synthetic-token')
            self.assertNotIn('error', result)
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
        (self.root / 'apk/automation.apk').write_bytes(b'driver')
        self.video = self.root / 'input.mp4'
        subprocess.run(['ffmpeg', '-v', 'error', '-f', 'lavfi', '-i',
            'testsrc2=size=64x64:rate=10', '-t', '1', '-c:v', 'mpeg4', str(self.video)], check=True)
        self.started = threading.Event()
        self.next_journey = threading.Event()
        self.workers = set()
        self.requests = []
        self.bad_video = None
        self.failed_journey = None
        self.real_run = subprocess.run
        self.enterContext(patch.dict(os.environ, BRIDGE_SHARD='setup', GITHUB_ACTIONS='true'))
        self.enterContext(patch.object(acceptance, 'OUT', self.root))
        self.enterContext(patch.object(acceptance, 'STATE', self.root))
        self.enterContext(patch.object(acceptance, 'receiver', return_value=nullcontext()))
        self.enterContext(patch.object(acceptance, 'events', return_value=self.requests))
        self.enterContext(patch.object(acceptance, 'send_sms'))
        self.enterContext(patch('native.recording', lambda folder: capture(folder, self.video)))
        self.enterContext(patch('native.instrument', self.instrument))
        self.enterContext(patch.object(subprocess, 'run', side_effect=self.execute))

    def instrument(self, log, method, token):
        if log.parent.name in ('02-upgrade', '04-sync'):
            self.assertTrue(self.started.wait(5))
            self.next_journey.set()
        trace = {
            '03-rejection': [('/archive', 401), ('/archive', 200), ('/reconcile', 200)],
            '04-sync': [('/archive', 200), ('/batches', 503), ('/archive', 200), ('/batches', 200)],
        }.get(log.parent.name, [('/archive', 200)])
        self.requests.extend({'phase': log.parent.name, 'path': path, 'status': code}
                             for path, code in trace)
        if log.parent.name == self.failed_journey:
            raise RuntimeError(f'Instrumentation failed: {method}')
        instrument(log, method, token)

    def execute(self, args, **kwargs):
        if args[0] == 'adb':
            if args[1] == 'pull':
                target = Path(args[-1])
                target.write_bytes(b'driver' if target.name == 'installed-driver.apk' else b'tested')
            output = {'get-serialno': 'emulator-5554', 'getprop': '1', 'pm': 'package:/installed.apk', 'pidof': '123'}
            return subprocess.CompletedProcess(args, 0, stdout=output.get(args[2] if args[1] == 'shell' else args[1]))
        self.workers.add(threading.current_thread())
        if threading.current_thread() is not threading.main_thread():
            self.assertEqual(args[args.index('-threads') + 1], '1')
            if args[0] == 'ffmpeg':
                self.assertEqual(args[args.index('-filter_threads') + 1], '1')
        if args[0] == 'ffprobe' and not self.started.is_set():
            self.started.set()
            if threading.current_thread() is not threading.main_thread():
                self.assertTrue(self.next_journey.wait(5), 'Video verification blocked the next journey')
        if args[0] == 'ffmpeg' and Path(args[args.index('-i') + 1]).parent.parent.name == self.bad_video:
            return subprocess.CompletedProcess(args, 0, stderr='decoder failed with zero exit')
        return self.real_run(args, **kwargs)

    def summary(self):
        rows = json.loads((self.root / 'summary.json').read_text())
        for row in rows:
            folder = self.root / 'journeys' / row['journey']
            self.assertTrue((folder / 'junit.xml').is_file())
            self.assertEqual(row['engine'], 'uiautomator')
            self.assertGreaterEqual(row['journey_seconds'], 0)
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

    def test_local_shard_stays_serial(self):
        os.environ.pop('GITHUB_ACTIONS')
        acceptance.main()
        self.assertEqual(self.workers, {threading.main_thread()})
        self.assertTrue(all(row['passed'] and row['video'] for row in self.summary()))

    def test_worker_error_fails_gate_and_preserves_later_evidence(self):
        self.bad_video = '01-configuration'
        with self.assertRaisesRegex(AssertionError, 'One or more journeys failed'):
            acceptance.main()
        first, second, third, fourth = self.summary()
        self.assertFalse(first['passed'])
        self.assertIn('decoder failed with zero exit', first['video_error'])
        self.assertTrue(second['passed'] and third['passed'] and fourth['passed'])

    def test_receiver_guard_failure_still_collects_video_and_instrumentation_errors(self):
        self.bad_video = '01-configuration'
        self.failed_journey = '02-upgrade'
        with patch.object(acceptance, 'assert_no_uploads', side_effect=[None, AssertionError('upload')]):
            with self.assertRaisesRegex(AssertionError, 'upload'):
                acceptance.main()
        first, second = self.summary()
        self.assertFalse(first['passed'])
        self.assertIn('decoder failed with zero exit', first['video_error'])
        self.assertFalse(second['passed'])
        self.assertIn('Instrumentation failed: Setup#upgrade', second['error'])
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
