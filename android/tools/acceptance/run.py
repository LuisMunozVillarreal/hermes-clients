"""Installed-APK acceptance. Run only on a fresh disposable Android emulator."""
from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager, nullcontext
import hashlib
import vpn
from conversation_fixture import conversation_server, assert_peer_read
import json
import os
from pathlib import Path
import secrets
import shutil
import ssl
import subprocess
import sys
import time
import urllib.request
import xml.etree.ElementTree as ET

from evidence import (assert_archive, assert_no_uploads, assert_emulator,
                      assert_cancelled_ui, SMS_ADDRESS, SMS_BODY, CANCEL_SMS_BODY)

ROOT = Path(__file__).resolve().parents[2]
STATE = ROOT / 'build/acceptance-private'
OUT = ROOT / 'build/acceptance'
PACKAGE = 'com.lm3labs.hermesbridge.ci'


def run(*args, **kwargs):
    return subprocess.run(args, check=True, text=True, **kwargs)


def events():
    path = STATE / 'requests.jsonl'
    return [json.loads(line) for line in path.read_text().splitlines()] if path.exists() else []


def engine():
    value = os.environ.get('BRIDGE_ENGINE', 'maestro')
    if value not in ('maestro', 'uiautomator'):
        raise ValueError('BRIDGE_ENGINE must be maestro or uiautomator')
    return value


def verify_video(folder, bounded=False):
    source = 'capture' if engine() == 'uiautomator' else 'maestro'
    videos = list((folder / source).rglob('*.mp4'))
    assert len(videos) == 1, f'Expected one finalized MP4, got {len(videos)}'
    video = videos[0]
    threads = ['-threads', '1'] if bounded else []
    filters = ['-filter_threads', '1'] if bounded else []
    probe = json.loads(subprocess.check_output(['ffprobe', '-v', 'error', *threads, '-count_frames',
        '-select_streams', 'v:0', '-show_entries', 'stream=codec_name,nb_read_frames,duration',
        '-of', 'json', str(video)], text=True))
    assert int(probe['streams'][0]['nb_read_frames']) > 0
    decoded = run('ffmpeg', '-v', 'error', '-xerror', *filters, *threads, '-i', str(video),
        *threads, '-fps_mode', 'passthrough', '-enc_time_base', '-1', '-f', 'null', '-',
        stderr=subprocess.PIPE)
    # FFmpeg 6.1 can print decoder-thread errors under -xerror yet exit 0.
    # At loglevel error, any diagnostic fails closed regardless of status.
    assert not decoded.stderr.strip(), decoded.stderr
    destination = folder / f'{folder.name}.mp4'
    shutil.copyfile(video, destination)
    return {'file': destination.name, 'sha256': hashlib.sha256(destination.read_bytes()).hexdigest(), **probe}


def finish_video(folder, result, future=None):
    # Only the device thread updates results. A pending video is never a pass.
    try:
        result['video'] = future.result() if future is not None else verify_video(folder)
        result['passed'] = 'error' not in result
    except Exception as error:
        result.update(passed=False, video_error=str(error))
    try:
        (folder / 'result.json').write_text(json.dumps(result, indent=2) + '\n')
    except OSError as error:
        if future is None:
            raise
        # Fail this journey in summary.json without abandoning other futures.
        result.update(passed=False, result_error=str(error))


def assert_automatic_retry(requests):
    # A new WorkManager attempt authenticates again, unlike a transport replay.
    assert all(e['phase'] == '04-sync' for e in requests), 'Unexpected phase during automatic retry'
    sequence = [(e['path'], e['status']) for e in requests
                if (e['path'], e['status']) != ('/reconcile', 200)]
    assert sequence == [('/archive', 200), ('/batches', 503),
                        ('/archive', 200), ('/batches', 200)], f'Unexpected retry sequence: {sequence}'


