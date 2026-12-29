"""Host-side evidence guards; these do not replace installed-APK journeys."""
import json
from pathlib import Path
import sqlite3
import tempfile
import unittest

from evidence import assert_sync_trace, assert_archive, assert_no_uploads, assert_emulator


class EvidenceTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.db = self.root / 'archive.sqlite'
        with sqlite3.connect(self.db) as db:
            db.executescript('CREATE TABLE records(content TEXT); CREATE TABLE receipts(batch_id TEXT);')

    def test_physical_device_is_rejected_before_collection(self):
        for serial, qemu in [('physical-phone', '0'), ('emulator-5554', '0'), ('physical-phone', '1')]:
            with self.assertRaises(AssertionError):
                assert_emulator(serial, qemu)
        assert_emulator('emulator-5554', '1')

    def test_repeat_and_incremental_sync_require_exact_device_requests(self):
        lookup = {'path': '/archive', 'status': 200, 'device_get': True}
        upload = {'path': '/batches', 'status': 200, 'posted_records': 1}
        assert_sync_trace([lookup], upload=False)
        assert_sync_trace([lookup, upload], upload=True)
        for trace in ([], [lookup, lookup], [lookup, upload], [dict(lookup, device_get=False)]):
            with self.subTest(trace=trace), self.assertRaises(AssertionError):
                assert_sync_trace(trace, upload=False)
        for trace in ([lookup], [upload], [lookup, dict(upload, posted_records=2)],
                      [lookup, {'path': '/reconcile', 'status': 200}, upload],
                      [lookup, upload, upload], [lookup, dict(upload, status=503)]):
            with self.subTest(trace=trace), self.assertRaises(AssertionError):
                assert_sync_trace(trace, upload=True)

    def test_missing_upload_cannot_pass(self):
        with self.assertRaises(AssertionError):
            assert_archive(self.db)

    def test_wrong_payload_cannot_pass(self):
        with sqlite3.connect(self.db) as db:
            db.execute('INSERT INTO records VALUES (?)', (json.dumps({'body': 'wrong'}),))
            db.execute("INSERT INTO receipts VALUES ('batch')")
        with self.assertRaises(AssertionError):
            assert_archive(self.db)

    def test_unexpected_upload_cannot_pass(self):
        events = [{'path': '/archive', 'status': 200}, {'path': '/batches', 'status': 200}]
        with self.assertRaisesRegex(AssertionError, 'Unexpected upload'):
            assert_no_uploads(events)

    def test_validation_without_upload_is_allowed(self):
        assert_no_uploads([{'path': '/archive', 'status': 200},
                           {'path': '/reconcile', 'status': 200}])

    def test_expected_sms_and_one_receipt_pass(self):
        sms = {'category': 'sms', 'body': 'Hermes synthetic acceptance message',
               'address': '15555550123', 'direction': 'incoming', 'state': 'inbox',
               'timestamp': 1700000000000}
        with sqlite3.connect(self.db) as db:
            db.execute('INSERT INTO records VALUES (?)', (json.dumps(sms),))
            db.execute("INSERT INTO receipts VALUES ('batch')")
        self.assertEqual(assert_archive(self.db)['receipts'], 1)
        with sqlite3.connect(self.db) as db:
            db.execute("INSERT INTO receipts VALUES ('duplicate')")
        with self.assertRaises(AssertionError):
            assert_archive(self.db)


if __name__ == '__main__':
    unittest.main()
