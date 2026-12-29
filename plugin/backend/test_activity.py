"""Offline tests for the session authority wire, not the legacy sidecar."""

import unittest

from plugin.backend.activity import ActivityService


class Gateway:
    def __init__(self):
        self._authority = None
        self.listeners = []
        self.bindings = {"tip": "root"}
        self.calls = []
        self.live = {"id": "root", "session_key": "root", "status": "working",
                     "title": "Bot Chat", "started_at": 100, "model": "base"}
        self.state: dict = {"session_id": "root", "stored_session_id": "root", "running": True,
                      "revision": 8, "execution_generation": 3, "prompts": [], "open_requests": []}
        self.results: dict = {
            "session.active_list": {"sessions": [self.live]},
            "session.resume": self.state,
            "commands.catalog": {"pairs": []},
            "session.info": {}, "session.stats": {}, "process.list": {"processes": []}, "subagent.list": {"subagents": []},
        }

    async def call(self, method, params):
        self.calls.append((method, params))
        if method == "session.resume":
            if params["session_id"] not in self.bindings:
                raise PermissionError
            self.bindings[params["session_id"]] = self.state["session_id"]
        result = self.results[method]
        if isinstance(result, Exception):
            raise result
        return result


class ActivityTest(unittest.IsolatedAsyncioTestCase):
    def setUp(self):
        self.gateway = Gateway()
        self.service = ActivityService(self.gateway)

    async def current(self):
        return (await self.service.snapshot())["sessions"]["tip"]

    async def test_live_snapshot_uses_runtime_for_reads_and_stored_id_for_clients(self):
        self.gateway.results["session.stats"] = {
            "model": "active", "context_tokens": 17, "context_length": 1000, "total_tokens": 202,
            "compression_count": 0, "active_subagents": 99, "reasoning_tokens": 40,
        }
        self.gateway.results["subagent.list"]["subagents"].append(
            {"subagent_id": "sub", "goal": "check", "status": "running", "child_session_id": "child"})
        self.gateway.results["process.list"]["processes"].append(
            {"session_id": "proc", "command": "make", "status": "running", "output_tail": "private"})
        sessions = (await self.service.snapshot())["sessions"]
        self.assertEqual(set(sessions), {"tip"})
        row = sessions["tip"]
        self.assertTrue(row["running"])
        self.assertEqual(row["model"], "active")
        self.assertEqual((row["contextTokens"], row["contextLimit"], row["tokens"], row["compressions"]),
                         (17, 1000, 202, 0))
        self.assertEqual(row["agents"], [{"id": "sub", "title": "check", "status": "running"}])
        self.assertEqual(row["processes"], [{"id": "proc", "title": "make", "status": "running"}])
        self.assertNotIn("private", repr(row))
        self.assertIsNone(row.get("started"))  # session creation is not a turn start
        for method in ("session.stats", "subagent.list", "process.list"):
            self.assertIn((method, {"session_id": "root"}), self.gateway.calls)

    async def test_unattached_discord_activity_follows_compression_without_binding(self):
        from types import SimpleNamespace
        from unittest.mock import Mock

        segments = Mock(return_value={"root": "new-tip"})
        self.gateway._authority = SimpleNamespace(persistence=SimpleNamespace(
            lineage=SimpleNamespace(current_segments=segments)))
        self.gateway.bindings = {"selected": "another"}
        self.gateway.live.update(source="discord", status="idle")
        self.gateway.results.update({
            "session.info": {"model": "route", "reasoning_effort": "ultra", "reasoning_effort_wire": "max"},
            "subagent.list": {"subagents": [{"subagent_id": "worker", "status": "running"}]},
            "process.list": {"processes": [{"session_id": "job", "status": "running"}]},
        })
        for status, running in (("idle", False), ("working", True), ("waiting", True)):
            self.gateway.live["status"] = status
            sessions = (await self.service.snapshot())["sessions"]
            self.assertEqual(set(sessions), {"new-tip"})
            row = sessions["new-tip"]
            self.assertIs(row["running"], running)
            self.assertEqual((row["model"], row["reasoningEffort"], row["reasoningEffortWire"]),
                             ("route", "ultra", "max"))
            self.assertEqual(row["agents"][0]["id"], "worker")
            self.assertEqual(row["processes"][0]["id"], "job")
        self.assertIsNone(row["requests"])
        self.assertEqual(self.gateway.bindings, {"selected": "another"})
        self.assertNotIn("session.resume", dict(self.gateway.calls))
        for method in ("session.stats", "session.info", "subagent.list", "process.list"):
            self.assertIn((method, {"session_id": "root"}), self.gateway.calls)

    async def test_missing_model_uses_session_info_event_until_reset(self):
        self.gateway.live.update(source="discord", model="")
        self.gateway.results["session.info"] = RuntimeError()
        self.event("session.info", model="current", reasoning_effort="high")
        row = await self.current()
        self.assertEqual((row["model"], row["reasoningEffort"]), ("current", "high"))
        self.event("session.info", model="changed")
        row = await self.current()
        self.assertEqual((row["model"], row["reasoningEffort"]), ("changed", ""))
        self.event("session.replay_gap")
        self.assertFalse((await self.current())["model"])

    async def test_lazy_chat_uses_resolved_info_model_before_stored_model(self):
        self.gateway.results["session.info"] = {"model": "selected", "reasoning_effort": "high"}
        self.gateway.results["session.stats"] = {"model": ""}
        row = await self.current()
        self.assertEqual((row["model"], row["reasoningEffort"]), ("selected", "high"))

    async def test_raw_message_count_is_not_a_visible_message_or_unread_count(self):
        for count in (0, 27, -1, True, None):
            self.gateway.live["message_count"] = count
            self.assertEqual((await self.current()).get("rawMessageCount"),
                             count if type(count) is int and count >= 0 else None)

    async def test_effort_from_session_info_keeps_requested_and_wire_levels_distinct(self):
        self.gateway.results["session.info"] = {"reasoning_effort": "xhigh", "reasoning_effort_wire": "high",
                                                "credential_hint": "private"}
        row = await self.current()
        self.assertEqual(row.get("reasoningEffort"), "xhigh")
        self.assertEqual(row.get("reasoningEffortWire"), "high")
        self.assertIn(("session.info", {"session_id": "root"}), self.gateway.calls)
        self.assertNotIn("private", repr(row))

    async def test_effort_uses_session_event_when_info_read_unavailable(self):
        self.gateway.results["session.info"] = RuntimeError()
        self.event("session.info", model="base", reasoning_effort="ultra", reasoning_effort_wire="max",
                   system_prompt="private")
        row = await self.current()
        self.assertEqual((row["reasoningEffort"], row["reasoningEffortWire"]), ("ultra", "max"))
        self.assertNotIn("private", repr(row))
        self.gateway.results["session.info"] = {"reasoning_effort": "none"}
        row = await self.current()
        self.assertEqual((row["reasoningEffort"], row["reasoningEffortWire"]), ("none", ""))
        self.gateway.results["session.info"] = {}
        self.assertFalse((await self.current())["reasoningEffortWire"])
        for reset in ("session.replay_gap", "gateway.ready"):
            self.event("session.info", reasoning_effort="high")
            self.event(reset)
            self.assertFalse((await self.current())["reasoningEffort"])

    async def test_effort_none_is_explicit_and_missing_or_invalid_is_unknown(self):
        self.gateway.results["session.info"] = {"reasoning_effort": "none", "reasoning_effort_wire": ""}
        self.assertEqual((await self.current())["reasoningEffort"], "none")
        for info in (RuntimeError(), {}, {"reasoning_effort": "private text", "reasoning_effort_wire": 1}):
            self.gateway.results["session.info"] = info
            row = await self.current()
            self.assertFalse(row.get("reasoningEffort"))
            self.assertFalse(row.get("reasoningEffortWire"))

    async def test_unbound_bot_chat_and_unknown_measurements(self):
        self.gateway.bindings.clear()
        self.gateway.results["session.stats"] = {"context_tokens": 0, "compression_count": 0,
                                                 "model": "", "api_calls": 0, "total_tokens": 0}
        for stats in (self.gateway.results["session.stats"], RuntimeError()):
            self.gateway.results["session.stats"] = stats
            row = (await self.service.snapshot())["sessions"]["root"]
            self.assertEqual(row["model"], "base")
            for key in ("tokens", "contextTokens", "cost", "compressions", "contextLimit"):
                self.assertIsNone(row.get(key))
        self.assertNotIn("session.resume", dict(self.gateway.calls))

    async def act(self, action, **fields):
        return await self.service.action({"session": "tip", "action": action, **fields})

    async def test_command_catalogue_and_scoped_cron(self):
        self.gateway.results["commands.catalog"] = {
            "pairs": [["/cron", "Manage schedules"], ["/help", "Help"], ["/quick", "exec: private"]],
            "canon": {"/h": "/help"}, "plugin_commands": {"plugin": "Installed command"},
            "commands": {"/cron": {"slash_exec": True}}, "warning": "private"}
        commands = (await self.service.snapshot())["commands"]
        self.assertEqual({r["name"] for r in commands}, {"/cron", "/help", "/h", "/plugin", "/quick"})
        self.assertNotIn("private", repr(commands))
        self.gateway.results["slash.exec"] = {"type": "exec", "output": "2 jobs"}
        self.assertEqual(await self.act("command", text="/cron list --all"), {"text": "2 jobs"})
        self.assertEqual(self.gateway.calls[-1], ("slash.exec", {"session_id": "root", "command": "/cron list --all"}))
        self.gateway.results["slash.exec"] = PermissionError()
        with self.assertRaises(PermissionError):
            await self.act("command", text="/cron run job")

    async def test_commands_never_submit_or_expose_directives(self):
        for text in ("text", "//help", "/", "/approve always", "/DENY all", "/help\n/stop"):
            with self.assertRaises(ValueError):
                await self.act("command", text=text)
        self.assertEqual(self.gateway.calls, [])
        for kind in ("skill", "send"):
            self.gateway.results["slash.exec"] = {"type": kind, "message": "private"}
            with self.assertRaises(RuntimeError) as refused:
                await self.act("command", text="/plan")
            self.assertNotIn("private", str(refused.exception))
        with self.assertRaises(PermissionError):
            await self.act("command", session="other", text="/status")
        self.assertEqual([m for m, p in self.gateway.calls if m != "session.resume"], ["slash.exec", "slash.exec"])

    async def test_output_redaction(self):
        self.gateway.results["slash.exec"] = {"type": "exec", "output": (
            "ok\nAuthorization: Bearer private\nAPI_KEY=private\nhttps://user:private@example.org/"
            "\n<think>private</think>\n<reasoning>private")}
        result = await self.act("command", text="/status")
        self.assertIn("ok", result["text"])
        self.assertNotIn("private", result["text"])

    async def test_process_output_and_stops_use_fresh_ownership(self):
        self.gateway.results.update({
            "process.list": {"processes": [{"session_id": "p", "status": "running",
                                             "output_tail": "result\nTOKEN=private"}]},
            "process.kill": {"session_id": "p", "status": "killed", "output": "private"},
            "subagent.list": {"subagents": [{"subagent_id": "a"}]},
            "subagent.interrupt": {"subagent_id": "a", "found": True},
        })
        output = await self.act("processOutput", id="p")
        self.assertEqual(output["text"], "result\n[redacted]")
        receipt = await self.act("stopProcess", id="p")
        self.assertNotIn("private", repr(receipt))
        self.assertEqual(self.gateway.calls[-1], ("process.kill", {"session_id": "root", "process_id": "p"}))
        await self.act("stopAgent", id="a")
        self.assertEqual(self.gateway.calls[-1], ("subagent.interrupt", {"session_id": "root", "subagent_id": "a"}))
        self.gateway.results["process.list"]["processes"].clear()
        self.gateway.calls.clear()
        for action in ("stopAgent", "processOutput", "stopProcess"):
            with self.assertRaises(PermissionError):
                await self.act(action, id="p")
        self.assertFalse({"process.kill", "subagent.interrupt"}.intersection(dict(self.gateway.calls)))

    async def test_failed_stops_are_not_success(self):
        self.gateway.results.update({"process.list": {"processes": [{"session_id": "p"}]},
                                     "process.kill": {"session_id": "p", "status": "error", "error": "private"},
                                     "subagent.list": {"subagents": [{"subagent_id": "p"}]},
                                     "subagent.interrupt": {"subagent_id": "p", "found": False}})
        for action in ("stopAgent", "processOutput", "stopProcess"):
            with self.assertRaises(RuntimeError) as refused:
                await self.act(action, id="p")
            self.assertNotIn("private", str(refused.exception))

    async def test_stop_against_current_generation_only(self):
        self.gateway.state["queue_held"] = False
        self.gateway.results["session.interrupt"] = {"ref": {"session_id": "root"}, "execution_generation": 3}
        await self.act("stop")
        self.assertEqual(self.gateway.calls, [
            ("session.resume", {"session_id": "tip", "omit_messages": True}),
            ("session.interrupt", {"session_id": "root", "execution_generation": 3, "hold_queue": True})])
        self.gateway.state["running"] = False
        with self.assertRaises(RuntimeError):
            await self.act("stop")
        self.assertEqual(self.gateway.calls[-1][0], "session.resume")

    async def test_mutations_are_fenced_and_branch_has_a_message_boundary(self):
        requests = set()
        for action, fields, payload in [
            ("branch", {"id": "125"}, {"through_message_id": 125}),
            ("model", {"model": "test-model"}, {"model": "test-model"}),
            ("reasoning", {"level": "high"}, {"effort": "high"}),
            ("compress", {}, {}),
        ]:
            self.gateway.results["session.mutate"] = {"session_id": "root", "operation": action,
                                                      "revision": 9, "branched_session_id": "child"}
            result = await self.act(action, **fields, payload={"untrusted": True}, expected_generation=7)
            method, params = self.gateway.calls[-1]
            self.assertEqual(method, "session.mutate")
            requests.add(params["request_id"])
            self.assertEqual(params, {"session_id": "root", "operation": action, "payload": payload,
                                      "expected_revision": 8, "expected_generation": 3,
                                      "request_id": params["request_id"]})
            self.assertEqual(result.get("session"), "child" if action == "branch" else None)
        self.assertEqual(len(requests), 4)

    async def test_refuse_bad_ids_stale_bindings_missing_fences_and_guarded_model(self):
        for invalid in (None, 1, True, "01", "0", "-1", "1.0", "other"):
            with self.assertRaises(ValueError):
                await self.act("branch", id=invalid)
        with self.assertRaises(ValueError):
            await self.act("session.delete")
        self.assertFalse(self.gateway.calls)
        self.gateway.state["session_id"] = "wrong"
        with self.assertRaises(PermissionError):
            await self.act("stop")
        self.gateway.bindings["tip"] = "root"
        self.gateway.state.update(session_id="root", revision=None)
        with self.assertRaises(RuntimeError):
            await self.act("model", model="new")
        self.gateway.state["revision"] = 8
        self.gateway.results["session.mutate"] = {"operation": "model", "session_id": "root",
                                                  "status": "confirmation_required", "confirm": "private"}
        with self.assertRaises(RuntimeError) as refused:
            await self.act("model", model="new")
        self.assertNotIn("private", str(refused.exception))
        self.assertEqual(sum(m == "session.mutate" for m, _ in self.gateway.calls), 1)

    def pending(self):
        self.gateway.live["status"] = "waiting"
        self.gateway.state["prompts"] = [
            {"kind": "approval", "prompt_id": "approve-me", "execution_generation": 3,
             "choices": ["once", "deny", "always"], "description": "Write files", "command": "make",
             "edit": {"raw": "private"}},
            {"kind": "clarify", "prompt_id": "question", "execution_generation": 3,
             "question": "Which?", "choices": ["A", "B"], "multi_select": True},
            {"kind": "approval", "prompt_id": "old", "execution_generation": 2, "command": "private"},
        ]
        self.gateway.state["open_requests"] = [
            {"id": "ignored", "method": "sudo", "params": {"session_id": "root", "text": "private"}},
            {"id": "batch", "method": "clarify", "params": {"session_id": "root", "questions": [
                {"qid": "q0", "question": "Name?"}, {"qid": "q1", "question": "Age?"}]}},
            {"id": "other", "method": "clarify", "params": {"session_id": "other", "questions": [
                {"qid": "q0", "question": "private"}]}},
        ]

    async def test_restore_waiting_prompts_filter_secrets_and_fence_answers(self):
        self.pending()
        requests = (await self.current())["requests"]
        self.assertEqual([r["id"] for r in requests], ["approve-me", "question", "batch"])
        self.assertNotIn("private", repr(requests))
        self.assertIn("make", requests[0]["text"])
        self.assertEqual(requests[0]["choices"], ["once", "deny"])
        self.assertEqual(requests[1]["questions"], [{"question": "Which?", "choices": ["A", "B"],
                                                     "multi_select": True}])
        self.assertEqual([q["question"] for q in requests[2]["questions"]], ["Name?", "Age?"])
        for action, identifier, method, data, answer in [
            ("approve", "approve-me", "approval.respond", {"decision": "once"}, {"choice": "once"}),
            ("approve", "approve-me", "approval.respond", {"decision": "deny"}, {"choice": "deny"}),
            ("clarify", "question", "clarify.respond", {"answers": ["A, B"]}, {"answer": "A, B"}),
        ]:
            self.gateway.results[method] = {"status": "resolved", "prompt_id": identifier}
            await self.act(action, id=identifier, **data)
            self.assertEqual(self.gateway.calls[-1], (method, {"session_id": "root", "prompt_id": identifier,
                                                              "execution_generation": 3, **answer}))

    async def test_approval_is_never_fifo_and_rechecks_live_session(self):
        self.pending()
        await self.current()
        self.gateway.state["prompts"][0]["prompt_id"] = "replacement"
        for identifier in ("approve-me", "old", "question", "other"):
            with self.assertRaises(PermissionError):
                await self.act("approve", id=identifier, decision="once")
        for decision in ("always", "session", "yes", None):
            with self.assertRaises(ValueError):
                await self.act("approve", id="replacement", decision=decision)
        with self.assertRaises(PermissionError):
            await self.act("clarify", id="other", answers=["A"])
        self.assertFalse({"approval.respond", "clarify.respond", "clarify.lock"}.intersection(dict(self.gateway.calls)))
        self.gateway.results["approval.respond"] = {"status": "already_resolved", "prompt_id": "replacement"}
        with self.assertRaises(RuntimeError):
            await self.act("approve", id="replacement", decision="once")

    async def test_clarify_batch_rejects_invalid_answers_before_locking(self):
        self.pending()
        for answers in (["first"], "text", ["first", 2], ["first", "   "]):
            with self.assertRaises(ValueError):
                await self.act("clarify", id="batch", answers=answers)
        self.assertNotIn("clarify.lock", dict(self.gateway.calls))
        self.gateway.results["clarify.lock"] = {"status": "expired"}
        with self.assertRaises(RuntimeError):
            await self.act("clarify", id="batch", answers=["Amy", "30"])
        self.assertEqual([params for m, params in self.gateway.calls if m == "clarify.lock"], [
            {"request_id": "batch", "question_id": "q0", "answer": "Amy"}])
        self.gateway.state["open_requests"][1]["params"]["answers"] = {"q0": "private"}
        requests = (await self.current())["requests"]
        self.assertNotIn("private", repr(requests))
        self.assertEqual([q["question"] for q in requests[-1]["questions"]], ["Age?"])
        self.gateway.results["clarify.lock"] = {"status": "ok", "remaining": []}
        await self.act("clarify", id="batch", answers=["30"])
        self.assertEqual(self.gateway.calls[-1], ("clarify.lock", {"request_id": "batch", "question_id": "q1",
                                                                  "answer": "30"}))

    def event(self, kind, generation=3, **payload):
        for listener in self.gateway.listeners:
            listener({"method": "event", "params": {"session_id": "root", "type": kind,
                                                    "execution_generation": generation, "payload": payload}})

    async def test_concurrent_tools_cleared_on_completion_and_reconnect(self):
        self.event("message.start", text="private")
        self.event("tool.start", tool_id="x", name="terminal", args={"command": "private"})
        self.event("tool.start", tool_id="y", name="search")
        self.event("reasoning.delta", text="private")
        self.assertEqual((await self.current())["tool"], "search")
        self.event("tool.complete", tool_id="y", result="private")
        self.event("message.complete", generation=2)
        row = await self.current()
        self.assertEqual(row["tool"], "terminal")
        self.assertGreater(row["started"], 100)
        self.assertNotIn("private", repr(row))
        self.event("message.complete")
        self.assertIsNone((await self.current()).get("tool"))
        self.event("tool.start", generation=4, tool_id="z", name="check")
        self.event("gateway.ready")
        self.assertIsNone((await self.current()).get("tool"))

    async def test_recent_outcomes_and_tools_never_include_results(self):
        self.event('message.start')
        self.event('tool.start', tool_id='one', name='terminal', args={'text': 'private'})
        self.event('tool.complete', tool_id='one', result='private')
        self.event('message.complete', outcome='failed', text='private')
        self.gateway.live['status'] = 'idle'
        row = await self.current()
        self.assertEqual(row['outcome'], 'failed')
        self.assertEqual(row['recentTools'], ['terminal'])
        self.assertNotIn('private', repr(row))
        self.event('message.start', generation=4)
        self.assertIsNone((await self.current()).get('outcome'))

    async def test_idle_plugin_question_and_cancellation(self):
        self.pending()
        self.gateway.state["prompts"] = []
        self.gateway.live["status"] = "idle"
        for listener in self.gateway.listeners:
            listener({"method": "clarify", "id": "batch", "params": {"session_id": "root"}})
        self.assertEqual((await self.current())["requests"][0]["id"], "batch")
        self.event("request.cancel", id="batch")
        self.assertEqual((await self.current())["requests"], [])

    async def test_unavailable_projections_are_unknown_not_zero(self):
        self.gateway.results.update({"process.list": PermissionError(), "subagent.list": TimeoutError()})
        self.gateway.live.pop("status")
        row = await self.current()
        for key in ("running", "agents", "processes"):
            self.assertIsNone(row.get(key))

    async def test_visible_command_metadata_without_exposing_a_quick_command_target(self):
        self.gateway.results["commands.catalog"] = {
            "pairs": [["/cron", "Schedules"], ["/mine", "alias → /cron add private"]],
            "sub": {"/cron": ["list", "run"]},
            "commands": {"/visible": {"slash_exec": True}, "/approve": {"slash_exec": True}},
        }
        commands = {c["name"]: c for c in (await self.service.snapshot())["commands"]}
        self.assertIn("/visible", commands)
        self.assertNotIn("/approve", commands)
        self.assertNotIn("private", repr(commands))
        self.assertIn("list", commands["/cron"]["usage"])
        for result in ({"output": "ok"}, {"type": "plugin", "output": "ok"}):
            self.gateway.results["slash.exec"] = result
            self.assertEqual(await self.act("command", text="/mine"), {"text": "ok"})

    async def test_tail_does_not_show_end_of_private_sections(self):
        tails = ["private</think>now public", "private\n-----END OPENSSH PRIVATE KEY-----",
                 "--api-key=private", "X-Api-Key: private", "secret=private"]
        for text in tails:
            self.gateway.results["process.list"] = {"processes": [{"session_id": "proc", "output_tail": text}]}
            self.assertNotIn("private", (await self.act("processOutput", id="proc"))["text"])

    async def test_changed_binding_invalidates_command_and_resource_lookup(self):
        self.gateway.results["slash.exec"] = {"type": "exec", "output": "ok"}
        self.gateway.state["session_id"] = "wrong"
        for action, data in [("command", {"text": "/status"}), ("stopAgent", {"id": "child"})]:
            self.gateway.bindings["tip"] = "root"
            with self.assertRaises(PermissionError):
                await self.act(action, **data)
        self.assertFalse({"slash.exec", "subagent.list"}.intersection(dict(self.gateway.calls)))

    async def test_batch_uses_gateway_question_ids_and_stops_on_ambiguous_outcome(self):
        self.pending()
        original = self.gateway.call
        calls = []

        async def respond(method, params):
            if method == "clarify.lock":
                calls.append(params)
                if len(calls) == 1:
                    return {"status": "ok", "remaining": ["q1"]}
                raise TimeoutError
            return await original(method, params)

        self.gateway.call = respond
        with self.assertRaises(TimeoutError):
            await self.act("clarify", id="batch", answers=["Amy", "30"], question_id="untrusted")
        self.assertEqual(calls, [{"request_id": "batch", "question_id": "q0", "answer": "Amy"},
                                 {"request_id": "batch", "question_id": "q1", "answer": "30"}])

    async def test_waiting_session_without_attach_permission_has_unknown_requests(self):
        self.gateway.live["status"] = "waiting"
        self.gateway.results["session.resume"] = PermissionError()
        row = await self.current()
        self.assertEqual(row["status"], "waiting")
        self.assertIsNone(row.get("requests"))
