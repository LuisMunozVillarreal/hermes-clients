"""Single synthetic conversation, separate from the archive origin and credentials."""
from contextlib import contextmanager
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import secrets
import ssl
import subprocess
import threading
from urllib.parse import urlsplit
import urllib.request

API = '/api/plugins/hermes-clients/v1'
SESSION = 'lunch'
QUESTION = {'kind': 'clarify', 'id': 'time', 'questions': [{'question': 'When for lunch?', 'choices': ['Noon', 'One']}]}


@contextmanager
def conversation_server(state, port=8444, *, token=None):
    token = token or secrets.token_hex(16)
    key, cert = state / 'conversation.key', state / 'conversation.crt'
    # The workspace rejects CA certificates as leaves. Exercise its own trust prompt.
    subprocess.run(['openssl', 'req', '-x509', '-newkey', 'rsa:2048', '-nodes', '-days', '1',
                    '-subj', '/CN=Disposable workspace', '-addext', 'basicConstraints=critical,CA:FALSE',
                    '-addext', 'subjectAltName=IP:10.0.2.2,IP:127.0.0.1',
                    '-keyout', str(key), '-out', str(cert)], check=True, capture_output=True)
    tls = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    tls.load_cert_chain(cert, key)
    messages = []
    read = False
    lock = threading.Lock()
    stopped = threading.Event()

    def route(path, body):
        nonlocal read
        pending = len(messages) == 1
        unread = len(messages) == 2 and not read
        if body is None:
            if path == '/hello':
                return {'version': 1, 'identity': 'synthetic', 'seq': 0}
            if path == '/sessions':
                return {'sessions': [{'id': SESSION, 'title': 'Lunch plans', 'unread': int(unread),
                                      'lastId': messages[-1]['id'], 'readId': '2' if read else '1'}] if messages else []}
            if path == '/activity':
                return {'sessions': {SESSION: {'running': pending, 'outcome': None if pending else 'completed',
                                               'requests': [QUESTION] if pending else []}} if messages else {}}
            if path == '/history':
                return {'messages': list(messages), 'before': None}
        elif path == '/presence':
            return {}
        elif (path == '/send' and not messages and body.get('session') is None and
              body.get('requestId') and body.get('text') == 'Plan lunch' and body.get('files') == []):
            messages.append({'id': '1', 'role': 'user', 'text': body['text'], 'acknowledgement': 'processing'})
            return {'session': SESSION, 'status': 'accepted'}
        elif path == '/action' and pending and body == dict(session=SESSION, action='clarify', id='time', answers=['Noon']):
            messages[0]['acknowledgement'] = 'completed'
            messages.append({'id': '2', 'role': 'assistant', 'text': 'Lunch at noon'})
            return {'text': 'Answer accepted'}
        elif path == '/meta' and unread and body == dict(session=SESSION, patch={'readId': '2'}):
            read = True
            return {'session': SESSION}
        return None

    class Handler(BaseHTTPRequestHandler):
        def log_message(self, format, *args):
            pass

        def do_GET(self):
            path = urlsplit(self.path).path
            if self.headers.get('Authorization') != f'Bearer {token}' or not path.startswith(API + '/'):
                return self.send_error(401)
            if path == API + '/events':
                # Opening the thread fetches fresh snapshots. Keep the feed online without forcing refreshes.
                self.send_response(200)
                self.send_header('Content-Type', 'text/event-stream')
                self.end_headers()
                try:
                    while not stopped.wait(5):
                        self.wfile.write(b': heartbeat\n\n')
                except OSError:
                    pass
                return
            body = json.loads(self.rfile.read(int(self.headers['Content-Length']))) if self.command == 'POST' else None
            with lock:
                result = route(path[len(API):], body)
            if result is None:
                return self.send_error(400)
            self.send_response(200)
            self.send_header('Content-Type', 'application/json')
            self.end_headers()
            self.wfile.write(json.dumps(result).encode())

        do_POST = do_GET

    with ThreadingHTTPServer(('127.0.0.1', port), Handler) as server:
        server.socket = tls.wrap_socket(server.socket, server_side=True)
        context = ssl.create_default_context(cafile=str(cert))

        def peer(path, body=None):
            request = urllib.request.Request(f'https://127.0.0.1:{server.server_port}{API}{path}',
                headers={'Authorization': f'Bearer {token}', 'Content-Type': 'application/json'},
                data=json.dumps(body).encode() if body is not None else None)
            with urllib.request.urlopen(request, context=context, timeout=5) as response:
                return json.load(response)

        thread = threading.Thread(target=server.serve_forever)
        thread.start()
        try:
            yield peer
        finally:
            stopped.set()
            server.shutdown()
            thread.join()


def assert_peer_read(peer):
    rows = peer('/sessions')['sessions']
    assert len(rows) == 1 and rows[0]['id'] == SESSION, 'Peer did not see the new conversation'
    row = rows[0]
    assert row['lastId'] == row['readId'] == '2' and row['unread'] == 0, 'Peer still sees an unread reply'
    return row
