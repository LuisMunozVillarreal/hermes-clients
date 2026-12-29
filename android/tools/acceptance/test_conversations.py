"""Exercise the same TLS fixture and peer readback used by installed-APK acceptance."""
import json
from pathlib import Path
import tempfile
import unittest
import urllib.error

import run


class ConversationTests(unittest.TestCase):
    def test_bootstrap_records_native_states_before_archive_setup(self):
        flow = (Path(__file__).parent / 'flows/01-bootstrap.yaml').read_text()
        for step in ('startRecording: 01-sync-bootstrap', 'New conversation', 'Plan lunch', 'Hermes processing',
                     'takeScreenshot: native-processing', 'Activity', 'Needs attention', 'When for lunch',
                     'takeScreenshot: native-clarification', 'Noon', 'Submit answers', 'Open thread',
                     'Lunch at noon', 'Hermes completed', 'takeScreenshot: native-reply',
                     'Calls & SMS', 'shared/save-receiver.yaml'):
            self.assertIn(step, flow)
            flow = flow.split(step, 1)[1]

    def test_only_answer_and_visible_tail_receipt_clear_peer_unread(self):

        with tempfile.TemporaryDirectory() as directory, run.conversation_server(Path(directory), port=0) as peer:
            self.assertEqual(peer('/sessions')['sessions'], [])
            send = dict(session=None, text='Plan lunch', requestId='first', files=[], mode='queue')
            sid = peer('/send', send)['session']
            work = peer('/activity')['sessions'][sid]
            self.assertTrue(work['running'])
            request, = work['requests']
            self.assertEqual(request['kind'], 'clarify')
            action = dict(session=sid, action='clarify', id=request['id'], answers=['Wrong'])
            with self.assertRaises(urllib.error.HTTPError):
                peer('/action', action)
            initial, = peer('/history?session=' + sid)['messages']
            self.assertEqual(initial.get('acknowledgement'), 'processing')
            peer('/action', dict(action, answers=['Noon']))
            self.assertEqual(peer('/activity')['sessions'][sid]['requests'], [])
            prompt, reply = peer('/history?session=' + sid)['messages']
            self.assertEqual(prompt['id'], initial['id'])
            self.assertEqual(prompt.get('acknowledgement'), 'completed')
            self.assertNotIn('acknowledgement', reply)
            self.assertEqual(reply['text'], 'Lunch at noon')
            self.assertEqual(peer('/sessions')['sessions'][0]['unread'], 1)
            with self.assertRaises(AssertionError):
                run.assert_peer_read(peer)
            with self.assertRaises(urllib.error.HTTPError):
                peer('/meta', dict(session=sid, patch={'readId': prompt['id']}))
            peer('/meta', dict(session=sid, patch={'readId': reply['id']}))
            run.assert_peer_read(peer)