METHODS = {
    '01-configuration': 'Setup#configuration', '01-bootstrap': 'Setup#bootstrap',
    '02-upgrade': 'Setup#upgrade', '03-connection': 'Setup#connection',
    '03-rejection': 'Setup#rejection', '04-sync': 'Sync#sync',
    '05-cancellation': 'Sync#cancellation', '06-resume': 'Sync#resume',
    '06-persistence': 'Sync#persistence', '07-recording-failure': 'Probe#failure',
    '08-vpn-setup': 'Vpn#setup', '09-vpn-test': 'Vpn#connection',
    '10-vpn-sync': 'Vpn#sync', '11-existing-vpn': 'Vpn#existing',
    '12-existing-vpn-unavailable': 'Vpn#unavailable',
}


def prepare_native(name):
    if name in ('05-cancellation', '06-resume'):
        return  # Neither relaunch nor permission changes may kill the running sync.
    run('adb', 'shell', 'am', 'force-stop', PACKAGE)
    if name in ('01-configuration', '01-bootstrap'):
        run('adb', 'shell', 'pm', 'clear', PACKAGE)
    if name == PROBE:
        return
    allowed = set()
    if name in ('04-sync', '06-persistence', '10-vpn-sync', '11-existing-vpn'):
        allowed.update(('READ_SMS', 'POST_NOTIFICATIONS'))
    if name == '11-existing-vpn':
        allowed.add('READ_CALL_LOG')
    if name in ('08-vpn-setup', '09-vpn-test', '12-existing-vpn-unavailable'):
        allowed.add('POST_NOTIFICATIONS')
    for permission in ('READ_SMS', 'READ_CALL_LOG', 'READ_CONTACTS', 'POST_NOTIFICATIONS', 'RECORD_AUDIO'):
        run('adb', 'shell', 'pm', 'grant' if permission in allowed else 'revoke',
            PACKAGE, 'android.permission.' + permission)


def maestro(folder, name, token, expected_failure, *workspace):
    with (folder / 'maestro.log').open('w') as log:
        process = subprocess.run(['maestro', 'test', '--format', 'junit', '--output', str(folder / 'junit.xml'),
            '--test-output-dir', str(folder / 'maestro'), '-e', f'TOKEN={token}', *workspace,
            str(ROOT / f'tools/acceptance/flows/{name}.yaml')],
            stdout=log, stderr=subprocess.STDOUT, text=True, timeout=240)
    print((folder / 'maestro.log').read_text(), flush=True)
    tree = ET.parse(folder / 'junit.xml')
    cases = tree.findall('.//testcase')
    assert len(cases) == 1, 'Expected exactly one executed Maestro flow'
    failed = cases[0].find('failure')
    if expected_failure:
        assert process.returncode != 0 and failed is not None, 'Failure probe unexpectedly passed'
        assert 'RECORDING_FAILURE_SENTINEL_NOT_A_REAL_CONTROL' in ET.tostring(failed, encoding='unicode'), 'Probe failed for an unrelated reason'
    else:
        assert process.returncode == 0 and failed is None, f'Maestro failed: {name}'


def journey(name, token, expected_failure=False, *, defer_video=None):
    folder = OUT / 'journeys' / name
    folder.mkdir(parents=True, exist_ok=True)
    started = time.monotonic()
    result = {'journey': name, 'engine': engine(), 'expected_failure_probe': expected_failure, 'passed': False}
    try:
        start = len(events()) if name == '04-sync' else 0
        if engine() == 'uiautomator':
            from native import execute
            prepare_native(name)
            execute(folder, METHODS[name], token, expected_failure)
        elif name == '01-bootstrap':
            chat_token = secrets.token_hex(16)
            with conversation_server(STATE, token=chat_token) as peer:
                maestro(folder, name, token, expected_failure, '-e', f'CHAT_TOKEN={chat_token}')
                result['peer'] = assert_peer_read(peer)
        else:
            maestro(folder, name, token, expected_failure)
        if name == '04-sync':
            assert_automatic_retry(events()[start:])
    except Exception as error:
        result['error'] = str(error)
        if (folder / 'maestro.log').exists():
            print((folder / 'maestro.log').read_text(), flush=True)
    finally:
        result['journey_seconds'] = round(time.monotonic() - started, 3)
        print(f"{engine()} {name}: {result['journey_seconds']}s", flush=True)
        if defer_video is None:
            finish_video(folder, result)
        else:
            defer_video(folder, result)
    return result


