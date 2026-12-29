"""Host guards for the automatic retry journey, without Android or receiver dependencies."""
import os
from pathlib import Path
import runpy
import tempfile
import unittest
from unittest.mock import AsyncMock, Mock, patch

import run as acceptance


AUTOMATION = acceptance.ROOT / 'automation/src/main/java/com/lm3labs/automation'


def kotlin_body(cls, method):
    source = (AUTOMATION / f'{cls}.kt').read_text()
    body = source.split(f'fun {method}(', 1)[1].split('{', 1)[1].split('\n    }', 1)[0]
    return '\n'.join(line.partition('//')[0] for line in body.splitlines()).strip()


class RetryTests(unittest.IsolatedAsyncioTestCase):
    async def test_only_first_sync_upload_fails_before_archive_write(self):
        with tempfile.TemporaryDirectory() as directory:
            state = Path(directory)
            async def receiver(scope, receive, send):
                await send({'type': 'http.response.start', 'status': 200})
                await send({'type': 'http.response.body', 'body': b''})

            backend = AsyncMock(side_effect=receiver)
            module = Mock(build_app=Mock(return_value=backend))
            with (patch.dict(os.environ, BRIDGE_ACCEPTANCE_STATE=directory, BRIDGE_ACCEPTANCE_TOKEN='synthetic'),
                  patch.dict('sys.modules', {'call_log_receiver.main': module}),
                  patch.object(acceptance, 'STATE', state)):
                app = runpy.run_path(str(Path(__file__).with_name('receiver_fixture.py')))['app']
                (state / 'fail-first-upload').touch()
                for phase, path, status in [('setup', '/batches', 200), ('04-sync', '/archive', 200),
                                            ('04-sync', '/batches', 503), ('04-sync', '/archive', 200),
                                            ('04-sync', '/batches', 200), ('intentional-resume', '/batches', 200)]:
                    (state / 'phase').write_text(phase)
                    send = AsyncMock()
                    await app({'type': 'http', 'path': path, 'method': 'POST' if path == '/batches' else 'GET'},
                              AsyncMock(), send)
                    self.assertEqual(send.await_args_list[0].args[0]['status'], status)
                    self.assertEqual(send.await_args_list[-1].args[0]['type'], 'http.response.body')
                    self.assertEqual(acceptance.events()[-1], {'path': path, 'phase': phase, 'status': status})
                    if status == 503:
                        self.assertEqual(backend.await_count, 2)
                self.assertEqual(backend.await_count, 5)
                acceptance.assert_automatic_retry(acceptance.events()[1:-1])

    def test_wait_for_inbox_even_when_modem_accepts_sms_immediately(self):
        body = acceptance.CANCEL_SMS_BODY
        with (patch('evidence.subprocess.check_output', side_effect=[
                'NOT_READY', 'LOADED', 'OK', 'No result found.',
                'Row: 0 body=' + acceptance.SMS_BODY, 'Row: 1 body=' + body]) as adb,
              patch('evidence.time.sleep')):
            acceptance.send_sms(body)
        calls = [c.args[0] for c in adb.call_args_list]
        self.assertEqual([c[1] for c in calls], ['shell', 'shell', 'emu', 'shell', 'shell', 'shell'])
        self.assertEqual(calls[2][-1], body)
        self.assertIn('content://sms/inbox', calls[-1])

    def test_missing_sms_does_not_allow_empty_sync_or_reinject(self):
        with (patch('evidence.subprocess.check_output', side_effect=['LOADED', 'OK', 'No result found.']) as adb,
              patch('evidence.time.monotonic', side_effect=[0, 90]),
              self.assertRaisesRegex(TimeoutError, 'inbox')):
            acceptance.send_sms(acceptance.SMS_BODY)
        self.assertEqual(adb.call_count, 3)

    def test_rejects_missing_reordered_or_duplicate_attempts(self):
        identity = {'path': '/archive', 'phase': '04-sync', 'status': 200}
        failed = {'path': '/batches', 'phase': '04-sync', 'status': 503}
        success = dict(failed, status=200)
        for requests in ([], [identity, success], [identity, failed, success],
                         [identity, success, identity, failed], [identity, failed, identity, failed, success],
                         [identity, failed, identity, success, success],
                         [identity, failed, identity, dict(success, phase='intentional-resume')]):
            with self.subTest(requests=requests), self.assertRaises(AssertionError):
                acceptance.assert_automatic_retry(requests)

    def test_sync_launches_target_app_home_not_android_launcher_home(self):
        device = (AUTOMATION / 'DeviceFlow.kt').read_text()
        self.assertIn(f'val app = "{acceptance.PACKAGE}"', device)
        self.assertIn('fun id(name: String): BySelector = By.res(app, name)', device)
        self.assertIn('fun control(name: String): UiObject2 = visible(id(name)', device)
        for journey in ('04-sync', '10-vpn-sync', '11-existing-vpn'):
            with self.subTest(journey=journey):
                cls, method = acceptance.METHODS[journey].split('#')
                body = kotlin_body(cls, method)
                if cls == 'Sync':
                    self.assertRegex(body, r'^launch\(\)\s+openHome\(\)')
                    self.assertTrue(kotlin_body(cls, 'openHome').startswith('tapTab("nav_overview", "Home")'))
                    self.assertIn('val tab = control(name)', kotlin_body(cls, 'tapTab'))
                else:
                    self.assertRegex(body, r'^launch\(\)\s+syncFromHome\(\)')
                    self.assertTrue(kotlin_body(cls, 'syncFromHome').startswith(
                        'visible(id("nav_overview").desc("Home").enabled(true)).click()'))

    def test_sync_waits_for_retry_then_success_without_another_tap(self):
        start = kotlin_body('Sync', 'startSync')
        self.assertRegex(start, r'control\("btn_sync"\)\.click\(\)\s+observe\(\)')
        self.assertEqual(start.count('.click('), 1)
        sync = kotlin_body('Sync', 'sync')
        self.assertEqual(sync.count('startSync'), 1)
        self.assertRegex(sync, r'startSync\s*\{\s*visible\(id\("tv_status"\)\.textContains\("Waiting to retry"\), 30_000\)'
                               r'\s*\}\s*completed\(90_000\)')
        self.assertEqual(kotlin_body('Sync', 'completed'),
                         'visible(id("tv_status").textContains("Sync completed successfully"), timeout)')
        self.assertIn('verifyHistory()', sync.split('completed(90_000)', 1)[1])
        self.assertIn('tapTab("nav_synced", "History")', kotlin_body('Sync', 'verifyHistory'))
