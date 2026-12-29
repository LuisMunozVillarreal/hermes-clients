import os
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch
import xml.etree.ElementTree as ET

import native


METHOD = 'Setup#configuration'
SENTINEL = 'RECORDING_FAILURE_SENTINEL_NOT_A_REAL_CONTROL'


# AndroidJUnitRunner -w -r reports the class and test at both start and completion.
def output(failure=None):
    metadata = ('INSTRUMENTATION_STATUS: class=com.lm3labs.automation.Setup\n'
                'INSTRUMENTATION_STATUS: current=1\n'
                'INSTRUMENTATION_STATUS: id=AndroidJUnitRunner\n'
                'INSTRUMENTATION_STATUS: numtests=1\n')
    test = 'INSTRUMENTATION_STATUS: test=configuration\n'
    start = metadata + 'INSTRUMENTATION_STATUS: stream=\ncom.lm3labs.automation.Setup:\n' + test
    if failure:
        status = (f'INSTRUMENTATION_STATUS: stack=java.lang.AssertionError: {failure}\n'
                  '\tat org.junit.Assert.fail(Assert.java:89)\n\n'
                  'INSTRUMENTATION_STATUS: stream=\nError in configuration(com.lm3labs.automation.Setup):\n'
                  f'java.lang.AssertionError: {failure}\n')
        summary = f'There was 1 failure:\njava.lang.AssertionError: {failure}\nFAILURES!!!\nTests run: 1,  Failures: 1'
    else:
        status = 'INSTRUMENTATION_STATUS: stream=.\n'
        summary = 'OK (1 test)'
    end = metadata + status + test
    return (start + 'INSTRUMENTATION_STATUS_CODE: 1\n' + end +
            f'INSTRUMENTATION_STATUS_CODE: {-2 if failure else 0}\n'
            f'INSTRUMENTATION_RESULT: stream=\n\nTime: 1.934\n\n{summary}\n\n\nINSTRUMENTATION_CODE: -1\n')


class InstrumentationTest(unittest.TestCase):
    def test_only_intended_failure_counts(self):
        text = output(SENTINEL)
        native.check(text, METHOD, True)
        for bad in (output('unexpected'), output(SENTINEL + ' extra'), output(SENTINEL + '\nextra'), output(),
                    text.replace('stack=java.lang.AssertionError', 'stack=java.lang.IllegalStateException'),
                    text.replace('Failures: 1', 'Failures: 2')):
            with self.assertRaises(AssertionError):
                native.check(bad, METHOD, True)
        with self.assertRaises(AssertionError):
            native.check(text, METHOD, False)

    def test_one_completed_test_required(self):
        good = output()
        native.check(good, METHOD, False)
        for bad in ('', good.replace('1 test', '0 tests'), good + good,
                    good.replace('test=configuration', 'test=upgrade', 1),
                    good.replace('class=com.lm3labs.automation.Setup', 'class=com.lm3labs.automation.Other'),
                    good.replace('numtests=1', 'numtests=2'),
                    good.replace('STATUS_CODE: 0', 'STATUS_CODE: -3'),
                    good.replace('STATUS_CODE: 1', 'STATUS_CODE: 1\nINSTRUMENTATION_STATUS_CODE: 1'),
                    good.replace('INSTRUMENTATION_CODE: -1', 'INSTRUMENTATION_CODE: -10'),
                    good.replace('OK (1 test)', '') + 'OK (1 test)\n',
                    good + 'INSTRUMENTATION_FAILED: process crashed\n'):
            with self.subTest(bad=bad), self.assertRaises(AssertionError):
                native.check(bad, METHOD, False)


