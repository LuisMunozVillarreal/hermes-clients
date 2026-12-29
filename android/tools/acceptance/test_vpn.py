import unittest
from unittest.mock import patch
from vpn import tunnels, verify_route


class RouteTests(unittest.TestCase):
    @patch('vpn.cmd')
    def test_android_tun_interfaces_exclude_kernel_ipip_device(self, command):
        command.return_value = 'lo wlan0 tunl0\n'
        self.assertEqual(tunnels(), set())
        command.return_value += 'tun0 tun12\n'
        self.assertEqual(tunnels(), {'tun0', 'tun12'})

    def test_requires_selected_peer_traffic_and_exactly_one_upload(self):
        events = [{'path': '/archive', 'status': 200, 'device_get': True},
                  {'path': '/batches', 'status': 200, 'posted_records': 1}]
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
