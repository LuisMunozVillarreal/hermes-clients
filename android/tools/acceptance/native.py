"""Run and record one Android UI Automator test."""
from contextlib import contextmanager
import os
from pathlib import Path
import re
import secrets
import select
import shlex
import subprocess
import time
import xml.etree.ElementTree as ET


PACKAGE = 'com.lm3labs.automation'
SENTINEL = 'RECORDING_FAILURE_SENTINEL_NOT_A_REAL_CONTROL'


def check(text: str, method: str, expected_failure: bool):
    # am instrument exits zero even for failed, skipped or missing tests. Verify
    # both status bundles, not just the human-readable JUnit summary.
    classname, test = method.split('#')
    identity = [f'class={PACKAGE}.{classname}', 'current=1', 'id=AndroidJUnitRunner',
                'numtests=1', f'test={test}']
    started = ('1', sorted(identity))
    completed = ('0', sorted(identity))
    if expected_failure:
        completed = ('-2', sorted(identity + [f'stack=java.lang.AssertionError: {SENTINEL}']))

    # A status field can span several lines (notably stream and stack).
    records = re.split(r'^INSTRUMENTATION_', text.strip(), flags=re.M)
    if (len(records) < 3 or records[0] or records[-1] != 'CODE: -1'
            or not records[-2].startswith('RESULT: stream=')):
        raise AssertionError(f'Incomplete instrumentation result for {method}; see instrumentation.log')
    fields = []
    bundles = []
    for record in records[1:-2]:
        record = record.rstrip('\r\n')
        if record.startswith('STATUS: '):
            field = record.removeprefix('STATUS: ')
            if not field.startswith('stream='):
                fields.append(field.partition('\n\tat ')[0])
        elif record.startswith('STATUS_CODE: '):
            bundles.append((record.removeprefix('STATUS_CODE: '), sorted(fields)))
            fields = []
        else:
            raise AssertionError(f'Unexpected instrumentation record for {method}')
    if fields or bundles != [started, completed]:
        raise AssertionError(f'Unexpected instrumentation result for {method}; see instrumentation.log')

    summary = [' '.join(line.split()) for line in records[-2].splitlines()
               if line.startswith(('OK (', 'FAILURES!!!', 'Tests run:'))]
    expected = ['FAILURES!!!', 'Tests run: 1, Failures: 1'] if expected_failure else ['OK (1 test)']
    if summary != expected:
        raise AssertionError(f'Unexpected JUnit summary for {method}: {summary}')


def recorder_pid(stream):
    # A blocking readline could leave CI hung if adb stalls mid-line.
    deadline = time.monotonic() + 10
    data = b''
    while len(data) < 16 and b'\n' not in data:
        if not select.select([stream], [], [], max(0, deadline - time.monotonic()))[0]:
            raise RuntimeError('Timed out waiting for screenrecord PID')
        chunk = os.read(stream.fileno(), 16)
        if not chunk:
            break
        data += chunk
    if not re.fullmatch(rb'[1-9][0-9]*\r?\n', data) or int(data) <= 1:
        raise RuntimeError('Invalid screenrecord PID')
    return str(int(data))


@contextmanager
def recording(folder: Path):
    capture = folder / 'capture'
    capture.mkdir(parents=True)
    remote = f'/sdcard/acceptance-{secrets.token_hex(8)}.mp4'
    command = f'echo $$; exec screenrecord --time-limit 170 {remote}'
    recorder = subprocess.Popen(['adb', 'shell', command], stdout=subprocess.PIPE)
    assert recorder.stdout is not None
    pid = None
    try:
        pid = recorder_pid(recorder.stdout)
        time.sleep(1)
        if recorder.poll() is not None:
            raise RuntimeError('screenrecord failed to start')
        yield
    finally:
        try:
            stop(recorder, pid)
        finally:
            recorder.stdout.close()
            subprocess.run(['adb', 'pull', remote, str(capture / 'recording.mp4')], check=True, timeout=60)


def stop(recorder, pid):
    running = recorder.poll() is None
    try:
        if pid is None:
            recorder.kill()
        elif running:
            subprocess.run(['adb', 'shell', 'kill', '-2', pid], check=True, timeout=10)
        status = recorder.wait(timeout=15)
    except BaseException:
        recorder.kill()
        recorder.wait(timeout=5)
        raise
    if pid and (not running or status):
        raise RuntimeError(f'screenrecord exited unexpectedly: {status}')


def instrument(log: Path, method: str, token: str):
    classname, test = method.split('#')
    command = ['adb', 'shell', 'am', 'instrument', '-w', '-r', '-e', 'token', shlex.quote(token),
               '-e', 'class', f'{PACKAGE}.{shlex.quote(classname)}#{shlex.quote(test)}',
               f'{PACKAGE}/androidx.test.runner.AndroidJUnitRunner']
    with log.open('w') as stream:
        try:
            result = subprocess.run(command, stdout=stream, stderr=subprocess.STDOUT, timeout=150, text=True)
        except subprocess.TimeoutExpired:
            # TimeoutExpired includes the token in the command line.
            raise RuntimeError(f'Instrumentation timed out: {method}') from None
    if result.returncode:
        raise RuntimeError(f'Instrumentation exited with {result.returncode}: {method}')


def execute(folder: Path, method: str, token: str, expected_failure: bool):
    classname, test = method.split('#')
    log = folder / 'instrumentation.log'
    with recording(folder):
        suite = ET.Element('testsuite', name=classname, tests='1', failures='0')
        case = ET.SubElement(suite, 'testcase', classname=f'{PACKAGE}.{classname}', name=test)
        try:
            instrument(log, method, token)
            check(log.read_text(), method, expected_failure)
        except Exception as error:
            suite.set('failures', '1')
            failure = ET.SubElement(case, 'failure', message=str(error))
            if log.exists():
                failure.text = log.read_text(errors='replace')
            raise
        else:
            if expected_failure:
                suite.set('failures', '1')
                ET.SubElement(case, 'failure', message=SENTINEL, type='java.lang.AssertionError').text = SENTINEL
        finally:
            ET.ElementTree(suite).write(folder / 'junit.xml', encoding='utf-8', xml_declaration=True)
