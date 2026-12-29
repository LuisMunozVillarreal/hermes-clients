from contextlib import nullcontext
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch
from vpn import run_vpn, tunnels, verify_route


class RouteTests(unittest.TestCase):
    @patch('vpn.cmd')
    def test_android_tun_interfaces_exclude_kernel_ipip_device(self, command):
        command.return_value = 'lo wlan0 tunl0\n'
        self.assertEqual(tunnels(), set())
        command.return_value += 'tun0 tun12\n'
        self.assertEqual(tunnels(), {'tun0', 'tun12'})

    def test_requires_selected_peer_traffic_and_exactly_one_upload(self):
        events = [{'path': '/archive', 'status': 200}, {'path': '/batches', 'status': 200}]
        before = (100, 50)
        verify_route(events, before, (700, 50), external=False, upload=True)
        verify_route(events, before, (100, 740), external=True, upload=True)
        verify_route(events[:1], before, (700, 50), external=False, upload=False)
        failed = [{'path': '/archive', 'status': 503}]
        verify_route(failed, before, (100, 740), external=True, upload=False, unavailable=True)
        for trace in [events, failed + events[1:], [], events[:1]]:
            with self.assertRaises(AssertionError):
                verify_route(trace, before, (100, 740), external=True, upload=False, unavailable=True)
        for trace, after, external, upload in [
            (events, before, False, True), (events, (700, 50), True, True),
            (events, (700, 740), True, True), (events, (700, 50), False, False),
            (events[1:], (700, 50), False, True), (events[:1], (700, 50), False, True),
            (events + events[1:], (700, 50), False, True),
            (events + [{'path': '/archive', 'status': 401}], (700, 50), False, True),
        ]:
            with self.subTest(trace=trace, after=after), self.assertRaises(AssertionError):
                verify_route(trace, before, after, external=external, upload=upload)

class VpnRecordingTests(unittest.TestCase):
    def test_pending_video_allows_next_journey_but_known_failure_stops_immediately(self):
        for failure in ('error', 'video_error', 'result_error'):
            trace = []
            names = []

            def record(name):
                names.append(name)
                if len(names) == 1:
                    trace.append({'phase': name, 'path': '/archive', 'status': 200})
                    return {'passed': False}  # Video verification is still pending.
                return {'passed': False, failure: 'failed'}

            with (
                self.subTest(failure=failure),
                TemporaryDirectory() as state,
                patch('vpn.peers', return_value=nullcontext((None, lambda: (len(trace), 0)))),
                patch('vpn.cmd', return_value=''),
            ):
                with self.assertRaisesRegex(AssertionError, '09-vpn-test'):
                    run_vpn(Path(state), record, lambda: trace)
                self.assertEqual(names, ['08-vpn-setup', '09-vpn-test'])
