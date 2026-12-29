import unittest

import pilot


class InstrumentationTest(unittest.TestCase):
    def test_only_intended_failure_counts(self):
        text = ('INSTRUMENTATION_STATUS: stack=java.lang.AssertionError: PILOT_SENTINEL\n'
                'INSTRUMENTATION_STATUS_CODE: -2\nFAILURES!!!\nTests run: 1,  Failures: 1\nINSTRUMENTATION_CODE: -1\n')
        with self.assertRaises(AssertionError):
            pilot.check(text.replace('PILOT_SENTINEL', 'unexpected'), True)
        pilot.check(text, True)
        with self.assertRaises(AssertionError):
            pilot.check(text, False)

    def test_one_completed_test_required(self):
        good = 'INSTRUMENTATION_STATUS_CODE: 0\nOK (1 test)\nINSTRUMENTATION_CODE: -1\n'
        pilot.check(good, False)
        for bad in ('', good.replace('1 test', '0 tests'), good + good):
            with self.assertRaises(AssertionError):
                pilot.check(bad, False)
