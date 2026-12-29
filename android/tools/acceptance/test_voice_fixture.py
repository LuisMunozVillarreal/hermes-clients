"""The Talk evidence gate must reject lost, altered or duplicate deliveries."""
import http.client
import json
from pathlib import Path
import subprocess
import tempfile
import unittest
from uuid import uuid4

from voice_fixture import assert_delivery, start_plugin


class VoiceEvidenceTest(unittest.TestCase):
    def test_real_aac_retry(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            file = root / 'test.m4a'
            subprocess.run(['ffmpeg', '-v', 'error', '-f', 'lavfi', '-i', 'anullsrc',
                            '-t', '1', '-c:a', 'aac', str(file)], check=True)
            token, port = start_plugin(root)
            note = str(uuid4())
            path = '/voice-notes/' + note
            events = []
            for expected in (503, 200):
                conn = http.client.HTTPConnection('127.0.0.1', port, timeout=15)
                try:
                    conn.request('POST', path, file.read_bytes(), headers={
                        'Authorization': 'Bearer ' + token, 'Content-Type': 'audio/mp4'})
                    with conn.getresponse() as res:
                        self.assertEqual(res.status, expected)
                        events.append({'path': path, 'status': res.status})
                        if res.status == 200:
                            self.assertEqual(json.load(res)['id'], note)
                finally:
                    conn.close()
            self.assertEqual(assert_delivery(root, events)['talk_audio_bytes'], file.stat().st_size)
            for bad in (events[:1], events + events[1:], events[::-1]):
                with self.assertRaises(AssertionError):
                    assert_delivery(root, bad)
            log = root / 'talk-attempts.jsonl'
            first, second = log.read_text().splitlines()
            for field in ('id', 'sha256'):
                log.write_text(first + '\n' + json.dumps({**json.loads(second), field: 'changed'}))
                with self.assertRaises(AssertionError):
                    assert_delivery(root, events)
