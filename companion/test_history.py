"""History against a disposable Hermes authority, without a server or credentials."""

import asyncio
import os
import sys
import tempfile
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import AsyncMock, Mock, patch

from companion.history import History


RECOVERY = (
    "[System: Your previous response contained only internal reasoning and never produced a "
    "visible answer or tool call. Do not keep thinking. Produce your final answer as plain text "
    "now (or make the tool call you were planning).]"
)


@unittest.skipUnless(os.getenv("HERMES_CLIENTS_TEST_HERMES"), "set HERMES_CLIENTS_TEST_HERMES to a Hermes checkout")
class HistoryTests(unittest.IsolatedAsyncioTestCase):
    @classmethod
    def setUpClass(cls):
        root = str(Path(os.environ["HERMES_CLIENTS_TEST_HERMES"]).resolve(strict=True))
        home = cls.enterClassContext(tempfile.TemporaryDirectory())
        cls.enterClassContext(patch.dict(os.environ, {
            "HOME": home, "HERMES_HOME": home, "TMPDIR": home, "PATH": os.defpath,
            "HERMES_DISABLE_LAZY_INSTALLS": "1",
        }, clear=True))
        cls.enterClassContext(patch.object(sys, "path", [root, *sys.path]))

    def setUp(self):
        from gateway.session_authority import SessionAuthority
        from persistence_assembly import open_persistence, profile_scope
        from tests.fixtures.storage_seed import seed_session

        self.directory = Path(self.enterContext(tempfile.TemporaryDirectory(dir=Path.home())))
        self.store = self.enterContext(open_persistence(profile_scope(home=self.directory)))
        self.authority = SessionAuthority(
            None, profile_id=str(self.directory), instance_id="fixture", persistence=self.store,
            epoch=self.store.runtime.begin_epoch(instance_id="fixture"),
        )
        seed_session(self.store, "a", "discord", title="A", thread_id="101", chat_type="thread")
        self.history_api = self.client()

    def client(self):
        history = History(self.authority, self.directory / "hermes-clients")
        self.addAsyncCleanup(history.close)
        return history

    def append(self, role, content, session="a", **fields):
        from persistence.conversation.messages import NewMessage

        return str(self.store.messages.append(session, NewMessage(role, content, **fields)))

    def rotate(self, root, tip):
        from persistence.conversation.lineage import CompressionChild
        from persistence.conversation.messages import NewMessage

        self.store.lineage.publish_compression_child(
            root, CompressionChild(tip, "discord"),
            [NewMessage("user", "[CONTEXT COMPACTION] private summary", compressed_summary=True)],
            require_compression_lease=False,
        )

    async def test_coordinator_rehydrates_after_repeated_gui_compaction(self):
        from persistence.conversation.lineage import CompressionChild
        from persistence.conversation.messages import NewMessage
        from tests.fixtures.storage_seed import seed_session
        from .server import Workspace

        from persistence.core.identity import SessionId
        session = 'desktop-root'
        seed_session(self.store, session, 'gui')
        gateway = AsyncMock()
        gateway.send.return_value = {'session':session, 'status':'accepted'}
        space = Workspace(self.directory, gateway, AsyncMock(), self.history_api, AsyncMock())
        self.addCleanup(space.db.close)
        self.addAsyncCleanup(space.coordinator.close)
        board = space.coordinator._board = Mock()
        board.list_tasks.return_value = [dict(task_id='t_fixture', title='Compare options',
                                               status='triage', worker='', text='Choose a format', updates=[])]
        space.coordinator.consolidate = AsyncMock(return_value='')
        for index in range(3):
            text = 'Choose PDF because it prints well' if not index else 'Regarding message 1, why?'
            await space.coordinator.view(dict(action='message', topic=1, text=text))
            prompt = gateway.send.await_args.args[1]
            self.assertIn('Choose PDF because it prints well', prompt)
            self.assertIn('t_fixture', prompt)
            self.append('user', prompt, session)
            self.append('assistant', f'Reply {index}', session)
            tip = f'desktop-{index}'
            self.store.lineage.publish_compression_child(
                session, CompressionChild(SessionId(tip), 'gui'),
                [NewMessage('user', '[CONTEXT COMPACTION] private summary', compressed_summary=True)],
                require_compression_lease=False)
            session = tip
            view = await space.coordinator.view()
            self.assertEqual(view['messages'][-1]['text'], f'Reply {index}')
            self.assertEqual(view['messages'][-1]['topic'], 1)
            self.assertEqual(len(view['messages']), 2 * (index + 1))

    async def test_discord_threads_group_rotations_not_titles_and_exclude_internal_rows(self):
        from tests.fixtures.storage_seed import seed_session

        self.append("user", "Old")
        await self.history_api.meta("a", {"closed": True})
        self.rotate("a", "compressed")
        seed_session(self.store, "reset", "discord", session_key="agent:main:discord:thread:88:101")
        seed_session(self.store, "latest", "discord", origin={"platform": "discord", "thread_id": "101",
                     "chat_name": "Guild / #channel / Same"})
        self.append("assistant", "New", "latest")
        seed_session(self.store, "different", "discord", chat_type="thread", chat_id="102",
                     origin={"chat_name": "Guild / #channel / Same"}, archived=True)
        seed_session(self.store, "native", "gui", title="Same")
        seed_session(self.store, "local", "local", model_config={"_delegate_from": "a"})
        seed_session(self.store, "channel", "discord", chat_type="group", chat_id="101")
        seed_session(self.store, "worker", "discord", thread_id="101", model_config={"_delegate_from": "a"})
        for source in ("cron", "subagent", "curator", "telegram", "api_server", "local", "discord"):
            seed_session(self.store, source, source)
        rows = (await self.history_api.sessions())["sessions"]
        self.assertCountEqual([s["id"] for s in rows], ["latest", "different", "native"])
        for alias in ("a", "compressed", "reset", "latest"):
            item, = (await self.history_api.sessions(session=alias))["sessions"]
            self.assertEqual((item["id"], item["threadId"], item["title"]), ("latest", "101", "Same"))
            self.assertTrue(item["closed"])
        await self.history_api.meta("reset", {"closed": False})
        self.assertFalse((await self.history_api.sessions(session="a"))["sessions"][0]["closed"])
        await self.history_api.meta("different", {"closed": False})
        self.assertTrue((await self.history_api.sessions(session="different"))["sessions"][0]["closed"])
        with self.assertRaises(ValueError):
            await self.history_api.history("worker")

    async def test_thread_pages_search_receipts_and_bookmarks_cross_resets(self):
        from tests.fixtures.storage_seed import seed_session

        start = self.append("user", "Question")
        first = self.append("assistant", "Earlier answer")
        self.rotate("a", "compressed")
        self.append("user", "Continue", "compressed")
        seed_session(self.store, "new", "discord", thread_id="101")
        self.append("assistant", "Later answer", "new")
        last = self.append("user", "Thanks", "new")
        seed_session(self.store, "other", "discord", thread_id="102")
        latest = await self.history_api.history("a")
        self.assertEqual(latest["session"], "new")
        self.assertTrue(latest["before"])
        with self.assertRaises(ValueError):
            await self.history_api.history("other", latest["before"])
        earlier = await self.history_api.history("new", latest["before"])
        self.assertEqual([m["text"] for m in earlier["messages"]], ["Question", "Earlier answer", "Continue"])
        self.assertIsNone(earlier["before"])
        pages = [page async for page in self.history_api._pages("a", limit=1)]
        self.assertEqual(len(pages), 5)
        for page, following in zip(pages, pages[1:]):
            resumed = await anext(self.history_api._pages("compressed", page["before"], limit=1))
            self.assertEqual(resumed, following)
        await self.history_api.meta("new", {"readId": start, "bookmark": {"id": first, "on": True}})
        result = await self.history_api.sessions("Earlier", "message", "compressed")
        self.assertEqual(result["matches"], [{"session": "new", "text": "Earlier answer", "id": first}])
        item, = result["sessions"]
        self.assertEqual(item["bookmarks"], [first])
        self.assertEqual((item["unread"], item["firstUnreadId"], item["lastId"]), (2, first, last))

    async def test_discord_title_and_parent_lookup_follow_grouped_thread(self):
        from tests.fixtures.storage_seed import seed_session

        seed_session(self.store, "first", "discord", thread_id="111", origin={
            "parent_chat_id": "88", "chat_name": "Server / #general / Hermes",
            "auto_thread_initial_name": "Hermes", "auto_thread_created": True,
        }, title="Save the report")
        seed_session(self.store, "second", "discord", thread_id="111", origin={
            "chat_name": "Server / #general / Hermes",
        })
        seed_session(self.store, "separate", "discord", thread_id="112", origin={
            "chat_name": "Server / #general / Design / notes",
        })
        seed_session(self.store, "third", "discord", thread_id="113", title="Updated title", origin={
            "chat_name": "Server / #general / Voice input", "auto_thread_initial_name": "Voice input",
            "auto_thread_created": True,
        })
        lookup = AsyncMock(return_value={"111": True, "112": False})
        with patch.object(self.history_api._discord, "statuses", lookup), patch.object(
                self.history_api._discord, "names", {}, create=True) as names:
            rows = {s["threadId"]: s for s in (await self.history_api.sessions())["sessions"]}
            self.assertEqual(rows["111"]["title"], "Save the report")
            self.assertEqual(rows["112"]["title"], "Design / notes")
            self.assertEqual(rows["113"]["title"], "Updated title")
            self.assertEqual(lookup.await_args_list[-1].args[0]["111"], "88")
            names["111"] = "Report / January"
            match, = (await self.history_api.sessions("january", "title"))["sessions"]
            self.assertEqual(match["title"], "Report / January")
            await self.history_api.meta("first", {"title": "My title"})
            item, = (await self.history_api.sessions(session="second"))["sessions"]
            self.assertEqual(item["title"], "My title")
            await self.history_api.meta("first", {"title": ""})
            names["111"] = "Hermes"
            item, = (await self.history_api.sessions(session="second"))["sessions"]
            self.assertEqual(item["title"], "Save the report")

    async def test_discord_status_is_independent_of_closed_and_missing_is_unknown(self):
        from gateway.config import Platform
        from tests.fixtures.storage_seed import seed_session

        seed_session(self.store, "active", "discord", thread_id="102", archived=True)
        seed_session(self.store, "unknown", "discord", thread_id="103")
        seed_session(self.store, "desktop", "desktop")
        guild = SimpleNamespace(id=1, active_threads=AsyncMock(return_value=[
            SimpleNamespace(id=102, parent_id=88, archived=False),
            SimpleNamespace(id=103, parent_id=99, archived=False),
        ]))

        async def archived(*, limit):
            yield SimpleNamespace(id=101, parent_id=88, archived=True)

        channel = SimpleNamespace(id=88, guild=guild, name="work", archived_threads=archived)
        adapter = Mock()
        adapter._get_allowed_channels.return_value = {"88"}
        adapter._get_ignored_channels.return_value = set()
        adapter._client.get_channel.return_value = channel
        self.authority.runner = SimpleNamespace(adapters={Platform.DISCORD: adapter})
        rows = {s["id"]: s for s in (await self.history_api.sessions())["sessions"]}
        self.assertIs(rows["a"].get("discordArchived"), True)
        self.assertFalse(rows["a"]["closed"])
        self.assertIs(rows["active"].get("discordArchived"), False)
        self.assertTrue(rows["active"]["closed"])
        self.assertNotIn("discordArchived", rows["unknown"])
        self.assertNotIn("discordArchived", rows["desktop"])

    async def test_filter_state_on_refresh_never_infers_closure_or_discord_status(self):
        self.store.sessions.end("a", "idle")
        statuses = AsyncMock(side_effect=[{"101": True}, {"101": False}, {}, {}])

        async def refresh():
            item, = (await self.history_api.sessions())["sessions"]
            return item

        with patch.object(self.history_api._discord, "statuses", statuses):
            idle = await refresh()
            self.assertIs(idle["discordArchived"], True)
            self.assertIs(idle["closed"], False)
            self.assertIsNone(idle["snooze"])

            await self.history_api.meta("a", {"closed": True, "snooze": 3000000000})
            manual = await refresh()
            self.assertIs(manual["discordArchived"], False)
            self.assertIs(manual["closed"], True)
            self.assertEqual(manual["snooze"], 3000000000)

            self.store.sessions.set_archived("a", True)
            await self.history_api.meta("a", {"closed": False, "snooze": None})
            archived = await refresh()
            self.assertNotIn("discordArchived", archived)
            self.assertIs(archived["closed"], True)
            self.assertIsNone(archived["snooze"])

            self.store.sessions.set_archived("a", False)
            reopened = await refresh()
            self.assertNotIn("discordArchived", reopened)
            self.assertIs(reopened["closed"], False)

    async def test_discord_pages_once_per_cache_window(self):
        from gateway.config import Platform
        try:
            from discord import TextChannel
        except ImportError:
            self.skipTest("Discord adapter not installed")

        stamp = "2026-01-01T00:00:00+00:00"
        thread = {"id": "101", "parent_id": "88", "owner_id": "10", "name": "private name",
                  "type": 11, "message_count": 1, "member_count": 1,
                  "thread_metadata": {"archived": True, "auto_archive_duration": 60,
                                      "archive_timestamp": stamp}}
        pages = AsyncMock(side_effect=[
            {"threads": [dict(thread, id="666")], "has_more": True},
            {"threads": [thread], "has_more": False},
        ])
        state = SimpleNamespace(http=SimpleNamespace(get_public_archived_threads=pages))
        guild = SimpleNamespace(id=1, _state=state, active_threads=AsyncMock(return_value=[]))
        channel = SimpleNamespace(id=88, guild=guild, name="work")
        channel.archived_threads = TextChannel.archived_threads.__get__(channel)
        adapter = Mock()
        adapter._get_allowed_channels.return_value = {"88", "99", "../invalid"}
        adapter._get_ignored_channels.return_value = {"99"}
        adapter._client.get_channel.return_value = channel
        self.authority.runner = SimpleNamespace(adapters={Platform.DISCORD: adapter})
        status = self.history_api._discord.statuses
        self.assertEqual(await status({"101"}), {"101": True})
        self.assertEqual(await status({"101", "666"}), {"101": True})
        self.assertEqual(pages.await_count, 2)
        pages.assert_awaited_with(88, before=stamp, limit=100)
        guild.active_threads.assert_awaited_once()
        self.assertEqual({call.args for call in adapter._client.get_channel.call_args_list}, {(88,)})

    async def test_discord_partial_failure_is_cached_and_retried(self):
        from gateway.config import Platform

        async def archived(*, limit):
            self.assertLessEqual(limit, 1000)
            yield SimpleNamespace(id=101, parent_id=88, archived=True)
            raise TimeoutError("untrusted response")

        guild = SimpleNamespace(id=1, active_threads=AsyncMock(return_value=[]))
        channel = SimpleNamespace(id=88, guild=guild, name="work", archived_threads=archived)
        adapter = Mock()
        adapter._get_allowed_channels.return_value = set()
        adapter._discord_free_response_channels.return_value = {"88"}
        adapter.config.home_channel = None
        adapter._get_ignored_channels.return_value = set()
        adapter._client.get_channel.return_value = channel
        self.authority.runner = SimpleNamespace(adapters={Platform.DISCORD: adapter})
        status = self.history_api._discord.statuses
        with patch("companion.discord_archive.monotonic", return_value=0) as clock:
            reads = await asyncio.gather(status({"101", "102"}), status({"101"}))
            self.assertEqual(reads, [{"101": True}] * 2)
            guild.active_threads.assert_awaited_once()
            clock.return_value = 120
            guild.active_threads.return_value = [SimpleNamespace(id=101, parent_id=88, archived=False)]
            self.assertEqual(await status({"101"}), {"101": False})
            adapter._get_ignored_channels.return_value = {"88"}
            self.assertEqual(await status({"101"}), {})

    async def test_legacy_closed_state_and_marks_survive_grouping(self):
        from tests.fixtures.storage_seed import seed_session

        first = self.append("user", "Start")
        await self.history_api.meta("a", {"bookmark": {"id": first, "on": True}})
        seed_session(self.store, "new", "discord", thread_id="101")
        with self.history_api._db:
            self.history_api._db.execute("INSERT INTO metadata VALUES (?, ?)", ("new", '{"closed": true, "folder": "Work"}'))
        item, = (await self.history_api.sessions())["sessions"]
        self.assertTrue(item["closed"])
        self.assertEqual(item["bookmarks"], [first])
        await self.history_api.meta("new", {"closed": False, "folder": ""})
        updated, = (await self.client().sessions())["sessions"]
        self.assertFalse(updated["closed"])
        self.assertEqual(updated["folder"], "")
        self.assertEqual(updated["bookmarks"], [first])

    async def test_unpinned_closed_chats_exclude_hidden_and_child_sessions(self):
        from tests.fixtures.storage_seed import seed_session

        seed_session(self.store, "closed", "cli", archived=True)
        seed_session(self.store, "hidden", "cli", hidden=True, archived=True)
        seed_session(self.store, "child", "cli", parent_session_id="a", archived=True)
        sessions = {s["id"]: s for s in (await self.history_api.sessions())["sessions"]}
        self.assertEqual(set(sessions), {"a", "closed"})
        self.assertTrue(sessions["closed"]["closed"])
        self.assertFalse(sessions["closed"]["writable"])

    async def test_every_session_including_pins_beyond_the_first_window(self):
        from tests.fixtures.storage_seed import seed_session

        self.store.sessions.set_pinned("a", True)
        self.store.sessions.end("a", "done")
        self.append("user", "Early notes", seed_session(self.store, "early", "cli", pinned=True))

        def seed_older_sessions():
            for i in range(401):
                seed_session(self.store, str(i), "cli")

        await asyncio.to_thread(seed_older_sessions)
        seed_session(self.store, "archived", "cli", pinned=True, archived=True)
        seed_session(self.store, "hidden", "cli", hidden=True)
        seed_session(self.store, "worker", "cli", model_config={"_delegate_from": "a"})
        for source in ("kanban", "tool", "oneshot"):
            seed_session(self.store, source, source)
        fresh = History(self.authority, self.directory / "fresh")
        self.addAsyncCleanup(fresh.close)
        sessions = (await fresh.sessions())["sessions"]
        self.assertFalse(any(s["unread"] for s in sessions))
        self.assertCountEqual([s["id"] for s in sessions], ["a", "early", "archived", *map(str, range(401))])
        by_id = {s["id"]: s for s in sessions}
        self.assertTrue(by_id["a"]["writable"])
        self.assertFalse(by_id["a"]["closed"])
        self.assertTrue(by_id["early"]["pinned"])
        self.assertEqual(by_id["early"]["title"], "Early notes")
        self.assertFalse(by_id["archived"]["writable"])
        self.assertTrue(by_id["archived"]["closed"])

    async def test_recovery_notices_do_not_become_chat_or_advance_the_tail(self):
        from persistence.conversation.messages import NewMessage

        quote = self.append("user", RECOVERY + " Why did this appear?")
        self.store.messages.append_batch("a", [NewMessage("user", RECOVERY) for _ in range(110)])
        answer = self.append("assistant", "Done")
        notice = self.append("user", [{"type": "text", "text": RECOVERY}])
        page = await self.history_api.history("a")
        self.assertEqual([m["id"] for m in page["messages"]], [answer])
        self.assertTrue(page["before"])
        self.store.messages.append_batch("a", [NewMessage("user", RECOVERY) for _ in range(100)])
        older = await self.history_api.history("a", page["before"])
        self.assertEqual([m["id"] for m in older["messages"]], [quote])
        self.assertIsNone(older["before"])
        result = await self.history_api.sessions("internal reasoning", "message")
        self.assertEqual([m["id"] for m in result["matches"]], [quote])
        item, = result["sessions"]
        self.assertEqual((item["lastId"], item["unread"]), (answer, 1))
        with self.assertRaises(ValueError):
            await self.history_api.meta("a", {"readId": notice})
        await self.history_api.meta("a", {"unread": False})
        self.assertEqual((await self.history_api.sessions())["sessions"][0]["readId"], answer)

    async def test_wrapped_recovery_notices_are_not_messages_or_previews(self):
        from tests.fixtures.storage_seed import seed_session

        from session_rules.turns import MAX_ITERATIONS_SUMMARY_REQUEST

        seed_session(self.store, "wrapped", "gui")
        self.append("user", "[Speaker] " + RECOVERY, "wrapped")
        self.append("user", "```\n" + RECOVERY + "\n```", "wrapped")
        self.append("user", MAX_ITERATIONS_SUMMARY_REQUEST, "wrapped")
        for text in ("[System] " + RECOVERY, "<system-reminder>\n" + RECOVERY + "\n</system-reminder>",
                     RECOVERY.replace(" only ", "\nonly "), "> " + RECOVERY, "[System: " + RECOVERY + "]"):
            self.append("user", text, "wrapped")
        self.append("user", "Real question", "wrapped")
        page = await self.history_api.history("wrapped")
        self.assertEqual([m["text"] for m in page["messages"]], ["Real question"])
        item, = (await self.history_api.sessions(session="wrapped"))["sessions"]
        self.assertEqual(item["title"], "Real question")
        self.assertFalse((await self.history_api.sessions("internal reasoning"))["matches"])

    async def test_literal_recovery_message_sent_by_a_platform_user_is_kept(self):
        from persistence.conversation.messages import NewMessage

        self.store.messages.append_batch('a', [NewMessage('user', RECOVERY, platform_message_id='1234')])
        page = await self.history_api.history('a')
        self.assertEqual([m['text'] for m in page['messages']], [RECOVERY])

    async def test_recovery_preview_checks_the_full_message_before_hiding_it(self):
        from tests.fixtures.storage_seed import seed_session

        self.append("user", RECOVERY, seed_session(self.store, "notice", "cli"))
        self.append("user", RECOVERY + " Was this you?", seed_session(self.store, "quote", "cli"))
        self.append("user", [{"type": "text", "text": RECOVERY}], seed_session(self.store, "parts", "cli"))
        items = {s["id"]: s for s in (await self.history_api.sessions())["sessions"]}
        self.assertEqual(items["notice"]["title"], "notice")
        self.assertEqual(items["parts"]["title"], "parts")
        self.assertTrue(items["quote"]["title"].startswith("[System: Your previous response"))
        found = await self.history_api.sessions("Your previous response")
        self.assertEqual([s["id"] for s in found["sessions"]], ["quote"])
        self.append("user", "Actual question", "notice")
        refreshed, = (await self.history_api.sessions(session="notice"))["sessions"]
        self.assertEqual(refreshed["title"], "Actual question")

    async def test_discord_acknowledgement_follows_its_admission_across_compression(self):
        from tests.fixtures.storage_seed import settle_claim

        self.rotate("a", "tip")
        epoch = self.authority.epoch
        payload = {"text": "Hello", "native_text_v1": {
            "source": {"platform": "discord", "thread_id": "101"}, "event": {"message_id": "42"},
        }}
        self.store.admissions.admit(epoch=epoch, session_id="a", principal_id="messaging:fixture",
                                    request_id="42", payload=payload)
        claim = self.store.admissions.claim(epoch=epoch, session_id="a")
        self.append("user", "Hello", "tip", platform_message_id="43")
        self.append("user", "Hello", "tip", platform_message_id="42")
        self.append("assistant", "A reply", "tip", platform_message_id="42")

        async def acknowledgements():
            page = await self.history_api.history("tip")
            return [m.get("acknowledgement") for m in page["messages"]]

        self.assertEqual(await acknowledgements(), [None, "processing", None])
        settle_claim(self.store, claim, "failed")
        self.assertEqual(await acknowledgements(), [None, "failed", None])
        item, = (await self.history_api.sessions())["sessions"]
        self.assertEqual(item["reactions"], {})

    async def test_viewer_acknowledgement_uses_the_admission_id_not_the_text_or_client_id(self):
        from gateway.platforms.event import MessageEvent
        from gateway.response_filters import persisted_user_metadata_for_event
        from gateway.session_display import submission_turn_scope
        from tests.fixtures.storage_seed import seed_session, settle_claim

        seed_session(self.store, "desktop", "gui")
        epoch = self.authority.epoch
        admission, _ = self.store.admissions.admit(
            epoch=epoch, session_id="desktop", principal_id="viewer", request_id="client-id",
            payload={"text": "Same"},
        )
        self.assertEqual((await self.history_api.history("desktop"))["messages"], [])
        event = MessageEvent(text="Same", message_id=admission.admission_id)
        with submission_turn_scope(event.message_id, admission.request_id):
            metadata = persisted_user_metadata_for_event(event)
        self.append("user", event.text, "desktop", platform_message_id=event.message_id, display_metadata=metadata)
        self.append("user", event.text, "desktop", platform_message_id=admission.request_id)
        self.append("user", event.text, "desktop", platform_message_id=event.message_id,
                    display_metadata={"submission_id": "different"})
        self.append("user", event.text, "a", platform_message_id=event.message_id, display_metadata=metadata)

        async def check(status):
            page = await self.history_api.history("desktop")
            self.assertEqual([m.get("acknowledgement") for m in page["messages"]], [status, None, None])
            self.assertNotIn(admission.admission_id, str(page))
            self.assertNotIn(admission.request_id, str(page))

        await check("queued")
        claim = self.store.admissions.claim(epoch=epoch, session_id="desktop")
        await check("processing")
        settle_claim(self.store, claim, "completed")
        await check("completed")
        self.assertNotIn("acknowledgement", (await self.history_api.history("a"))["messages"][0])

    async def test_only_unambiguous_user_admissions_have_acknowledgements(self):
        from tests.fixtures.storage_seed import settle_claim

        epoch = self.authority.epoch
        for request, principal, event_id, extra in (
            ("11", "messaging:first", "11", {}),
            ("11", "messaging:other", "11", {}),
            ("12", "messaging:first", "99", {}),
            ("13", "messaging:first", "13", {"automation": {}}),
            ("14", "viewer", "14", {}),
        ):
            self.store.admissions.admit(
                epoch=epoch, session_id="a", principal_id=principal, request_id=request,
                payload={"text": "Same", "native_text_v1": {"event": {"message_id": event_id}, **extra}},
            )
            settle_claim(self.store, self.store.admissions.claim(epoch=epoch, session_id="a"))
        for platform_id in ("11", "12", "13", "14", None):
            self.append("user", "Same", platform_message_id=platform_id)
        self.append("assistant", "Done")
        self.assertFalse(any("acknowledgement" in m for m in (await self.history_api.history("a"))["messages"]))

    async def test_viewer_on_discord_without_submission_stamp_needs_an_explicit_outcome(self):
        from tests.fixtures.storage_seed import settle_claim

        epoch = self.authority.epoch
        for outcome in ("completed", "interrupted", "rejected", "unknown"):
            self.store.admissions.admit(epoch=epoch, session_id="a", principal_id="viewer",
                                        request_id=outcome, payload={"text": "Same"})
            claim = self.store.admissions.claim(epoch=epoch, session_id="a")
            self.append("user", "Same", platform_message_id=claim.admission_id)
            if outcome == "unknown":
                self.store.admissions.mark_unknown(epoch=epoch, admission_id=claim.admission_id,
                                                   generation=claim.generation)
            else:
                settle_claim(self.store, claim, outcome)
        messages = (await self.history_api.history("a"))["messages"]
        self.assertEqual([m.get("acknowledgement") for m in messages], ["completed", None, None, None])

    async def test_gateway_voice_uses_admitted_bytes_not_text(self):
        import hashlib
        import wave
        from companion.media import Media
        from tests.fixtures.storage_seed import settle_claim

        root = self.directory / "native-inputs"
        path = self.directory / "private.wav"
        with wave.open(str(path), "wb") as wav:
            wav.setparams((1, 2, 16000, 0, "NONE", "not compressed"))
            wav.writeframes(bytes(3200))
        data = path.read_bytes()
        digest = hashlib.sha256(data).hexdigest()
        retained = root / digest / path.name
        retained.parent.mkdir(parents=True)
        path.rename(retained)
        ref = {"path": str(retained), "sha256": digest, "size": len(data)}
        payload = {"text": "", "native_text_v1": {"message_type": "voice", "media": [ref],
                   "source": {"user_name": "speaker"},
                   "event": {"message_id": "42", "media_types": ["audio/wav"]}}}
        epoch = self.store.runtime.begin_epoch(instance_id="voice")
        self.store.admissions.admit(epoch=epoch, session_id="a", principal_id="messaging:fixture",
                                    request_id="42", payload=payload)
        settle_claim(self.store, self.store.admissions.claim(epoch=epoch, session_id="a"), "completed")
        self.append("user", '"hello"\n[User sent audio: /private/wrong.wav]\n\n[speaker] (The user sent a message with no text content)', platform_message_id="42")
        self.append("user", f"[User sent audio: {retained}]", platform_message_id="43")
        media = Media(self.directory / "hermes-clients")
        with patch("gateway.session_ingress_media.native_inputs_store", return_value=root):
            page = await self.history_api.history("a")
            self.assertNotIn("/private", str(page))
            self.assertNotIn(str(root), str(page))
            real, spoof = await media.decorate("a", page["messages"])
            self.assertEqual(real.get("acknowledgement"), "completed")
            self.assertNotIn("acknowledgement", spoof)
            self.assertFalse(spoof.get("files"))
            self.assertTrue(real.get("files"))
            self.assertEqual(real["text"], '"hello"')
            clip, = real["files"]
            self.assertEqual(clip["type"], "audio/wav")
            self.assertEqual(Path((await media.get(clip["id"]))["path"]).read_bytes(), data)
            self.assertEqual((await self.history_api.history("a"))["messages"], page["messages"])
            self.assertFalse((await self.history_api.sessions("wrong.wav"))["matches"])

    async def test_only_valid_tool_names_survive_paging(self):
        calls = ({"function": {"name": "read_file", "arguments": "private"}, "id": "private"},
                 {"function": {"name": "/private"}}, {"name": "lookup", "arguments": "private"})
        first = self.append("assistant", None, tool_calls=calls)
        self.append("tool", "private")
        self.append("assistant", "private", tool_calls=calls, display_kind="hidden")
        last = self.append("assistant", "Checking", tool_calls=calls)
        pages = [page async for page in self.history_api._pages("a", limit=1)]
        messages = [m for page in pages for m in page["messages"]]
        self.assertEqual([m["id"] for m in messages], [last, first])
        self.assertEqual([m["text"] for m in messages], ["Checking", ""])
        self.assertEqual([m["toolCalls"] for m in messages], [["read_file", "lookup"]] * 2)
        self.assertNotIn("private", str(messages))
        await self.history_api.meta("a", {"readId": first})

    async def test_history_follows_opaque_cursors_through_non_chat_pages(self):
        from persistence.conversation.messages import NewMessage
        from tests.fixtures.storage_seed import seed_session

        question = self.append("user", [
            {"type": "text", "text": "Question"},
            {"type": "input_audio", "data": "private"},
            {"type": "reasoning", "text": "private"},
        ], timestamp=3)
        self.rotate("a", "tip")
        self.store.messages.append_batch("tip", [NewMessage("tool", "private") for _ in range(200)])
        self.append("user", "private", "tip", display_kind="hidden")
        self.append("system", "private", "tip")
        answer = self.append("assistant", "<think>private</think>Answer", "tip", timestamp=9,
                             reasoning_content="private", display_kind="final")
        self.append("assistant", "private", "tip", tool_calls=({"id": "call"},))
        page = await self.history_api.history("a")
        self.assertEqual(page["session"], "tip")
        self.assertEqual(page["messages"], [{"id": answer, "role": "assistant", "text": "Answer", "time": 9}])
        self.assertTrue(page["before"])
        self.append("user", "new", "tip")
        older = await self.history_api.history("tip", page["before"])
        self.assertEqual(older["messages"], [
            {"id": question, "role": "user", "text": "Question\n[Audio]", "time": 3},
        ])
        self.assertIsNone(older["before"])
        seed_session(self.store, "other", "cli")
        self.append("user", "other", "other")
        with self.assertRaises(ValueError):
            await self.history_api.history("other", page["before"])
        with self.assertRaises(ValueError):
            await self.history_api.history("a", "bogus")
        with self.assertRaises(ValueError):
            await self.history_api.history("missing")

    async def test_message_toggles_are_atomic_idempotent_and_scoped(self):
        from tests.fixtures.storage_seed import seed_session

        mid = self.append("user", "A")
        tool = self.append("tool", "internal")
        hidden = self.append("assistant", "hidden", display_kind="hidden")
        foreign = self.append("user", "B", seed_session(self.store, "b", "cli"))
        self.rotate("a", "tip")
        other = self.client()
        bookmark = {"id": mid, "on": True}
        like = {**bookmark, "emoji": "👍"}
        await other.meta("tip", {"bookmark": bookmark, "reaction": like})
        await self.history_api.meta("a", {"bookmark": bookmark, "reaction": like})
        await other.meta("tip", {"reaction": {**like, "emoji": "❤"}})
        (session,) = (await self.history_api.sessions(session="a"))["sessions"]
        self.assertEqual(session["bookmarks"], [mid])
        self.assertEqual(session["reactions"], {mid: ["👍", "❤"]})
        for invalid in [tool, hidden, foreign, "9999999999999999999", "../7", True]:
            with self.assertRaises(ValueError):
                await self.history_api.meta("a", {"title": "No", "bookmark": {**bookmark, "id": invalid}})
        await self.history_api.meta(
            "a", {"bookmark": {**bookmark, "on": False}, "reaction": {**like, "on": False}}
        )
        (session,) = (await other.sessions(session="tip"))["sessions"]
        self.assertEqual(session["title"], "A")
        self.assertEqual(session["bookmarks"], [])
        self.assertEqual(session["reactions"], {mid: ["❤"]})

    async def test_metadata_persists_by_lineage_including_explicit_false(self):
        self.store.sessions.set_pinned("a", True)
        await self.history_api.meta(
            "a",
            {
                "pinned": False,
                "title": "Private label",
                "folder": "Chats",
                "closed": True,
                "snooze": 3000000000,
            },
        )
        self.rotate("a", "rotated")
        other = self.client()
        result = await other.sessions("private", "title")
        (session,) = result["sessions"]
        self.assertEqual(session["id"], "rotated")
        self.assertEqual(session["folder"], "Chats")
        self.assertEqual(session["snooze"], 3000000000)
        self.assertTrue(session["closed"])
        self.assertFalse(session["pinned"])
        await other.meta("rotated", {"closed": False, "snooze": None, "folder": ""})
        (reopened,) = (await self.history_api.sessions())["sessions"]
        self.assertFalse(reopened["closed"])
        self.assertIsNone(reopened["snooze"])
        self.assertEqual(reopened["folder"], "")
        self.assertEqual(reopened["title"], "Private label")
        self.assertEqual(self.store.sessions.get("a").title, "A")
        await other.meta("rotated", {"title": ""})
        self.assertEqual((await self.history_api.sessions())["sessions"][0]["title"], "A")

    async def test_search_scopes_and_earlier_message_links(self):
        from persistence.conversation.messages import NewMessage
        from tests.fixtures.storage_seed import seed_session

        first = self.append("user", "Straße?")
        await asyncio.to_thread(self.store.messages.append_batch, "a", [NewMessage("tool", "Straße") for _ in range(500)])
        self.append("assistant", "Answer")
        seed_session(self.store, "root", "discord", title="Straße tips", thread_id="102")
        self.rotate("root", "tip")
        answer = self.append("user", "Answer", "tip")
        seed_session(self.store, "unrelated", "cli", title="Other")
        self.append("assistant", "None", "unrelated", reasoning="Straße")
        title = await self.history_api.sessions("strasse", "title")
        self.assertEqual([s["id"] for s in title["sessions"]], ["tip"])
        self.assertEqual(title["matches"], [])
        both = await self.history_api.sessions("STRASSE")
        self.assertCountEqual([s["id"] for s in both["sessions"]], ["a", "tip"])
        self.assertEqual(both["matches"], [{"session": "a", "id": first, "text": "Straße?"}])
        body = await self.history_api.sessions("strasse", "message")
        self.assertEqual([s["id"] for s in body["sessions"]], ["a"])
        scoped = await self.history_api.sessions("answer", "message", "root")
        self.assertEqual(scoped["matches"], [{"session": "tip", "id": answer, "text": "Answer"}])

    async def test_shared_unread_counts_only_visible_rows_since_marker(self):
        start = self.append("user", "start")
        await self.history_api.meta("a", {"readId": start, "unread": False})
        self.append("assistant", "Checking", tool_calls=({"name": "lookup"},))
        first = self.append("assistant", "answer")
        self.append("assistant", "Checking", tool_calls=({"name": "lookup"},))
        self.append("system", "ignore")
        self.append("assistant", "private", display_kind="hidden")
        last = self.append("user", "continue")
        self.append("tool", "internal")
        other = self.client()
        (session,) = (await other.sessions())["sessions"]
        self.assertEqual((session["unread"], session["lastId"], session["readId"]), (1, last, start))
        self.assertEqual(session["firstUnreadId"], first)
        with patch.object(other, "_since_marker", wraps=other._since_marker) as read:
            await other.sessions()
            read.assert_not_awaited()
        await other.meta("a", {"unread": False})
        (session,) = (await self.history_api.sessions())["sessions"]
        self.assertEqual((session["unread"], session["readId"]), (0, last))
        await self.history_api.meta("a", {"unread": True})
        manual = (await other.sessions())["sessions"][0]
        self.assertEqual(manual["unread"], 1)
        self.assertIsNone(manual["firstUnreadId"])
        self.assertNotEqual(manual["readId"], manual["lastId"], "workspace must be able to clear this marker")
        await self.history_api.meta("a", {"readId": last})
        self.assertEqual((await other.sessions())["sessions"][0]["unread"], 0)
        await other.meta("a", {"readId": start})  # late read receipt from a stale window
        self.assertEqual((await self.history_api.sessions())["sessions"][0]["readId"], last)

    async def test_does_not_leak_secrets_in_title_message_or_search(self):
        self.store.sessions.set_title("a", "Bearer fixture-key")
        self.append("assistant", "Bearer opaque-fixture-token\ntoken=private-fixture-key\npassword='long fixture phrase'")
        result = await self.history_api.sessions("fixture")
        self.assertEqual(result, {"sessions": [], "matches": []})
        self.assertNotIn("fixture", str(await self.history_api.history("a")))
        await self.history_api.meta("a", {"title": "<think>private</think>Notes"})
        (session,) = (await self.history_api.sessions())["sessions"]
        self.assertEqual(session["title"], "Notes")

    async def test_rejects_invalid_requests(self):
        with self.assertRaises(ValueError):
            await self.history_api.history("../other")
        with self.assertRaises(ValueError):
            await self.history_api.sessions(scope="tools")
        for invalid_patch in (
            {"closed": "false"},
            {"folder": 1},
            {"snooze": float("nan")},
            {"writable": True},
            {"reaction": {"emoji": "x", "id": "1", "on": 1}},
        ):
            with self.assertRaises(ValueError):
                await self.history_api.meta("a", invalid_patch)

    async def test_carried_tail_rebinds_only_exact_timestamped_message_marks(self):
        from persistence.conversation.messages import ConversationRequest, NewMessage

        self.append("user", "Older", timestamp=121)
        old = self.append("assistant", "Answer", timestamp=123.125)
        await self.history_api.meta("a", {
            "readId": old,
            "bookmark": {"id": old, "on": True},
            "reaction": {"id": old, "on": True, "emoji": "👍"},
        })
        (before,) = (await self.history_api.sessions())["sessions"]
        self.assertEqual(before["readId"], old)
        tail = self.store.messages.read_conversation("a", ConversationRequest(include_row_ids=True))[-1]
        summary = NewMessage("user", "[CONTEXT COMPACTION] private summary", compressed_summary=True)
        compacted = self.store.messages.compact(
            "a", [summary, NewMessage.from_live(tail.as_openai_message())], carried_tail_count=1,
        )
        new = str(compacted.rows[-1].id)
        self.assertNotEqual(new, old)
        (carried,) = (await self.history_api.sessions())["sessions"]
        self.assertEqual(carried["readId"], new)
        self.append("assistant", "Answer", timestamp=130)
        other = self.client()
        page = await other.history("a")
        self.assertEqual([m["text"] for m in page["messages"]], ["Older", "Answer", "Answer"])
        (after,) = (await other.sessions())["sessions"]
        self.assertEqual((after["readId"], after["unread"]), (new, 1))
        self.assertEqual(after["bookmarks"], [new])
        self.assertEqual(after["reactions"], {new: ["👍"]})
        self.assertNotIn("_anchors", after)
        await other.meta("a", {"bookmark": {"id": new, "on": False}})
        self.assertEqual((await self.history_api.sessions())["sessions"][0]["bookmarks"], [])
