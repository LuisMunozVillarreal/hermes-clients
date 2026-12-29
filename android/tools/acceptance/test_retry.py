"""Host guards for the automatic retry journey, without Android or receiver dependencies."""
import os
from pathlib import Path
import runpy
import tempfile
import unittest
from unittest.mock import AsyncMock, Mock, patch

import run as acceptance


class RetryTests(unittest.IsolatedAsyncioTestCase):
    def test_waits_for_the_injected_sms_not_a_previous_message(self):
        with patch.object(acceptance.subprocess, 'check_output', side_effect=[
            'Row: 0 body=' + acceptance.SMS_BODY,
            'Row: 1 body=' + acceptance.CANCEL_SMS_BODY,
        ]) as query, patch.object(acceptance.time, 'sleep'):
            acceptance.wait_for_sms(acceptance.CANCEL_SMS_BODY)
            self.assertEqual(query.call_count, 2)

    async def test_only_first_sync_upload_fails_before_archive_write(self):
        with tempfile.TemporaryDirectory() as directory:
            state = Path(directory)
            async def receiver(scope, receive, send):
                if scope['path'] == '/batches':
                    await receive()
                    await receive()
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
                    await app({'type': 'http', 'path': path, 'headers': [(b'x-bridge-device', b'synthetic')],
                               'method': 'POST' if path == '/batches' else 'GET'},
                              AsyncMock(side_effect=[{'type': 'http.request', 'body': b'{"records":[', 'more_body': True},
                                                     {'type': 'http.request', 'body': b'{"content":"private"}]}'}]), send)
                    self.assertEqual(send.await_args_list[0].args[0]['status'], status)
                    self.assertEqual(send.await_args_list[-1].args[0]['type'], 'http.response.body')
                    expected = {'path': path, 'phase': phase, 'status': status}
                    if path == '/archive':
                        expected['device_get'] = True
                    elif status == 200:
                        expected['posted_records'] = 1
                    self.assertEqual(acceptance.events()[-1], expected)
                    if status == 503:
                        self.assertEqual(backend.await_count, 2)
                self.assertEqual(backend.await_count, 5)
                acceptance.assert_automatic_retry(acceptance.events()[1:-1])
                for method, headers in [('GET', []), ('GET', [(b'x-bridge-device', b' ')]),
                                        ('POST', [(b'x-bridge-device', b'synthetic')])]:
                    await app({'type': 'http', 'path': '/archive', 'method': method, 'headers': headers},
                              AsyncMock(), AsyncMock())
                    self.assertFalse(acceptance.events()[-1]['device_get'])

    def test_rejects_missing_reordered_or_duplicate_attempts(self):
        identity = {'path': '/archive', 'phase': '04-sync', 'status': 200, 'device_get': True}
        failed = {'path': '/batches', 'phase': '04-sync', 'status': 503}
        success = dict(failed, status=200, posted_records=1)
        for requests in ([identity, dict(identity, path='/reconcile'), failed, identity, success],
                         [identity, failed, dict(identity, device_get=False), success],
                         [], [identity, success], [identity, failed, success],
                         [identity, success, identity, failed], [identity, failed, identity, failed, success],
                         [identity, failed, identity, success, success],
                         [identity, failed, identity, dict(success, phase='intentional-resume')]):
            with self.subTest(requests=requests), self.assertRaises(AssertionError):
                acceptance.assert_automatic_retry(requests)

    def test_sync_launches_target_app_home_not_android_launcher_home(self):
        for journey in ('04-sync', '10-vpn-sync', '11-existing-vpn'):
            with self.subTest(journey=journey):
                flow = Path(__file__).with_name('flows').joinpath(f'{journey}.yaml').read_text()
                first_tap = flow.split('- launchApp:', 1)[1].split('- tapOn:', 1)[1].split('\n-', 1)[0]
                self.assertIn('id: nav_overview', first_tap)

    def test_maestro_waits_for_retry_then_success_without_another_tap(self):
        flow = Path(__file__).with_name('flows').joinpath('04-sync.yaml').read_text()
        sync = flow.split('- tapOn:\n    id: btn_sync', 1)[1]
        self.assertIn('Waiting to retry', sync)
        waiting, completed = sync.split('Sync completed successfully', 1)
        self.assertNotIn('tapOn:', waiting)
        self.assertEqual(waiting.count('- extendedWaitUntil:'), 2)
        self.assertIn('History', completed)
