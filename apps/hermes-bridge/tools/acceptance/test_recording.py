"""Exercise the journey evidence gate with real clean/corrupt encoded packets."""
import json
from pathlib import Path
import shutil
import subprocess
import tempfile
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


if __name__ == '__main__':
    unittest.main()
