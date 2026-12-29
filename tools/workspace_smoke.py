"""Use real Hermes history and dashboard handlers with disposable state and stub inference."""
import asyncio
import os
from pathlib import Path
import secrets
import shutil
import socket
import subprocess
import sys
import tempfile
from types import SimpleNamespace
from unittest.mock import patch

APP = Path(__file__).resolve().parents[1]


def isolate():
    root = Path(os.environ['HERMES_CLIENTS_TEST_HERMES']).resolve(strict=True)
    with tempfile.TemporaryDirectory() as tmp:
        env = dict(HOME=tmp, HERMES_HOME=tmp, TMPDIR=tmp, PATH=os.defpath,
                   HERMES_DISABLE_LAZY_INSTALLS='1', HERMES_DASHBOARD_SESSION_TOKEN=secrets.token_hex(32),
                   PYTHONPATH=os.pathsep.join([str(APP), str(root)]),
                   NODE=shutil.which('node') or 'node', CHROME=os.environ.get('CHROME', '/usr/bin/google-chrome'))
        subprocess.run([sys.executable, '-B', __file__, 'isolated'], env=env, cwd=tmp, check=True, timeout=90)


async def exercise():
    home = Path.cwd()
    if home != Path.home() or home != Path(os.environ['HERMES_HOME']) or any(home.iterdir()):
        raise RuntimeError('Expected an empty disposable profile')
    allowed = set()

    def private(event, args):
        if event == 'socket.connect' and args[1] not in allowed:
            raise AssertionError('Unexpected network connection')

    sys.addaudithook(private)
    import uvicorn
    import httpx
    from package_plugin import package
    plugin_root = home / 'plugins' / 'hermes-clients'
    package(plugin_root)
    assert (plugin_root / 'backend' / 'server.py').is_file()
    assert not list((plugin_root / 'backend').glob('test_*.py'))
    assert not (plugin_root / 'web' / 'build').exists()
    assert (plugin_root / 'web' / 'workspace.html').is_file()
    for retired in ('api.js', 'app.js'):
        assert not (plugin_root / 'web' / retired).exists(), retired
    (home / 'config.yaml').write_text('plugins:\n  isolation: in_process\n  enabled: [hermes-clients]\n')
    from gateway import session_finite
    from gateway.run_api import GatewayDashboardMount
    from gateway.webapp_listener import WebappMount
    from gateway.session_authority import initialize_session_authority
    from hermes_cli.dashboard_auth import clear_providers, register_provider
    from tests.fixtures.storage_seed import seed_messages
    from tests.gateway.test_authority_cold_route_recovery import _Runner, _source
    from tests.gateway.test_webapp_cookie_writes import _native_app_token
    from tests.hermes_cli.conftest_dashboard_auth import StubAuthProvider

    class Runner(_Runner):
        def _adapter_for_source(self, source):
            return self.adapters.get(source.platform)

    runner = Runner(home)
    owner = await initialize_session_authority(runner, profile_id=str(home), instance_id='fixture')
    source = _source('discord', chat_name='Coastal walk')
    source.chat_type = 'thread'
    source.thread_id = source.chat_id
    original = owner.register(source).session_id
    db = owner.persistence
    seed_messages(db, original, {'role': 'user', 'content': 'Which path?'},
                  {'role': 'assistant', 'content': 'The **coastal route**.'})
    calls = []
    recordings = []

    def transcribe(path):
        data = Path(path).read_bytes()
        assert data.startswith(b'\x1aE\xdf\xa3') and b'OpusHead' in data
        recordings.append(len(data))
        return {'success': True, 'transcript': 'voice check'}

    patch('speech.transcription.transcriber.transcribe_audio', transcribe).start()

    async def turn(authority, ref, row):
        prompt = row['payload']['text']
        if prompt == 'voice check':
            types = row['payload']['attachments_v1']['media_types']
            assert len(types) == 1 and types[0].startswith('audio/'), types
        calls.append((ref.session_id, prompt))
        seed_messages(db, ref.session_id, {'role': 'user', 'content': prompt,
                                           'platform_message_id': row['admission_id'],
                                           'display_metadata': {'submission_id': row['request_id']}})
        if prompt == 'new conversation':
            from approval import clarify_gateway
            entry = clarify_gateway.register('route', ref.session_id, 'Which route?', None)
            authority.register_clarify(ref.session_id, row['generation'], entry)
            response = await asyncio.to_thread(clarify_gateway.wait_for_response, entry.clarify_id, 20)
            assert response == 'Seaside', response
        answer = 'Received ' + prompt
        authority.publish_execution(ref.session_id, row['generation'], 'message.delta', {'text': answer})
        seed_messages(db, ref.session_id, {'role': 'assistant', 'content': answer})
        return answer

    patch.object(session_finite, 'execute_finite_admission', turn).start()
    sock = socket.socket()
    sock.bind(('127.0.0.1', 0))
    allowed.add(sock.getsockname())
    dist = home / 'dist-webapp'
    dist.mkdir()
    (dist / 'index.html').write_text('<!doctype html><title>Fixture</title>')
    port = sock.getsockname()[1]
    origin = f'http://127.0.0.1:{port}'
    state = SimpleNamespace(bound_host='0.0.0.0', bound_port=port, webapp=WebappMount(dist, home))
    runner.session_authority = owner
    clear_providers()
    register_provider(StubAuthProvider())
    mount = GatewayDashboardMount(runner, state)
    web = await mount.ensure()
    assert web.app.state.auth_required and web.app.state.session_authority is owner
    path = '/api/plugins/hermes-clients/v1/hello'
    async with httpx.AsyncClient(transport=httpx.ASGITransport(app=mount), base_url=origin) as client:
        assert (await client.get(path)).status_code == 401
        for native in ('bridge://app', 'https://appassets.androidplatform.net', 'https://foreign.invalid'):
            pre = await client.options(path, headers={'Origin': native, 'Access-Control-Request-Method': 'GET',
                                                      'Access-Control-Request-Headers': 'authorization'})
            if native == 'https://foreign.invalid':
                assert 'access-control-allow-origin' not in pre.headers
            else:
                assert pre.status_code == 204, (pre.status_code, pre.text)
                assert pre.headers['access-control-allow-origin'] == native
            other = await client.options('/api/config', headers={'Origin': native, 'Access-Control-Request-Method': 'GET'})
            assert 'access-control-allow-origin' not in other.headers
        token = await _native_app_token(client)
        for native in ('bridge://app', 'https://appassets.androidplatform.net'):
            r = await client.get(path, headers={'Authorization': 'Bearer ' + token, 'Origin': native})
            assert r.status_code == 200, (r.status_code, r.text[:160])
            assert r.headers['access-control-allow-origin'] == native
        assert (await client.get('/bridge/v1/hello')).status_code != 200
        # Updating the dashboard remounts routes, not the gateway lifespan.
        from hermes_cli.web_server_plugin_remount import remount_updated_plugin_apis
        entry = home / 'plugins' / 'hermes-clients' / 'dashboard' / 'manifest.json'
        entry.write_text(entry.read_text() + '\n')
        result = await asyncio.to_thread(remount_updated_plugin_apis)
        assert 'hermes-clients' in result['remounted'], result
        assert (await client.get(path)).status_code == 401
        r = await client.get(path, headers={'Authorization': 'Bearer ' + token, 'Origin': 'bridge://app'})
        assert r.status_code == 200, ('after remount', r.status_code, r.text[:160])
    config = uvicorn.Config(mount, lifespan='off', log_level='error', access_log=False)
    dashboard = uvicorn.Server(config)
    task = asyncio.create_task(dashboard.serve(sockets=[sock]))
    try:
        async with asyncio.timeout(10):
            while not dashboard.started:
                await asyncio.sleep(.01)
        browser = await asyncio.create_subprocess_exec(os.environ['NODE'], str(APP/'tests/browser/workspace-smoke.mjs'),
            env={**{k: os.environ[k] for k in ('HOME', 'TMPDIR', 'PATH', 'CHROME')}, 'WEBAPP': origin})
        assert await browser.wait() == 0, calls
        assert len(calls) == 3 and calls[0] == (original, 'continue here'), calls
        assert calls[1][0] != original and calls[1][1] == 'new conversation', calls
        assert len(recordings) == 1 and calls[2] == (calls[1][0], 'voice check'), calls
        assert owner.register(source).session_id == original
        print('Verified plugin discovery, Webapp cookies and both native origins; one resume, one new chat and one recorded voice submission with stub STT.')
    finally:
        dashboard.should_exit = True
        await task
        await mount.close()


if __name__ == '__main__':
    if sys.argv[1:] == ['isolated']:
        asyncio.run(exercise())
    else:
        isolate()
