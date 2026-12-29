"""Disposable loopback stand-in for Discord delivery. Never persist the audio."""
import hashlib
from http.server import BaseHTTPRequestHandler, HTTPServer
import json
import secrets
import subprocess
from threading import Thread
from uuid import UUID


def start_plugin(state):
    token = secrets.token_hex(32)
    attempts = state / 'talk-attempts.jsonl'

    class Handler(BaseHTTPRequestHandler):
        def log_message(self, format, *args):
            pass

        def do_POST(self):
            note = self.path.removeprefix('/voice-notes/')
            if (self.path != f'/voice-notes/{UUID(note)}' or
                    self.headers.get('Authorization') != f'Bearer {token}' or
                    self.headers.get('Content-Type') != 'audio/mp4'):
                self.send_error(400)
                return
            length = int(self.headers['Content-Length'])
            assert 0 < length <= 8 * 1024 * 1024
            audio = self.rfile.read(length)
            assert len(audio) == length and audio[4:8] == b'ftyp'
            # The emulator has no host microphone. Require real decodable AAC,
            # not speech, which would make the test depend on runner hardware.
            decoded = subprocess.run(['ffmpeg', '-v', 'error', '-xerror', '-c:a', 'aac',
                                      '-i', 'pipe:0', '-map', '0:a:0', '-f', 's16le', '-'],
                                     input=audio, capture_output=True, check=True, timeout=15)
            assert decoded.stdout and not decoded.stderr
            first = not attempts.exists()
            with attempts.open('a') as log:
                log.write(json.dumps({'id': note, 'bytes': length, 'sha256': hashlib.sha256(audio).hexdigest()}) + '\n')
            if first:
                self.send_error(503)
                return
            body = json.dumps({'id': note, 'thread_id': '1234567890123456789'}).encode()
            self.send_response(200)
            self.send_header('Content-Type', 'application/json')
            self.send_header('Content-Length', str(len(body)))
            self.end_headers()
            self.wfile.write(body)

    server = HTTPServer(('127.0.0.1', 0), Handler)
    Thread(target=server.serve_forever, daemon=True).start()
    return token, server.server_port


def assert_delivery(state, events):
    attempts = [json.loads(line) for line in (state / 'talk-attempts.jsonl').read_text().splitlines()]
    assert len(attempts) == 2 and attempts[0] == attempts[1], 'Expected one identical retry'
    path = '/voice-notes/' + attempts[0]['id']
    posts = [e for e in events if e['path'].startswith('/voice-notes/')]
    assert len(posts) == 2 and all(e['path'] == path for e in posts)
    assert 500 <= posts[0]['status'] < 600 and posts[1]['status'] == 200
    return {'talk_retry_identical': True, 'talk_acknowledged': True, 'talk_audio_bytes': attempts[0]['bytes']}