def finish_cancellation(start, pid):
    assert (STATE / 'identity-held').exists(), 'Cancellation never reached delayed receiver'
    assert not (STATE / 'identity-released').exists(), 'Held response expired before cancellation finished'
    (STATE / 'hold-identity').unlink()
    deadline = time.monotonic() + 30
    while not (STATE / 'identity-released').exists():
        assert time.monotonic() < deadline, 'Held identity response never completed'
        time.sleep(0.1)
    # The response is now free to advance a broken/non-cancelled operation.
    # Keep the same process alive, require owner/WorkManager inactivity, and
    # observe traffic before ANY subsequent launchApp/stopApp or intentional sync.
    deadline = time.monotonic() + 5
    while True:
        assert not any(e['path'] == '/batches' for e in events()[start:]), 'Cancelled sync uploaded a batch after release'
        assert subprocess.check_output(['adb', 'shell', 'pidof', PACKAGE], text=True).strip() == pid, 'App process changed during cancellation'
        run('adb', 'shell', 'uiautomator', 'dump', '/sdcard/cancellation.xml', stdout=subprocess.DEVNULL)
        xml = subprocess.check_output(['adb', 'shell', 'cat', '/sdcard/cancellation.xml'], text=True)
        assert_cancelled_ui(xml)
        (OUT / 'journeys/05-cancellation/after-release.xml').write_text(xml)
        if time.monotonic() >= deadline:
            break
        time.sleep(0.5)
    # A cancelled HTTP client can disconnect before the receiver sends headers.
    # The held/released markers prove the request ran; do not require a 200.
    assert not any(e['path'] == '/batches' for e in events()[start:]), 'Cancelled sync uploaded a batch after release'
    return {'response_released': True, 'same_process_alive': True,
            'owner_and_work_inactive': True, 'post_release_observation_seconds': 5}


@contextmanager
def receiver(token):
    env = dict(os.environ, BRIDGE_ACCEPTANCE_STATE=str(STATE), BRIDGE_ACCEPTANCE_TOKEN=token,
               PYTHONPATH=f'{ROOT.parent / "receiver/src"}:{ROOT / "tools/acceptance"}')
    with (OUT / 'receiver.log').open('w') as log:
        server = subprocess.Popen([sys.executable, '-m', 'uvicorn', 'receiver_fixture:app',
            '--host', '127.0.0.1', '--port', '8443', '--ssl-keyfile', str(STATE / 'receiver.key'),
            '--ssl-certfile', str(STATE / 'receiver.crt'), '--no-access-log'], env=env, stdout=log, stderr=log)
        try:
            context = ssl.create_default_context(cafile=str(STATE / 'receiver.crt'))
            for attempt in range(60):
                try:
                    request = urllib.request.Request('https://127.0.0.1:8443/archive',
                        headers={'Authorization': f'Bearer {token}', 'X-Bridge-Environment': 'sandbox'})
                    with urllib.request.urlopen(request, context=context, timeout=2) as response:
                        assert response.status == 200
                    break
                except OSError:
                    if attempt == 59:
                        raise
                    time.sleep(1)
            yield
        finally:
            (STATE / 'hold-identity').unlink(missing_ok=True)
            server.terminate()
            try:
                server.wait(timeout=15)
            except subprocess.TimeoutExpired:
                server.kill()
                server.wait()


