"""Assertions against the real isolated receiver's durable SQLite archive."""
import json
import sqlite3
import subprocess
import time
import xml.etree.ElementTree as ET

CANCEL_SMS_BODY = 'Hermes synthetic pending cancellation message'
SMS_BODY = 'Hermes synthetic acceptance message'
SMS_ADDRESS = '15555550123'


def assert_emulator(serial, qemu):
    assert serial.startswith('emulator-') and qemu == '1', 'Refusing non-emulator device'


def send_sms(body):
    # A freshly booted modem can acknowledge a send before Messages has
    # stored it. Never start a sync against an empty inbox or send twice.
    def adb(*args):
        return subprocess.check_output(['adb', *args], text=True, timeout=10).strip()

    deadline = time.monotonic() + 60
    while adb('shell', 'getprop', 'gsm.sim.state').split(',')[0] not in ('READY', 'LOADED'):
        if time.monotonic() >= deadline:
            raise TimeoutError('Emulator SIM did not become ready')
        time.sleep(0.5)
    adb('emu', 'sms', 'send', SMS_ADDRESS, body)
    while True:
        rows = adb('shell', 'content', 'query', '--uri', 'content://sms/inbox', '--projection', 'body')
        if any(row.partition(' body=')[2] == body for row in rows.splitlines()):
            return
        if time.monotonic() >= deadline:
            raise TimeoutError('Synthetic SMS missing from Android inbox')
        time.sleep(0.5)


def assert_archive(path, resumed=False):
    with sqlite3.connect(path) as db:
        records = [json.loads(row[0]) for row in db.execute('SELECT content FROM records')]
        receipts = db.execute('SELECT COUNT(*) FROM receipts').fetchone()[0]
    bodies = [SMS_BODY, CANCEL_SMS_BODY] if resumed else [SMS_BODY]
    assert len(records) == len(bodies), f'Expected {len(bodies)} synthetic SMS, got {len(records)} records'
    assert sorted(sms.get('body', '') for sms in records) == sorted(bodies)
    for sms in records:
        assert sms.get('category') == 'sms'
        assert sms['address'] == SMS_ADDRESS
        assert sms['direction'] == 'incoming' and sms['state'] == 'inbox'
        assert isinstance(sms['timestamp'], int) and sms['timestamp'] > 0
    assert receipts == len(bodies), f'Expected {len(bodies)} durable batch receipts, got {receipts}'
    return {'records': len(records), 'receipts': receipts, 'synthetic_sms_verified': True}


def assert_cancelled_ui(xml):
    nodes = {node.get('resource-id', '').rsplit('/', 1)[-1]: node
             for node in ET.fromstring(xml).iter('node')}
    assert 'Sync was cancelled.' in nodes['tv_status'].get('text', ''), 'Cancellation is not terminal'
    # MainActivity derives these from BOTH WorkManager state and BridgeOperation
    # ownership. Terminal text alone can precede the owner's cleanup.
    assert nodes['btn_sync'].get('enabled') == 'true', 'Sync owner is still active'
    assert 'btn_cancel_sync' not in nodes, 'Cancel controls should be hidden when idle'


def assert_no_uploads(events):
    assert events, 'No receiver requests observed'
    assert any(e['path'] == '/archive' and e['status'] == 200 for e in events), 'No authenticated identity request'
    assert not any(e['path'] == '/batches' for e in events), 'Unexpected upload during configuration or connection'
