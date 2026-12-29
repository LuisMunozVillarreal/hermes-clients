"""Offline Discord metadata tests. Never create a client or log in."""

import asyncio
import sys
import unittest
from types import SimpleNamespace as NS
from unittest.mock import AsyncMock, Mock, patch

from plugin.backend.discord_archive import DiscordArchive

try:
    from discord import ForumChannel, TextChannel
    CHANNEL_TYPES = (TextChannel, ForumChannel)
except ImportError:
    CHANNEL_TYPES = ()


def thread(key, parent, archived=True, name="Topic"):
    return NS(id=key, parent_id=parent, archived=archived, name=name)


class DiscordArchiveTests(unittest.IsolatedAsyncioTestCase):
    def setUp(self):
        self.enterContext(patch.dict(sys.modules, {"gateway.config": NS(Platform=NS(DISCORD="discord"))}))
        self.guild = NS(id=1, active_threads=AsyncMock(return_value=[]))
        self.channels = {}
        self.adapter = Mock()
        self.adapter._client.get_channel.side_effect = self.channels.get
        self.adapter._get_allowed_channels.return_value = set()
        self.adapter._get_ignored_channels.return_value = set()
        self.adapter._discord_free_response_channels.return_value = {"88"}
        self.adapter.config.home_channel = None
        self.archive = DiscordArchive(NS(runner=NS(adapters={"discord": self.adapter})))

    def channel(self, key, *items):
        async def archived(*, limit):
            for item in items:
                if isinstance(item, Exception):
                    raise item
                yield item

        self.channels[key] = NS(id=key, name=f"work{key}", guild=self.guild,
                                archived_threads=Mock(side_effect=archived))

    async def test_all_readable_parents_even_when_history_lacks_parent_ids(self):
        self.channel(88)
        self.channel(89, thread(101, 89), thread(999, 89))
        self.channel(90, thread(102, 90))
        self.channel(91)
        self.channel(92)
        self.channel(93)
        self.guild.channels = [*self.channels.values(), NS(id=94, name='voice')]
        self.guild.me = object()
        self.channels[91].permissions_for = Mock(return_value=NS(view_channel=True, read_message_history=False))
        self.adapter._get_ignored_channels.return_value = {'#work92', '93'}
        known = {'101': None, '102': None}
        self.assertEqual(await self.archive.statuses(known), {'101': True, '102': True})
        for key in (91, 92, 93):
            self.channels[key].archived_threads.assert_not_called()
        self.adapter._get_allowed_channels.return_value = {'88'}
        self.assertEqual(await self.archive.statuses(known), {})
        self.channels[89].archived_threads.assert_called_once()

    async def test_restart_includes_historical_and_cached_parents(self):
        self.channel(88, thread(101, 88))
        self.channel(89, thread(102, 89, name="Old"), thread(999, 89))
        self.channel(90)
        self.channels[103] = thread(103, 90, False, "New")
        self.guild.active_threads.return_value = [self.channels[103]]
        known = {"101": None, "102": "89", "103": None}
        self.assertEqual(await self.archive.statuses(known), {"101": True, "102": True, "103": False})
        self.assertEqual(self.archive.names, {"101": "Topic", "102": "Old", "103": "New"})
        self.guild.active_threads.assert_awaited_once()

    async def test_legacy_private_archive_without_parent_is_checked_against_scope(self):
        self.channel(88, thread(101, 88))
        self.adapter._client.fetch_channel = AsyncMock(side_effect=[
            thread(102, 88, True, 'Private notes'), thread(103, 99, True, 'Not allowed')])
        known = {"101":"88", "102":None, "103":None}
        self.assertEqual(await self.archive.statuses(known), {"101":True, "102":True})
        self.assertEqual(self.archive.names["102"], "Private notes")
        self.assertNotIn("103", self.archive.names)
        await self.archive.statuses(known)
        self.assertEqual(self.adapter._client.fetch_channel.await_count, 2)

    async def test_failed_source_does_not_hide_later_parents_or_trigger_retry_storm(self):
        self.adapter._get_allowed_channels.return_value = {"88", "89"}
        self.guild.active_threads.side_effect = TimeoutError()
        self.channel(88, thread(101, 88), TimeoutError())
        self.channel(89, thread(102, 89))
        known = {"101", "102", "103"}
        reads = await asyncio.gather(*(self.archive.statuses(known) for _ in range(6)))
        self.assertEqual(reads, [{"101": True, "102": True}] * 6)
        self.guild.active_threads.assert_awaited_once()
        self.channels[88].archived_threads.assert_called_once()
        self.channels[89].archived_threads.assert_called_once()

    async def test_hints_never_expand_explicit_scope_and_names_clear_on_disconnect(self):
        self.channel(88, thread(101, 88), thread(102, 88, name="ignored"), thread(103, 88))
        self.channel(89, thread(104, 89))
        self.adapter._get_allowed_channels.return_value = {"88"}
        self.adapter._get_ignored_channels.return_value = {"#ignored", "103"}
        known = {"101": "88", "102": "88", "103": "88", "104": "89"}
        self.assertEqual(await self.archive.statuses(known), {"101": True})
        self.assertEqual(self.archive.names, {"101": "Topic"})
        self.channels[89].archived_threads.assert_not_called()
        self.adapter._client.is_ready.return_value = False
        self.assertEqual(await self.archive.statuses(known), {})
        self.assertEqual(self.archive.names, {})

    async def test_ignore_parent_by_name_even_with_wildcard(self):
        self.channel(88, thread(101, 88))
        self.adapter._get_allowed_channels.return_value = {"*"}
        self.adapter._get_ignored_channels.return_value = {"#work88"}
        self.assertEqual(await self.archive.statuses({"101": "88"}), {})
        self.channels[88].archived_threads.assert_not_called()

    @unittest.skipUnless(CHANNEL_TYPES, "Discord adapter not installed")
    async def test_real_discord_iterator_continues_after_thousandth_thread(self):
        def raw(key):
            return {"id": str(key), "parent_id": "88", "owner_id": "1", "type": 11,
                    "name": "Older", "message_count": 1, "member_count": 1,
                    "thread_metadata": {"archived": True, "auto_archive_duration": 60,
                                        "archive_timestamp": f"2026-01-01T00:00:00.{key:06d}+00:00"}}

        for cls in CHANNEL_TYPES:
            with self.subTest(cls=cls):
                pages = AsyncMock(side_effect=[
                    {"threads": [raw(i) for i in range(start, start - 100, -1)], "has_more": True}
                    for start in range(1101, 101, -100)
                ] + [{"threads": [raw(101)], "has_more": False}])
                self.guild._state = NS(http=NS(get_public_archived_threads=pages))
                self.channel(88)
                channel = self.channels[88]
                channel.archived_threads = cls.archived_threads.__get__(channel)
                archive = DiscordArchive(self.archive._authority)
                self.assertEqual(await archive.statuses({"101"}), {"101": True})
                self.assertEqual(archive.names, {"101": "Older"})
                self.assertEqual(pages.await_count, 11)
                pages.assert_awaited_with(88, before=raw(102)["thread_metadata"]["archive_timestamp"], limit=100)

    async def test_slow_scan_continues_after_response_deadline(self):
        release = asyncio.Event()
        finished = asyncio.Event()

        async def slow(*, limit):
            yield thread(101, 88)
            await release.wait()
            finished.set()
            yield thread(102, 88, name="Later")

        self.channel(88)
        self.channels[88].archived_threads = Mock(side_effect=slow)
        known = {"101", "102"}
        with patch("plugin.backend.discord_archive._WAIT_SECONDS", 0.01):
            self.assertEqual(await self.archive.statuses(known), {"101": True})
            self.assertEqual(await self.archive.statuses(known), {"101": True})
            release.set()
            await asyncio.wait_for(finished.wait(), 1)
            self.assertEqual(await self.archive.statuses(known), {"101": True, "102": True})
            self.assertEqual(self.archive.names["102"], "Later")
            self.channels[88].archived_threads.assert_called_once()

    async def test_refresh_does_not_collapse_the_chat_list_while_paging(self):
        self.channel(88, thread(101, 88), thread(102, 88))
        known = {"101", "102"}
        self.assertEqual(await self.archive.statuses(known), {"101": True, "102": True})
        release = asyncio.Event()

        async def slow(*, limit):
            yield thread(101, 88)
            await release.wait()

        self.channels[88].archived_threads = slow
        self.archive._expires = 0
        with patch("plugin.backend.discord_archive._WAIT_SECONDS", 0.01):
            self.assertEqual(await self.archive.statuses(known), {"101": True, "102": True})
            release.set()
            assert self.archive._scan is not None
            await asyncio.wait_for(self.archive._scan, 1)
            self.assertEqual(await self.archive.statuses(known), {"101": True})

    async def test_frozen_policy_and_shutdown_during_rate_limit_wait(self):
        self.adapter._get_allowed_channels.return_value = frozenset()
        cancelled = asyncio.Event()

        async def slow(*, limit):
            yield thread(101, 89)
            try:
                await asyncio.Event().wait()
            finally:
                cancelled.set()

        self.channel(89)
        self.channels[89].archived_threads = slow
        with patch("plugin.backend.discord_archive._WAIT_SECONDS", 0.01):
            self.assertEqual(await self.archive.statuses({"101": "89", "102": None}), {"101": True})
            await self.archive.close()
            self.assertTrue(cancelled.is_set())