def run_sync(record):
    run('adb', 'emu', 'sms', 'send', SMS_ADDRESS, SMS_BODY)
    (STATE / 'phase').write_text('04-sync')
    (STATE / 'fail-first-upload').touch()
    retry_result = record('04-sync')
    assert 'error' not in retry_result, 'Automatic retry journey failed'
    assert_archive(STATE / 'archive.sqlite')
    run('adb', 'emu', 'sms', 'send', SMS_ADDRESS, CANCEL_SMS_BODY)
    (STATE / 'phase').write_text('cancellation')
    (STATE / 'hold-identity').touch()
    start = len(events())
    pid = subprocess.check_output(['adb', 'shell', 'pidof', PACKAGE], text=True).strip()
    assert pid, 'App must remain alive through cancellation'
    try:
        cancellation_result = record('05-cancellation', checkpoint=True)
        assert cancellation_result['passed'], 'Cancellation UI journey failed'
        cancellation = finish_cancellation(start, pid)
        cancelled_archive = assert_archive(STATE / 'archive.sqlite')
    finally:
        (STATE / 'hold-identity').unlink(missing_ok=True)
    # Only this separately recorded, explicitly requested sync may upload
    # the pending message. Cancellation evidence is complete before it.
    (STATE / 'phase').write_text('intentional-resume')
    start = len(events())
    record('06-resume')
    resumed = events()[start:]
    assert any(e['path'] == '/batches' and e['status'] == 200 and
               e['phase'] == 'intentional-resume' for e in resumed), 'Intentional resume never uploaded pending SMS'
    archive = assert_archive(STATE / 'archive.sqlite', resumed=True)
    (STATE / 'phase').write_text('repeat-after-restart')
    start = len(events())
    record('06-persistence')
    repeated = events()[start:]
    # An unchanged journal matches the authenticated digest after restart. It
    # should require one identity request, no per-page checks and no uploads.
    assert repeated == [{'path': '/archive', 'status': 200, 'phase': 'repeat-after-restart'}], \
        'Expected exactly one authenticated archive check for unchanged records'
    assert_archive(STATE / 'archive.sqlite', resumed=True)  # no third receipt
    return {**archive, 'automatic_retry_after_503': True, 'cancellation_no_upload': True,
            'cancellation': {**cancellation, **cancelled_archive},
            'intentional_resume_uploaded_pending_sms': True,
            'repeat_sync_no_duplicate_receipt': True}


SETUP = ('01-configuration', '02-upgrade', '03-connection', '03-rejection')
SYNC = ('04-sync', '05-cancellation', '06-resume', '06-persistence')
PROBE = '07-recording-failure'
JOURNEYS = {None: SETUP + SYNC + (PROBE,), 'setup': SETUP,
            'sync': ('01-bootstrap',) + SYNC, 'probe': (PROBE,) + vpn.JOURNEYS}


def verify_installed(package, apk, destination):
    remote = subprocess.check_output(['adb', 'shell', 'pm', 'path', package], text=True).strip().removeprefix('package:')
    run('adb', 'pull', remote, str(destination))
    assert hashlib.sha256(destination.read_bytes()).digest() == hashlib.sha256(apk.read_bytes()).digest()


