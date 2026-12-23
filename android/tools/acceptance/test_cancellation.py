"""Cancellation must survive response release with pending data and a live app."""
import json
from pathlib import Path
import sqlite3
import tempfile
import unittest
from unittest.mock import patch

import evidence
import run as acceptance


class CancellationTests(unittest.TestCase):
    def test_terminal_text_alone_does_not_prove_owner_stopped(self):
        for sync, cancel in [('false', None), ('false', 'true'), ('true', 'true')]:
            with self.assertRaises(AssertionError):
                evidence.assert_cancelled_ui(self.ui(sync, cancel))
        evidence.assert_cancelled_ui(self.ui('true', None))
        with self.assertRaises(AssertionError):
            evidence.assert_cancelled_ui(self.ui('true', 'false'))
        with self.assertRaises(AssertionError):
            evidence.assert_cancelled_ui(self.ui('true', None).replace('Sync was cancelled.', 'Sync completed successfully.'))

    @staticmethod
    def ui(sync, cancel):
        cancel_node = '' if cancel is None else f'<node resource-id="com.lm3labs.hermesbridge.ci:id/btn_cancel_sync" enabled="{cancel}"/>'
        return f'''<hierarchy>
          <node resource-id="com.lm3labs.hermesbridge.ci:id/tv_status" text="Sync was cancelled."/>
          <node resource-id="com.lm3labs.hermesbridge.ci:id/btn_sync" enabled="{sync}"/>
          {cancel_node}
        </hierarchy>'''

    def test_post_release_upload_is_rejected_before_next_flow(self):
        with tempfile.TemporaryDirectory() as directory:
            state = Path(directory)
            (state / 'hold-identity').touch()
            (state / 'identity-held').touch()

            def release(_):
                self.assertFalse((state / 'hold-identity').exists())
                (state / 'identity-released').touch()

            def requests():
                # The assertion must inspect traffic AFTER unblocking the response.
                self.assertFalse((state / 'hold-identity').exists())
                return [{'path': '/v2/batches', 'status': 200}]

            with patch.object(acceptance, 'STATE', state), \
                    patch.object(acceptance.time, 'sleep', side_effect=release), \
                    patch.object(acceptance, 'events', side_effect=requests):
                with self.assertRaisesRegex(AssertionError, 'Cancelled sync uploaded'):
                    acceptance.finish_cancellation(0, '123')

    def test_disconnected_cancelled_client_needs_no_http_response(self):
        with tempfile.TemporaryDirectory() as directory:
            state = Path(directory)
            (state / 'hold-identity').touch()
            (state / 'identity-held').touch()
            (state / 'journeys/05-cancellation').mkdir(parents=True)

            def release(_):
                self.assertFalse((state / 'hold-identity').exists())
                (state / 'identity-released').touch()

            with patch.object(acceptance, 'STATE', state), \
                    patch.object(acceptance, 'OUT', state), \
                    patch.object(acceptance.time, 'sleep', side_effect=release), \
                    patch.object(acceptance.time, 'monotonic', side_effect=[0, 0, 0, 6]), \
                    patch.object(acceptance, 'events', return_value=[]), \
                    patch.object(acceptance, 'run'), \
                    patch.object(acceptance.subprocess, 'check_output', side_effect=['123', self.ui('true', None)]):
                result = acceptance.finish_cancellation(0, '123')
            self.assertTrue(result['owner_and_work_inactive'])

    def test_intentional_resumption_requires_both_messages_and_two_receipts(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / 'archive.sqlite'
            with sqlite3.connect(path) as db:
                db.executescript('CREATE TABLE records(content TEXT); CREATE TABLE receipts(batch_id TEXT);')
                for body in [evidence.SMS_BODY, evidence.CANCEL_SMS_BODY]:
                    db.execute('INSERT INTO records VALUES (?)', (json.dumps({
                        'category': 'sms', 'body': body, 'address': evidence.SMS_ADDRESS,
                        'direction': 'incoming', 'state': 'inbox', 'timestamp': 1700000000000}),))
                db.execute("INSERT INTO receipts VALUES ('initial')")
            with self.assertRaises(AssertionError):
                evidence.assert_archive(path, resumed=True)
            with sqlite3.connect(path) as db:
                db.execute("INSERT INTO receipts VALUES ('intentional-resume')")
            self.assertEqual(evidence.assert_archive(path, resumed=True)['records'], 2)
            with self.assertRaises(AssertionError):
                evidence.assert_archive(path)


if __name__ == '__main__':
    unittest.main()
