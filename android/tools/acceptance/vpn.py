"""Two disposable Android peers and a receiver reachable only over WireGuard."""
from contextlib import contextmanager, closing
import json
import os
import socket
import sqlite3
import subprocess
import time

from evidence import SMS_ADDRESS, SMS_BODY, assert_archive, assert_no_uploads

DEVICE = 'wg-accept'
HOST = '10.77.0.1'
PACKAGE = 'com.lm3labs.hermesbridge.ci'
JOURNEYS = ('08-vpn-setup', '09-vpn-test', '10-vpn-sync', '11-existing-vpn', '12-existing-vpn-unavailable')


def cmd(*args, data=None):
    return subprocess.check_output(args, input=data, text=True, timeout=45).strip()


def verify_route(events, before, after, *, external, upload, unavailable=False):
    index = int(external)
    assert after[index] > before[index], 'No inbound traffic on the expected WireGuard peer'
    assert after[1-index] == before[1-index], 'Wrong VPN peer carried traffic'
    assert events and events[0]['path'] == '/archive'
    if unavailable:
        assert external and not upload and all(e['path'] == '/archive' and e['status'] == 503 for e in events)
        return
    assert all(e['status'] == 200 for e in events), events
    assert sum(e['path'] == '/batches' for e in events) == int(upload), events
    if not upload:
        assert_no_uploads(events)


@contextmanager
def tunnel_only():
    # The emulator's NAT can reach host-local addresses over loopback.
    rule = ('!', '-i', DEVICE, '-d', HOST + '/32', '-p', 'tcp', '--dport', '8443',
            '-j', 'REJECT', '--reject-with', 'tcp-reset')
    cmd('sudo', 'iptables', '-I', 'INPUT', *rule)
    try:
        yield
    finally:
        cmd('sudo', 'iptables', '-D', 'INPUT', *rule)


@contextmanager
def peers(state):
    # Only the disposable Linux runner may create this network. Never reuse an interface.
    assert os.environ.get('RUNNER_ENVIRONMENT') == 'github-hosted'
    server_key = cmd('wg', 'genkey')
    server = cmd('wg', 'pubkey', data=server_key + '\n')
    configs, public = [], []
    cmd('sudo', 'ip', 'link', 'add', DEVICE, 'type', 'wireguard')
    try:
        cmd('sudo', 'ip', 'address', 'add', HOST + '/29', 'dev', DEVICE)
        cmd('sudo', 'wg', 'set', DEVICE, 'listen-port', '51820', 'private-key', '/dev/stdin', data=server_key + '\n')
        for ip in ('10.77.0.2/32', '10.77.0.3/32'):
            key = cmd('wg', 'genkey')
            public.append(cmd('wg', 'pubkey', data=key + '\n'))
            cmd('sudo', 'wg', 'set', DEVICE, 'peer', public[-1], 'allowed-ips', ip)
            configs.append(f'[Interface]\nAddress = {ip}\nPrivateKey = {key}\n\n[Peer]\nPublicKey = {server}\n'
                           f'Endpoint = 10.0.2.2:51820\nAllowedIPs = {HOST}/32\n')
        cmd('sudo', 'ip', 'link', 'set', DEVICE, 'up')

        def counters():
            rows = cmd('sudo', 'wg', 'show', DEVICE, 'transfer').splitlines()
            inbound = {key: int(rx) for key, rx, _ in (row.split() for row in rows)}
            return tuple(inbound[key] for key in public)

        with tunnel_only(), subprocess.Popen([
            'socat', f'TCP4-LISTEN:8443,bind={HOST},reuseaddr,fork', 'TCP4:127.0.0.1:8443'
        ]) as proxy:
            try:
                for _ in range(50):
                    assert proxy.poll() is None, 'VPN-only listener failed'
                    if HOST + ':8443' in cmd('ss', '-ltn'):
                        break
                    time.sleep(.1)
                else:
                    raise AssertionError('Missing VPN-only listener')
                with socket.socket() as direct:
                    direct.settimeout(2)
                    assert direct.connect_ex((HOST, 8443)) != 0, 'Receiver reachable without tunnel'
                path = state / 'bridge.conf'
                path.write_text(configs[0])
                try:
                    cmd('adb', 'push', str(path), '/sdcard/Download/bridge.conf')
                    cmd('adb', 'shell', 'am', 'broadcast', '-a', 'android.intent.action.MEDIA_SCANNER_SCAN_FILE',
                        '-d', 'file:///sdcard/Download/bridge.conf')
                    yield configs[1], counters
                finally:
                    path.unlink(missing_ok=True)
                    cmd('adb', 'shell', 'rm', '-f', '/sdcard/Download/bridge.conf')
            finally:
                proxy.terminate()
    finally:
        cmd('sudo', 'ip', 'link', 'del', DEVICE)


def tunnels():
    names = cmd('adb', 'shell', 'ls', '/sys/class/net').split()
    return {name for name in names if name.startswith('tun') and name[3:].isdigit()}


def run_vpn(state, record, events):
    import external
    checks = {}
    archive = state / 'archive.sqlite'
    with peers(state) as (other_config, counters):
        cmd('adb', 'shell', 'appops', 'set', PACKAGE, 'ACTIVATE_VPN', 'allow')

        def exercise(name, existing=False, upload=False, unavailable=False):
            active = tunnels()
            assert bool(active) == existing, (name, active)
            (state / 'phase').write_text(name)
            start = len(events())
            before = counters()
            result = record(name)
            # Only decoding can be pending. Never advance past a failed flow
            # or defer device, peer or receiver assertions to the video worker.
            assert 'error' not in result and 'video_error' not in result, name
            trace = events()[start:]
            assert all(e['phase'] == name for e in trace)
            verify_route(trace, before, counters(), external=existing, upload=upload, unavailable=unavailable)
            assert tunnels() == active, 'Owned VPN leaked or external tunnel changed'
            checks[name] = 'external retained' if existing else 'embedded started and stopped'

        exercise('08-vpn-setup')
        exercise('09-vpn-test')
        cmd('adb', 'emu', 'sms', 'send', SMS_ADDRESS, SMS_BODY)
        exercise('10-vpn-sync', upload=True)
        assert_archive(archive)
        # Add a different category so the existing-VPN run cannot be a no-op.
        stamp = int(time.time() * 1000)
        cmd('adb', 'shell', 'content', 'insert', '--uri', 'content://call_log/calls',
            '--bind', 'number:s:15555550124', '--bind', 'type:i:2', '--bind', 'duration:l:37',
            '--bind', f'date:l:{stamp}', '--bind', 'new:i:0')
        try:
            external.start(other_config)
            assert external.active()
            exercise('11-existing-vpn', existing=True, upload=True)
            assert external.active(), 'External VPN owner stopped'
            exercise('12-existing-vpn-unavailable', existing=True, unavailable=True)
            assert external.active(), 'Unreachable receiver displaced external VPN'
        finally:
            external.stop()
        with closing(sqlite3.connect(archive)) as db:
            rows = [json.loads(row[0]) for row in db.execute('SELECT content FROM records')]
            assert len(rows) == 2 and any(row.get('body') == SMS_BODY for row in rows)
            call, = [row for row in rows if row['category'] == 'calls']
            assert (call['address'], call['timestamp'], call['direction'], call['duration']) == (
                '15555550124', stamp, 'outgoing', 37)
            assert db.execute('SELECT COUNT(*) FROM receipts').fetchone()[0] == 2
        return {'wireguard': checks, 'verified_call_and_sms': True, 'receipts': 2}
