"""Paired, disposable Android benchmark. Never replaces the Maestro checks."""
import hashlib
import json
import os
import re
import secrets
import subprocess
import time

import run as host
from evidence import assert_emulator, assert_no_uploads


def check(text, failure):
    assert text.count('INSTRUMENTATION_CODE: -1') == 1
    statuses = re.findall(r'^INSTRUMENTATION_STATUS_CODE: (-?\d+)', text, re.M)
    assert [s for s in statuses if int(s) <= 0] == (['-2'] if failure else ['0'])
    if failure:
        assert 'stack=java.lang.AssertionError: PILOT_SENTINEL' in text
        assert re.search(r'Tests run: 1,\s+Failures: 1\b', text)
    else:
        assert 'OK (1 test)' in text and 'FAILURES!!!' not in text


def adb(*args, timeout=60):
    return subprocess.check_output(['adb', *map(str, args)], text=True, timeout=timeout).strip()


def native(method, token, folder):
    raw = folder / 'capture'
    raw.mkdir(parents=True)
    remote = f'/sdcard/{method}.mp4'
    with subprocess.Popen(['adb', 'shell', f'echo $$; exec screenrecord --time-limit 170 {remote}'],
                          text=True, stdout=subprocess.PIPE) as recorder:
        assert recorder.stdout is not None
        pid = recorder.stdout.readline().strip()
        assert pid.isdigit()
        try:
            time.sleep(1)
            assert recorder.poll() is None
            text = adb('shell', 'am', 'instrument', '-w', '-r', '-e', 'token', token,
                       '-e', 'class', f'com.lm3labs.hermesbridge.Pilot#{method}',
                       host.PACKAGE + '.test/androidx.test.runner.AndroidJUnitRunner', timeout=150)
            print(text, flush=True)
            (folder / 'instrumentation.log').write_text(text)
            check(text, method == 'failure')
        finally:
            try:
                if recorder.poll() is None:
                    adb('shell', 'kill', '-2', pid)
                recorder.wait(timeout=15)
            finally:
                if recorder.poll() is None:
                    recorder.kill()
                adb('pull', remote, raw / 'recording.mp4')
                video = host.verify_video(folder, source='capture')
                (folder / 'video.json').write_text(json.dumps(video))
    return video


def main():
    assert os.environ['RUNNER_ENVIRONMENT'] == 'github-hosted'
    assert_emulator(adb('get-serialno'), adb('shell', 'getprop', 'ro.kernel.qemu'))
    assert not (host.STATE / 'archive.sqlite').exists()
    adb('shell', 'wm', 'size', '720x1280')
    adb('shell', 'wm', 'density', '280')
    apk = host.OUT / 'apk/tested.apk'
    adb('install', '-R', apk)
    installed = adb('shell', 'pm', 'path', host.PACKAGE).removeprefix('package:')
    pulled = host.STATE / 'installed.apk'
    adb('pull', installed, pulled)
    assert pulled.read_bytes() == apk.read_bytes()
    driver = host.OUT / 'apk/pilot.apk'
    adb('install', '-t', '-R', driver)
    report = {'driver_sha256': hashlib.sha256(driver.read_bytes()).hexdigest(),
              'installed_sha256': hashlib.sha256(apk.read_bytes()).hexdigest(), 'results': []}
    token = secrets.token_hex(24)
    with host.receiver(token):
        for engine in ('maestro', os.environ['PILOT']):
            for method, flow in [('bootstrap', '01-bootstrap'), ('connection', '03-connection'),
                                 ('failure', '07-recording-failure')]:
                adb('shell', 'am', 'force-stop', host.PACKAGE)
                if method != 'connection':
                    assert adb('shell', 'pm', 'clear', host.PACKAGE) == 'Success'
                offset = len(host.events())
                start = time.monotonic()
                if engine == 'maestro':
                    result = host.journey(flow, token, expected_failure=method == 'failure')
                    assert result['passed'], result
                    video = result['video']
                else:
                    video = native(method, token, host.OUT / 'journeys' / f'{engine}-{method}')
                elapsed = time.monotonic() - start
                requests = host.events()[offset:]
                if method != 'failure':
                    assert_no_uploads(requests)
                else:
                    assert not requests
                row = dict(engine=engine, method=method, seconds=round(elapsed, 3),
                           requests=requests, video=video)
                print(json.dumps(row), flush=True)
                report['results'].append(row)
                (host.OUT / 'benchmark.json').write_text(json.dumps(report, indent=2))


if __name__ == '__main__':
    main()