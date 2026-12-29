"""Offline tests of the in-process authority and Hermes Clients delivery contract."""

import asyncio
import os
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import AsyncMock, Mock, patch

from plugin.backend.gateway import Gateway


def event(kind, session="root", **payload):
    return {"jsonrpc": "2.0", "method": "event",
            "params": {"type": kind, "session_id": session, "payload": payload}}


class GatewayTests(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.calls, self.events, self.raw = [], [], []
        self.authority = object()
        self.durable = True
        self.connections = []
        self.snapshot = dict(session_id="root", stored_session_id="root", running=False,
                             subscription_id="watch", execution_generation=9)
        self.enterContext(patch("plugin.backend.gateway._connect", self.connect))
        self.gateway = Gateway(self.authority, self.events.append)
        self.gateway.listeners.append(self.raw.append)
        self.addAsyncCleanup(self.gateway.close)

    def connect(self, authority, transport):
        self.assertIs(authority, self.authority)
        connection = SimpleNamespace(transport=transport, close=AsyncMock())
        self.connections.append(connection)

        async def dispatch(frame):
            method, params = frame["method"], frame["params"]
            self.calls.append((method, params))
            if method == "runtime.describe":
                reply = {"result": {"capabilities": ["durable-admission-v1"] if self.durable else []}}
            elif method in ("session.create", "session.resume"):
                reply = {"result": self.snapshot}
            else:
                reply = await self.respond(transport, method, params)
            return {"jsonrpc": "2.0", "id": frame["id"], **reply}

        connection.dispatch = dispatch
        return connection

    async def respond(self, transport, method, params):
        return {"error": {"code": 4001, "data": {"reason": "permission_denied"},
                          "message": "private details"}}

    async def test_resume_compressed_discord_tip_using_authenticated_authority(self):
        await self.gateway.open()
        self.assertEqual(await self.gateway.resume("tip"), "root")
        self.assertEqual(self.gateway.bindings["tip"], "root")
        self.assertEqual(self.calls, [("runtime.describe", {}), ("session.resume", {
            "session_id": "tip", "omit_messages": True})])
        with self.assertRaises(PermissionError) as denied:
            await self.gateway.call("session.info", {"session_id": "root"})
        self.assertNotIn("private", str(denied.exception))

    async def test_no_authority_never_reaches_sessions(self):
        with self.assertRaises(RuntimeError):
            await Gateway(None, self.events.append).resume("discord")
        self.assertEqual(self.connections, [])

    async def test_queue_admits_once_on_logical_owner_and_create_only_when_new(self):
        async def submit(transport, method, params):
            return {"result": {"admission_id": "receipt", "ref": {"session_id": "root"},
                               "status": "queued", "outcome": None}}
        self.respond = submit
        send = self.gateway.send
        receipt = await send("tip", "hello", [], "queue", "request")
        self.assertEqual(receipt, {"session": "tip", "status": "queued"})
        self.assertEqual(self.calls[-1], ("prompt.submit", {
            "session_id": "root", "submission_id": "request", "text": "hello"}))
        self.assertNotIn("session.create", [m for m, _ in self.calls])
        self.assertEqual((await send(None, "new", [], "queue", "new-id"))["session"], "root")
        self.assertEqual(self.calls[-2], ("session.create", {"source": "gui", "request_id": "new-id"}))
        self.assertEqual(self.gateway.bindings["root"], "root")
        before = len(self.calls)
        for session in ("", " ", 0):
            with self.assertRaises(ValueError):
                await send(session, "bad", [], "queue", "id")
        self.assertEqual(len(self.calls), before)

    async def test_busy_corrections_fence_the_observed_turn_and_never_guess(self):
        self.snapshot["running"] = True

        async def correct(transport, method, params):
            return {"result": {"status": status}}
        self.respond = correct
        for mode, method, status in [("steer", "session.steer", "queued"),
                                     ("interrupt", "session.redirect", "redirected")]:
            result = await self.gateway.send("tip", "edit", [], mode, "req")
            self.assertEqual(result["status"], "queued" if mode == "steer" else "accepted")
            self.assertEqual(self.calls[-1], (method, {"session_id": "root", "text": "edit",
                                                     "execution_generation": 9}))
        note = {"type": "audio/webm", "transcript": "edit"}
        await self.gateway.send("tip", "edit", [note], "interrupt", "correction")
        self.assertEqual(self.calls[-1], ("session.redirect", {"session_id": "root", "text": "edit",
                                                              "execution_generation": 9}))
        with self.assertRaises(ValueError):
            await self.gateway.send("tip", "edit", [note, {"type": "text/plain"}], "steer", "mixed")
        status = "rejected"  # live rejection can FOLLOW delivery; only delivered:false is definitive
        with self.assertRaises(TimeoutError):
            await self.gateway.send("tip", "edit", [], "interrupt", "id")
        del self.snapshot["execution_generation"]
        with self.assertRaises(RuntimeError):
            await self.gateway.send("tip", "edit", [], "steer", "id2")
        self.assertNotIn("prompt.submit", [m for m, _ in self.calls])

    async def test_exception_after_submission_is_ambiguous_no_replay(self):
        async def drop(transport, method, params):
            raise RuntimeError("private details")
        self.respond = drop
        with self.assertRaises(TimeoutError) as error:
            await self.gateway.send("tip", "may have arrived", [], "queue", "id")
        self.assertNotIn("private", str(error.exception))
        self.assertEqual(await self.gateway.resume("tip"), "root")
        self.assertEqual([m for m, _ in self.calls].count("prompt.submit"), 1)

    async def test_media_and_document_uploads_use_only_authority_references(self):
        async def upload(transport, method, params):
            if method == "file.attach":
                return {"result": {"attached": True, "ref_text": "@file:staged/report.txt"}}
            if method in ("image.attach_bytes", "media.attach_bytes"):
                mime = "audio/ogg" if method == "media.attach_bytes" else "image/png"
                return {"result": {"attached": True, "path": "/cache/" + params["filename"], "mime": mime}}
            return {"result": {"status": "started", "admission_id": "1", "ref": {"session_id": "root"}}}
        self.respond = upload
        with tempfile.TemporaryDirectory() as directory:
            files = []
            for name, mime in [("v.ogg", "audio/ogg"), ("p.png", "image/png"), ("report.txt", "text/plain")]:
                path = Path(directory) / name
                path.write_bytes(b"abc")
                files.append({"path": str(path), "name": name, "type": mime, "size": 3})
            result = await self.gateway.send("tip", "review", files, "queue", "a")
            self.assertEqual(result["status"], "accepted")
            self.assertNotIn(directory, repr(self.calls))
            self.assertEqual(self.calls[-4:], [
                ("media.attach_bytes", {"session_id": "root", "filename": "v.ogg", "content_base64": "YWJj"}),
                ("image.attach_bytes", {"session_id": "root", "filename": "p.png", "content_base64": "YWJj"}),
                ("file.attach", {"session_id": "root", "name": "report.txt",
                                 "data_url": "data:application/octet-stream;base64,YWJj"}),
                ("prompt.submit", {"session_id": "root", "submission_id": "a",
                                   "text": "review\n@file:staged/report.txt", "attachments": [
                                       {"path": "/cache/v.ogg", "mime": "audio/ogg"},
                                       {"path": "/cache/p.png", "mime": "image/png"}]})])

    async def test_private_frames_only_reach_listeners_and_events_follow_compression(self):
        async def events(transport, method, params):
            for frame in (event("reasoning.delta", text="private"),
                          event("message.delta", text="visible", reasoning="private"),
                          event("approval.request", text="private"),
                          event("message.complete", status="error"),
                          event("session.updated", operation="compress", target_session_id="next"),
                          event("message.complete", text="private")):
                await transport.write_many_if_current_async([frame], lambda: True)
            return {"result": {}}
        self.respond = events
        await self.gateway.resume("tip")
        await self.gateway.call("session.info", {"session_id": "root"})
        self.assertIn("private", repr(self.raw))
        self.assertNotIn("private", repr(self.events))
        self.assertIn({"type": "delta", "text": "visible", "session": "tip"}, self.events)
        self.assertIn({"type": "attention", "session": "tip", "request": True}, self.events)
        self.assertIn({"type": "attention", "session": "tip"}, self.events)
        self.assertIn({"type": "done", "session": "next"}, self.events)
        self.assertEqual(self.gateway.bindings["next"], "root")

    async def test_failed_handshake_detaches_every_connection(self):
        self.durable = False
        for _ in range(2):
            with self.assertRaises(RuntimeError):
                await self.gateway.resume("tip")
        self.assertNotIn("session.resume", [m for m, _ in self.calls])
        self.assertEqual(len(self.connections), 2)
        for connection in self.connections:
            connection.close.assert_awaited_once()
            self.assertTrue(connection.transport.closed)

    async def test_replay_gap_restores_subscription_not_writes(self):
        await self.gateway.resume("tip")
        transport = self.connections[0].transport
        await transport.write_many_if_current_async([event("session.replay_gap")], lambda: True)
        self.assertIn({"type": "reset", "session": "tip"}, self.events)
        async with asyncio.timeout(4):
            while {"type": "reset", "session": None} not in self.events:
                await asyncio.sleep(.01)
        self.assertEqual(self.gateway.bindings, {"tip": "root"})
        self.assertEqual([m for m, _ in self.calls], ["runtime.describe", "session.resume", "session.resume"])
        self.assertEqual(self.calls[-1], ("session.resume", {"session_id": "tip", "omit_messages": True}))
        # A missed delta could have opened a private section.
        await transport.write_many_if_current_async([event("message.delta", text="hidden")], lambda: True)
        self.assertNotIn("hidden", repr(self.events))

    async def test_split_private_delta_is_not_published(self):
        async def private(transport, method, params):
            for chunks in (("<th", "ink>hidden"), ("Bea", "rer ", "hidden"),
                           ("sk-", "hidden"), ("api_", "key=hidden")):
                frames = [event("message.start"), *(event("message.delta", text=text) for text in chunks),
                          event("message.complete")]
                await transport.write_many_if_current_async(frames, lambda: True)
            return {"result": {}}
        self.respond = private
        await self.gateway.resume("tip")
        await self.gateway.call("session.info", {"session_id": "root"})
        self.assertFalse(any(e["type"] == "delta" for e in self.events))

    async def test_no_chat_on_missing_subscription(self):
        del self.snapshot["subscription_id"]
        with self.assertRaises(RuntimeError):
            await self.gateway.send("tip", "wait", [], "queue", "r")
        self.assertEqual([m for m, _ in self.calls], ["runtime.describe", "session.resume"])

    async def test_only_the_matching_admission_is_success(self):
        async def respond(transport, method, params):
            return {"result": {"admission_id": "a", "ref": {"session_id": owner},
                               "status": status, "outcome": outcome}}
        self.respond = respond
        for owner, status, outcome in [("other", "queued", None), ("root", "unknown", None),
                                       ("root", "terminal", "interrupted")]:
            with self.assertRaises(TimeoutError):
                await self.gateway.send("tip", "test", [], "queue", "id")
        owner, status, outcome = "root", "terminal", "completed"
        self.assertEqual((await self.gateway.send("tip", "test", [], "queue", "id"))["status"], "completed")

    async def test_control_can_overtake_read_on_one_connection(self):
        entered, release = asyncio.Event(), asyncio.Event()

        async def pair(transport, method, params):
            if method == "session.stats":
                entered.set()
                await release.wait()
            else:
                release.set()
            return {"result": params}

        self.respond = pair
        async with asyncio.timeout(3):
            first = asyncio.create_task(self.gateway.call("session.stats", {"session_id": "a"}))
            await entered.wait()
            second = await self.gateway.call("session.interrupt", {"session_id": "b"})
            self.assertEqual(((await first)["session_id"], second["session_id"]), ("a", "b"))
        self.assertEqual(len(self.connections), 1)

    async def test_close_detaches_once_and_ignores_late_or_superseded_frames(self):
        await self.gateway.resume("tip")
        connection, = self.connections
        transport = connection.transport
        await transport.write_many_if_current_async([event("message.complete")], lambda: False)
        self.assertTrue(transport.write(event("message.complete")))
        await self.gateway.close()
        await self.gateway.close()
        self.assertFalse(transport.write(event("message.complete")))
        with self.assertRaises(RuntimeError):
            await self.gateway.resume("tip")
        connection.close.assert_awaited_once()
        self.assertEqual(self.gateway.bindings, {})
        self.assertEqual(self.events, [])


class InstalledAuthorityTest(unittest.TestCase):
    @unittest.skipUnless(os.getenv("HERMES_CLIENTS_TEST_HERMES"), "opt-in: set HERMES_CLIENTS_TEST_HERMES to a Hermes checkout")
    def test_isolated_authority(self):
        # A new interpreter, HOME, store and empty environment:
        # no inherited profiles, providers, proxy settings, or production sockets.
        root = Path(os.environ["HERMES_CLIENTS_TEST_HERMES"]).resolve(strict=True)
        with tempfile.TemporaryDirectory() as directory:
            env = {"HOME": directory, "HERMES_HOME": directory, "TMPDIR": directory,
                   "PATH": os.defpath, "HERMES_DISABLE_LAZY_INSTALLS": "1",
                   "PYTHONPATH": os.pathsep.join((str(Path(__file__).resolve().parents[2]), str(root)))}
            result = subprocess.run([sys.executable, "-B", "-c",
                                     "from plugin.backend.test_gateway import asyncio, _smoke; asyncio.run(_smoke())"],
                                    cwd=directory, env=env, capture_output=True, text=True, timeout=45)
            self.assertEqual(result.returncode, 0, result.stderr[-3500:])


async def _smoke():
    import json
    import wave

    network = []

    def fixture_only(event, args):
        if event == "socket.bind" and args[1] == ("::1", 0):
            # urllib3 checks IPv6 support on import. Refuse the probe, too.
            raise OSError("IPv6 disabled in test")
        if event in ("socket.bind", "socket.connect", "socket.getaddrinfo"):
            network.append(event)
            raise AssertionError("No network in the authority fixture")

    home = Path(os.environ["HERMES_HOME"])
    if home != Path.cwd() or home != Path.home() or home != Path(tempfile.gettempdir()) or any(home.iterdir()):
        raise RuntimeError("The smoke test requires a fresh private temporary home")
    sys.addaudithook(fixture_only)
    from gateway import session_finite
    from gateway.session_authority import initialize_session_authority
    from plugin.backend.activity import ActivityService
    from persistence.core.identity import SessionId
    from persistence.conversation.lineage import CompressionChild
    from persistence.conversation.messages import NewMessage
    from tests.gateway.test_authority_cold_route_recovery import _Runner, _source
    from tests.fixtures.storage_seed import seed_messages

    class Runner(_Runner):
        def _adapter_for_source(self, source):
            return self.adapters.get(source.platform)

    runner = Runner(home)
    owner = await initialize_session_authority(runner, profile_id=str(home), instance_id="fixture")
    source = _source("discord")
    root = owner.register(source).session_id
    route = runner.session_store._generate_session_key(source)
    db = owner.persistence
    seed_messages(db, root, {"role": "user", "content": "first"}, {"role": "assistant", "content": "ok"})
    db.lineage.publish_compression_child(root, CompressionChild(session_id=SessionId("tip"), source="discord"),
        [NewMessage.from_live({"role": "user", "content": "summary"})], require_compression_lease=False)
    assert runner.session_store.advance_compression_session(route, root, "tip") is not None
    db.routing.record_session_peer("tip", source="discord", user_id=source.user_id, session_key=route,
        chat_id=source.chat_id, chat_type=source.chat_type, origin_json=json.dumps(source.to_dict()))

    executions, attachments = [], []
    entered, release = asyncio.Event(), asyncio.Event()
    agent = Mock(steer=Mock(return_value=True), redirect=Mock(return_value=True))

    async def turn(authority, ref, row):
        authority.adopt_agent(ref.session_id, row["generation"], agent)
        if ref.session_id == root:
            entered.set()
            await release.wait()
        else:
            attachments.append(row["payload"].get("attachments_v1"))
        executions.append((ref.session_id, row["payload"]["text"]))
        authority.publish_execution(ref.session_id, row["generation"], "message.delta", {"text": "answer"})
        return "answer"
    patch.object(session_finite, "execute_finite_admission", turn).start()
    events = []
    done = asyncio.Event()
    def collect(frame):
        events.append(frame)
        if frame["type"] == "done":
            done.set()
    client = Gateway(owner, collect)
    activity = ActivityService(client)
    try:
        try:
            await client.send("absent", "never fork", [], "queue", "missing")
        except PermissionError:
            pass
        else:
            raise AssertionError("Missing session must not create a new one")
        assert set(owner.sessions) == {root} and not executions
        try:
            await client.call("session.resume", {"session_id": "tip", "profile": "other"})
        except PermissionError:
            pass
        else:
            raise AssertionError("The client cannot change profiles")
        assert await client.resume("tip") == root
        from tui_gateway import server
        await asyncio.to_thread(server._broadcast_global_event, "sessions.changed", {})
        assert {"type": "refresh", "session": None} in events, events
        result = await client.send("tip", "continue", [], "queue", "submission-test")
        assert result == {"session": "tip", "status": "queued"}, result
        await asyncio.wait_for(entered.wait(), 8)
        assert len(owner.sessions[root].subscribers) == 1
        live = (await activity.snapshot())["sessions"]["tip"]
        assert live["running"] is True, live
        assert (await client.send("tip", "adjust", [], "steer", "adjust"))["status"] == "queued"
        assert (await client.send("tip", "change", [], "interrupt", "change"))["status"] == "accepted"
        agent.steer.assert_called_once_with("adjust")
        agent.redirect.assert_called_once_with("change")
        release.set()
        await asyncio.wait_for(done.wait(), 8)
        assert executions == [(root, "continue")], executions
        assert {"type": "delta", "session": "tip", "text": "answer"} in events, events
        assert (await activity.snapshot())["sessions"]["tip"]["outcome"] == "completed"
        assert owner.register(source).session_id == root
        assert "tip" not in owner.sessions
        done.clear()
        clip = home / "voice.wav"
        with wave.open(str(clip), "wb") as audio:
            audio.setparams((1, 2, 16000, 0, "NONE", ""))
            audio.writeframes(bytes(3200))
        image = home / "image.gif"
        # Single black pixel, no external fixture or image renderer needed.
        image.write_bytes(bytes.fromhex("47494638376101000100800000000000ffffff"
                                       "2c00000000010001000002024401003b"))
        document = home / "report.txt"
        document.write_bytes(b"notes")
        files = [{"path": str(path), "name": path.name, "type": mime, "size": path.stat().st_size}
                 for path, mime in [(clip, "audio/wav"), (image, "image/gif"), (document, "text/plain")]]
        new = await client.send(None, "voice", files, "queue", "new-request")
        await asyncio.wait_for(done.wait(), 8)
        assert executions[1][0] == new["session"] != root
        assert executions[1][1].startswith("voice\n@file:")
        assert attachments[0]["media_types"] == ["audio/wav", "image/gif"]
    finally:
        release.set()
        await client.close()
    assert not owner.events and not any(s.subscribers for s in owner.sessions.values())
    assert not server._live_transports
    assert not network, network
