import json
from pathlib import Path
import sys
from types import SimpleNamespace
import unittest
from unittest.mock import AsyncMock, patch


class IntentTest(unittest.IsolatedAsyncioTestCase):
    def setUp(self):
        self.llm = AsyncMock()
        self.enterContext(patch.dict(sys.modules, {
            'agent.auxiliary_client': SimpleNamespace(async_call_llm=self.llm),
        }))
        self.topics: dict[int, dict] = {1: dict(title='Keyboard', status='triage', text='Shortcuts')}

    async def route(self, text, answer):
        from .coordinator_intent import interpret
        content = answer if isinstance(answer, str) else json.dumps(answer)
        self.llm.return_value = SimpleNamespace(choices=[SimpleNamespace(
            message=SimpleNamespace(content=content))])
        return await interpret(text, self.topics)

    async def test_capture_defaults_to_dormant(self):
        result = await self.route('Put font sizing on the backlog',
                                  dict(action='create', text='font sizing'))
        self.assertEqual(result, dict(action='create', text='font sizing', run=False))
        self.llm.assert_awaited_once()

    async def test_routing_uses_bounded_live_records(self):
        self.topics[1].update(history=['secret'], text='x' * 50000,
                              _pending=[dict(title='Keys', status='running', text='Now active')])
        reply = dict(action='message', topic=1)
        self.assertEqual(await self.route('How are shortcuts going?', reply), reply)
        payload = json.loads(self.llm.call_args.kwargs['messages'][1]['content'])
        self.assertEqual(payload['topics'][0]['status'], 'running')
        self.assertNotIn('secret', str(payload))
        self.topics = {i: dict(title='X' * 5000, status='done', text='y' * 5000)
                       for i in range(1, 501)}
        reply = dict(action='message', topic=None)
        self.assertEqual(await self.route('What is left?', reply), reply)
        self.assertLess(len(self.llm.call_args.kwargs['messages'][1]['content']), 24000)

    async def test_start_only_known_dormant_topics(self):
        start = dict(action='start', topic=1)
        for status in ('triage', 'todo'):
            self.topics[1]['status'] = status
            self.assertEqual(await self.route('Get going on Keyboard', start), start)
        for status in ('ready', 'running', 'blocked', 'done', 'unknown'):
            self.topics[1]['_pending'] = [dict(title='Keyboard', status=status)]
            self.assertEqual((await self.route('Begin Keyboard', start))['action'], 'clarify')
        for topic in (None, True, '1', 1.0, 2):
            for action in ('message', 'start'):
                if topic is None and action == 'message':
                    continue
                result = await self.route('Begin Keyboard', dict(action=action, topic=topic))
                self.assertEqual(result['action'], 'clarify')

    async def test_reject_unsafe_or_invented_creations(self):
        create = dict(action='create', text='font sizing', run=True)
        text = 'Begin work now on font sizing'
        self.assertEqual(await self.route(text, create), create)
        for answer in (dict(create, run='false'), dict(create, text='deploy now'),
                       dict(create, text=' '), dict(create, topic=1),
                       dict(create, text='Keyboard'), dict(action='delete'),
                       dict(action='clarify', text=''), [], None):
            result = await self.route(text + ' alongside Keyboard', answer)
            self.assertEqual(result['action'], 'clarify')
            self.assertTrue(result['text'])
        question = dict(action='clarify', text='Which keyboard?')
        self.assertEqual(await self.route('Begin that one', question), question)

    async def test_no_commands_from_discussion_even_on_misclassification(self):
        for text in ('Start Keyboard?', 'What if we start Keyboard', 'If we start Keyboard tomorrow',
                     'Should we start Keyboard', "Don't start Keyboard", 'Suppose we start Keyboard'):
            for answer in (dict(action='start', topic=1), dict(action='create', text='start Keyboard')):
                result = await self.route(text, answer)
                self.assertNotIn(result['action'], ('create', 'start'))

    async def test_unavailable_or_invalid_output_cannot_act(self):
        for error in (None, TimeoutError(), RuntimeError('secret'), ImportError()):
            self.llm.side_effect = error
            result = await self.route('Begin Keyboard', 'not JSON')
            self.assertEqual(result['action'], 'clarify')
            self.assertNotIn('secret', result['text'])

    async def test_do_not_truncate_away_constraints_or_act_on_incomplete_inventory(self):
        start = dict(action='start', topic=1)
        result = await self.route('Begin Keyboard' + ' ' * 50000 + 'only if approved', start)
        self.assertEqual(result['action'], 'clarify')
        self.llm.assert_not_awaited()
        self.topics = {i: dict(title='X', status='todo') for i in range(1, 100)}
        result = await self.route('Begin X', dict(action='start', topic=99))
        self.assertEqual(result['action'], 'clarify')

    def test_desktop_skill(self):
        path = Path(__file__).resolve().parents[1] / 'plugin/skills/coordinator-mode/SKILL.md'
        skill = path.read_text(encoding='utf-8')
        self.assertTrue(skill.startswith('---\nname: coordinator-mode\n'))
        self.assertNotIn('discord', skill.lower())
        self.assertIn('hermes-clients:coordinator-mode', skill)
        self.assertIn('compaction', skill.lower())
        self.assertIn('worker', skill.lower())