def main():
    driver = engine()
    shard = os.environ.get('BRIDGE_SHARD')
    if shard not in JOURNEYS:
        raise ValueError('BRIDGE_SHARD must be setup, sync or probe, or unset for local journeys')
    serial = subprocess.check_output(['adb', 'get-serialno'], text=True).strip()
    qemu = subprocess.check_output(['adb', 'shell', 'getprop', 'ro.kernel.qemu'], text=True).strip()
    assert_emulator(serial, qemu)
    # Keep the same phone-sized layout while reducing software-renderer/encoder
    # work on shared runners. Never change display settings on a physical phone.
    run('adb', 'shell', 'wm', 'size', '720x1280')
    run('adb', 'shell', 'wm', 'density', '280')
    assert not (STATE / 'archive.sqlite').exists(), 'Use a fresh disposable receiver state directory'
    OUT.mkdir(parents=True, exist_ok=True)
    token = secrets.token_hex(24)  # disposable; no production/organization secret
    results = []
    checks = {}
    pending = []

    def defer_video(folder, result):
        assert worker is not None
        pending.append((folder, result, worker.submit(verify_video, folder, bounded=True)))

    def drain():
        while pending:
            finish_video(*pending.pop(0))

    def record(name, expected_failure=False, *, checkpoint=False):
        result = journey(name, token, expected_failure, defer_video=defer_video if worker else None)
        results.append(result)
        if checkpoint:
            drain()  # Cancellation must pass before releasing the held response.
        return result

    def no_upload_journey(name):
        start = len(events())
        record(name)
        assert_no_uploads(events()[start:])

    try:
        background = os.environ.get('GITHUB_ACTIONS') == 'true'
        if background:
            # Never attribute an earlier run's JUnit, MP4 or result to this shard.
            (OUT / 'journeys').mkdir()
        with (
            (ThreadPoolExecutor(max_workers=1) if background else nullcontext()) as worker,
            receiver(token),
        ):
            if driver == 'uiautomator':
                apk = OUT / 'apk/automation.apk'
                run('adb', 'install', '-R', '-t', str(apk))
                verify_installed('com.lm3labs.automation', apk, STATE / 'installed-driver.apk')
                checks['installed_driver_hash_matches'] = True
            upgrade = shard in (None, 'setup')
            if upgrade:
                run('adb', 'install', '-r', '-g', str(OUT / 'apk/baseline.apk'))
                no_upload_journey('01-configuration')
            # Replace the baseline in place only for the upgrade test. Otherwise
            # refuse an existing installation, including any retained app data.
            run('adb', 'install', '-r' if upgrade else '-R', '-g', str(OUT / 'apk/tested.apk'))
            # Verify the bytes on the device match the APK we publish.
            verify_installed(PACKAGE, OUT / 'apk/tested.apk', STATE / 'installed.apk')
            checks['installed_apk_hash_matches'] = True
            if upgrade:
                for name in SETUP[1:]:
                    start = len(events())
                    no_upload_journey(name)
                    if name == '03-rejection':
                        assert [(e['path'], e['status']) for e in events()[start:]] == [
                            ('/archive', 401), ('/archive', 200), ('/reconcile', 200)
                        ], 'Expected rejection then original credentials'
                        checks['rejected_changes_preserved_credentials'] = True
                checks['configuration_and_connection_no_upload'] = True
            elif shard == 'sync':
                if engine() == 'uiautomator':
                    no_upload_journey('01-bootstrap')
                else:
                    # Only the disposable emulator needs a device credential to enter Conversations.
                    run('adb', 'shell', 'locksettings', 'set-pin', '4826', stdout=subprocess.DEVNULL)
                    try:
                        no_upload_journey('01-bootstrap')
                    finally:
                        run('adb', 'shell', 'locksettings', 'clear', '--old', '4826', stdout=subprocess.DEVNULL)
                checks['bootstrap_no_upload'] = True

            if shard in (None, 'sync'):
                checks.update(run_sync(record))
            if shard in (None, 'probe'):
                record(PROBE, expected_failure=True)
            if shard == 'probe':
                checks.update(vpn.run_vpn(STATE, token, results, journey, events))
            drain()
            assert tuple(r['journey'] for r in results) == JOURNEYS[shard], 'Unexpected journey sequence'
            assert all(r['passed'] for r in results), 'One or more journeys failed'
    finally:
        drain()  # Also collect every recording if a device or receiver guard raised.
        (OUT / 'receiver-assertions.json').write_text(json.dumps(checks, indent=2) + '\n')
        (OUT / 'summary.json').write_text(json.dumps(results, indent=2) + '\n')
        (OUT / 'receiver-requests.json').write_text(json.dumps(events(), indent=2) + '\n')
        # Fresh synthetic emulator diagnostics include adb/ANR/low-memory
        # evidence, but never the runner's environment or private receiver files.
        with (OUT / 'android-diagnostics.log').open('w') as log:
            subprocess.run(['adb', 'logcat', '-d', '-b', 'all'], stdout=log, stderr=subprocess.STDOUT, timeout=30)


if __name__ == '__main__':
    main()