class ExecutionTest(unittest.TestCase):
    def setUp(self):
        self.folder = Path(self.enterContext(tempfile.TemporaryDirectory()))
        self.start = self.enterContext(patch.object(subprocess, 'Popen'))
        self.recorder = self.start.return_value
        self.recorder.poll.return_value = None
        self.recorder.wait.return_value = 0
        reader, writer = os.pipe()
        self.recorder.stdout = self.enterContext(os.fdopen(reader, 'rb'))
        self.pipe = self.enterContext(os.fdopen(writer, 'wb', buffering=0))
        self.pipe.write(b'4123\n')
        self.enterContext(patch.object(native.time, 'sleep'))
        self.commands = []
        self.text = output()
        self.exit_code = 0
        self.enterContext(patch.object(subprocess, 'run', side_effect=self.adb))

    def adb(self, args, *, timeout, **kwargs):
        self.assertGreater(timeout, 0)
        self.commands.append(args)
        if 'instrument' in args:
            kwargs['stdout'].write(self.text)
            if self.exit_code is None:
                raise subprocess.TimeoutExpired(args, timeout)
            return subprocess.CompletedProcess(args, self.exit_code)
        elif args[1] == 'pull':
            self.recorder.wait.assert_called()
            Path(args[-1]).write_bytes(b'video')
        return subprocess.CompletedProcess(args, 0)

    def assert_recorded(self):
        remote = self.start.call_args.args[0][-1].split()[-1]
        self.assertIn('exec screenrecord --time-limit 170 ', self.start.call_args.args[0][-1])
        video = self.folder / 'capture/recording.mp4'
        self.assertEqual(self.commands[-2:], [['adb', 'shell', 'kill', '-2', '4123'],
                                             ['adb', 'pull', remote, str(video)]])
        self.assertEqual(list(self.folder.rglob('*.mp4')), [video])
        self.assertEqual(video.read_bytes(), b'video')
        self.assertEqual((self.folder / 'instrumentation.log').read_text(), self.text)

    def test_only_runs_requested_driver_and_records_one_test(self):
        native.execute(self.folder, METHOD, 'fixture', False)
        self.assert_recorded()
        self.assertEqual(len(self.commands), 3)
        self.assertEqual(self.commands[0], ['adb', 'shell', 'am', 'instrument', '-w', '-r',
                         '-e', 'token', 'fixture', '-e', 'class', 'com.lm3labs.automation.Setup#configuration',
                         'com.lm3labs.automation/androidx.test.runner.AndroidJUnitRunner'])
        report = ET.parse(self.folder / 'junit.xml')
        case, = report.findall('.//testcase')
        self.assertEqual(case.get('classname'), 'com.lm3labs.automation.Setup')
        self.assertEqual(case.get('name'), 'configuration')
        self.assertIsNone(case.find('failure'))

    def test_probe_reports_the_exact_junit_failure(self):
        self.text = output(SENTINEL)
        native.execute(self.folder, METHOD, 'fixture', True)
        self.assert_recorded()
        suite = ET.parse(self.folder / 'junit.xml').getroot()
        self.assertEqual(suite.get('failures'), '1')
        failure, = suite.findall('.//testcase/failure')
        self.assertEqual(failure.get('message'), SENTINEL)

    def test_ordinary_failure_still_records_and_reports_failure(self):
        self.text = output('Failed <assertion>')
        with self.assertRaises(AssertionError):
            native.execute(self.folder, METHOD, 'fixture', False)
        self.assert_recorded()
        failure, = ET.parse(self.folder / 'junit.xml').findall('.//testcase/failure')
        self.assertIn('Failed <assertion>', failure.text or '')

    def test_failed_adb_cannot_pass_even_with_a_complete_log(self):
        self.exit_code = 1
        with self.assertRaisesRegex(RuntimeError, 'exit'):
            native.execute(self.folder, METHOD, 'fixture', False)
        self.assert_recorded()
        self.assertIsNotNone(ET.parse(self.folder / 'junit.xml').find('.//failure'))

    def test_timeout_keeps_partial_log_and_video_without_exposing_command(self):
        self.exit_code = None
        self.text = 'INSTRUMENTATION_STATUS: current=1\n'
        with self.assertRaisesRegex(RuntimeError, 'timed out') as failure:
            native.execute(self.folder, METHOD, 'fixture', False)
        self.assert_recorded()
        self.assertNotIn('fixture', str(failure.exception))
        self.assertNotIn('fixture', (self.folder / 'junit.xml').read_text())

    def test_stalled_recorder_is_killed_reaped_and_pulled(self):
        self.recorder.wait.side_effect = [subprocess.TimeoutExpired('screenrecord', 15), -9]
        with self.assertRaises(subprocess.TimeoutExpired):
            native.execute(self.folder, METHOD, 'fixture', False)
        self.recorder.kill.assert_called_once()
        self.assertEqual(self.recorder.wait.call_count, 2)
        for call in self.recorder.wait.call_args_list:
            self.assertGreater(call.kwargs['timeout'], 0)
        self.assert_recorded()

    def test_premature_exit_is_not_a_successful_recording(self):
        self.recorder.poll.side_effect = [None, 0]
        with self.assertRaisesRegex(RuntimeError, 'screenrecord'):
            native.execute(self.folder, METHOD, 'fixture', False)
        self.assertEqual(self.commands[-1][1], 'pull')
        self.assertNotIn(['adb', 'shell', 'kill', '-2', '4123'], self.commands)

    def test_nonzero_recorder_exit_still_pulls(self):
        self.recorder.wait.return_value = 1
        with self.assertRaisesRegex(RuntimeError, 'screenrecord'):
            native.execute(self.folder, METHOD, 'fixture', False)
        self.assert_recorded()

    def test_no_pid_by_deadline_does_not_start_instrumentation(self):
        with patch('select.select', return_value=([], [], [])) as select_pid:
            with self.assertRaisesRegex(RuntimeError, 'PID'):
                native.execute(self.folder, METHOD, 'fixture', False)
        self.assertGreater(select_pid.call_args.args[-1], 0)
        self.recorder.kill.assert_called_once()
        self.assertEqual([args[1] for args in self.commands], ['pull'])

    def test_never_signals_an_invalid_pid(self):
        self.recorder.stdout.readline()
        self.pipe.write(b'0\n')
        with self.assertRaisesRegex(RuntimeError, 'PID'):
            native.execute(self.folder, METHOD, 'fixture', False)
        self.recorder.kill.assert_called_once()
        self.assertEqual([args[1] for args in self.commands], ['pull'])
