"""Bridge's scoped adapter for the Hermes session-authority WebSocket."""

import asyncio
import re
import time
from uuid import uuid4


# Never forward entire events/results. Even visible process tails and command
# output can contain credentials. Drop suspect lines rather than guessing where
# a quoted secret ends. Do not include the gateway's debug/error fields.
_PRIVATE = re.compile(
    r"(?i)\b(?:bearer|basic)\s+\S|://[^/\s@]+@|(?:token|api[-_]?key|password|secret|"
    r"authorization|cookie|reasoning_content)[\"']?\s*[:=]|--(?:password|token|api-key)\s+|"
    r"\b(?:sk-|gh[pousr]_|github_pat_|xox[baprs]-)[\w-]{8,}"
)


def _display(value):
    if not isinstance(value, str):
        return ""
    if re.search(r"(?i)-----(?:BEGIN|END) [^\n]*PRIVATE KEY", value):
        return "[redacted]"
    marker = re.search(r"(?i)</?(?:think|thinking|reasoning|analysis)\b", value)
    if marker:
        # A tail can begin *inside* a reasoning block.
        value = "[redacted]" if marker.group().startswith("</") else value[:marker.start()]
    return "\n".join("[redacted]" if _PRIVATE.search(line) else line for line in value.split("\n"))


def _field(body, key):
    value = body.get(key)
    if not isinstance(value, str) or not value.strip() or value.strip() != value or "\x00" in value:
        raise ValueError("Invalid field")
    return value


def _commands(reply):
    descriptions = {}
    for pair in reply.get("pairs", []):
        if isinstance(pair, list) and len(pair) == 2 and isinstance(pair[0], str):
            name, description = pair
            text = _display(description)
            descriptions[name] = "Quick command" if text.startswith(("exec:", "alias →")) else text
    for alias, name in reply.get("canon", {}).items():
        if name in descriptions:
            descriptions.setdefault(alias, descriptions[name])
    for plugin, description in reply.get("plugin_commands", {}).items():
        descriptions.setdefault("/" + plugin, _display(description))
    # Some executable registry entries are hidden from the TUI's display pairs.
    for name, meta in reply.get("commands", {}).items():
        if isinstance(meta, dict) and meta.get("slash_exec") is True:
            descriptions.setdefault(name, "Gateway command")
    commands = []
    for name, text in descriptions.items():
        if not name.startswith("/") or name.lower() in ("/approve", "/deny") or _display(name) != name:
            continue
        item = {"name": name, "description": text}
        if options := reply.get("sub", {}).get(name):
            item["usage"] = _display(name + " " + " | ".join(options))
        commands.append(item)
    return commands


def _rows(reply, field):
    items = reply.get(field)
    return [item for item in items if isinstance(item, dict)] if isinstance(items, list) else []


def _resources(reply, field, key, title):
    if not isinstance(reply.get(field), list):
        return None
    return [{"id": item[key], "title": _display(item.get(title)), "status": _display(item.get("status"))}
            for item in _rows(reply, field) if isinstance(item.get(key), str) and item[key]]


def _effort(value):
    return value if value in ("none", "minimal", "low", "medium", "high", "xhigh", "max", "ultra") else ""


def _metrics(stats):
    # Agentless session.stats includes placeholder zeros even on long stored histories.
    measured = bool(stats.get("model") or stats.get("api_calls") or stats.get("context_source"))
    result = {}
    for source, target in (("total_tokens", "tokens"), ("context_tokens", "contextTokens"),
                           ("context_length", "contextLimit"), ("compression_count", "compressions")):
        value = stats.get(source)
        if type(value) is int and (value > 0 or (value == 0 and measured and target != "contextLimit")):
            result[target] = value
    if model := _display(stats.get("model")):
        result["model"] = model
    return result


def _question(item):
    choices = item.get("choices") or []
    return {"question": _display(item.get("question")),
            "choices": [_display(text) for text in choices if isinstance(text, str)],
            "multi_select": item.get("multi_select") is True}


def _requests(state):
    """Yield a public card and its private batch lock order, never earlier answers."""
    generation = state.get("execution_generation")
    for prompt in _rows(state, "prompts"):
        identifier, kind = prompt.get("prompt_id"), prompt.get("kind")
        if (not isinstance(identifier, str) or not identifier or type(generation) is not int
                or prompt.get("execution_generation") != generation):
            continue
        card = {"id": identifier, "kind": kind}
        if kind == "approval":
            text = "\n".join(filter(None, (_display(prompt.get("description")), _display(prompt.get("command")))))
            choices = [c for c in ("once", "deny") if c in (prompt.get("choices") or [])]
            if text and choices:
                yield dict(card, text=text, choices=choices), []
        elif kind == "clarify":
            question = _question(prompt)
            if question["question"]:
                yield dict(card, text=question["question"], questions=[question]), []
    for request in _rows(state, "open_requests"):
        identifier, params = request.get("id"), request.get("params")
        if (request.get("method") != "clarify" or not isinstance(identifier, str) or not identifier
                or not isinstance(params, dict) or params.get("session_id") != state["session_id"]):
            continue
        rows = [q for q in _rows(params, "questions") if q.get("qid") not in (params.get("answers") or {})]
        keys = [q.get("qid") for q in rows]
        if keys and all(isinstance(k, str) and k for k in keys) and len(set(keys)) == len(keys):
            yield {"id": identifier, "kind": "clarify", "text": "Clarification requested",
                   "questions": [_question(q) for q in rows]}, keys


class ActivityService:
    def __init__(self, gateway):
        self.gateway = gateway
        self._reads = asyncio.Semaphore(6)
        self._turns: dict[str, dict] = {}
        self._recent = {}
        self._questions = {}
        self._event_effort = {}
        gateway.listeners.append(self._event)

    def _event(self, frame):
        # Only keep facts absent from active_list, never raw frames, arguments,
        # deltas, answers, or tool results. Authority snapshots own liveness.
        params = frame.get("params")
        if not isinstance(params, dict):
            return
        kind = params.get("type") if frame.get("method") == "event" else frame.get("method")
        if kind == "gateway.ready":
            self._turns.clear()
            self._recent.clear()
            self._questions.clear()
            self._event_effort.clear()
            return
        runtime = params.get("session_id")
        if not isinstance(runtime, str):
            return
        payload = params.get("payload")
        payload = payload if isinstance(payload, dict) else {}
        if kind == "session.info":
            if "model" in payload or "reasoning_effort" in payload or "reasoning_effort_wire" in payload:
                self._event_effort[runtime] = (_display(payload.get("model")),
                                               _effort(payload.get("reasoning_effort")),
                                               _effort(payload.get("reasoning_effort_wire")))
        elif kind == "clarify":  # A command can ask a viewer even between turns.
            self._questions.setdefault(runtime, set()).add(frame.get("id"))
        elif kind == "request.cancel":
            self._questions.get(runtime, set()).discard(payload.get("id"))
            if not self._questions.get(runtime):
                self._questions.pop(runtime, None)
        elif kind == "session.replay_gap":
            self._event_effort.pop(runtime, None)
            self._turns.pop(runtime, None)
            self._recent.pop(runtime, None)
            self._questions.pop(runtime, None)
        elif kind in ("message.start", "tool.start", "tool.complete", "message.complete"):
            generation = params.get("execution_generation")
            if type(generation) is not int:
                return
            turn = self._turns.get(runtime)
            if turn and generation < turn["generation"]:
                return
            if kind == "message.complete":
                self._turns.pop(runtime, None)
                outcome = payload.get('outcome')
                if payload.get('status') == 'error':
                    outcome = 'failed'
                if outcome in ('completed', 'cancelled', 'failed'):
                    self._recent[runtime] = {'outcome': outcome, 'finished': time.time(),
                                             'recentTools': (turn or {}).get('recentTools', [])}
                return
            if not turn or generation != turn["generation"]:
                self._recent.pop(runtime, None)
                self._turns[runtime] = {"generation": generation, "tools": {}, "recentTools": []}
                turn = self._turns[runtime]
            if kind == "message.start":
                # This event has no timestamp. Record its arrival, not the
                # session creation time; leave unknown for an already-live turn.
                turn["started"] = time.time()
            elif kind == "tool.start":
                turn["tools"][payload.get("tool_id")] = _display(payload.get("name"))
                if name := turn['tools'][payload.get('tool_id')]:
                    turn['recentTools'] = [*turn['recentTools'][-19:], name]
            else:
                turn["tools"].pop(payload.get("tool_id"), None)

    async def _optional(self, method, params):
        async with self._reads:
            try:
                return await self.gateway.call(method, params)
            except (ValueError, PermissionError, RuntimeError, TimeoutError):
                return {}

    async def snapshot(self) -> dict:
        listing, catalog = await asyncio.gather(
            self.gateway.call("session.active_list", {}), self._optional("commands.catalog", {}))
        # Canonical active_list names the logical owner, including for Bot Chat.
        # Bridge history may instead show a compressed segment bound to it.
        stored = {runtime: sid for sid, runtime in self.gateway.bindings.items()}
        live = {row["id"]: row for row in _rows(listing, "sessions") if isinstance(row.get("id"), str) and row["id"]}
        # A Discord turn can compress without a viewer. Resolve the displayed
        # segment in one profile-scoped read, never by subscribing the sidebar.
        authority = getattr(self.gateway, "_authority", None)
        if live and authority is not None:
            segments = await asyncio.to_thread(authority.persistence.lineage.current_segments, tuple(live))
            stored.update(segments)
        details = await asyncio.gather(*(
            self._activity(runtime, stored.get(runtime, runtime), row) for runtime, row in live.items()))
        sessions = {stored.get(runtime, runtime): item for runtime, item in zip(live, details)}
        for runtime, result in tuple(self._recent.items()):
            if time.time() - result['finished'] > 86400:
                self._recent.pop(runtime, None)
                continue
            entry = sessions.setdefault(stored.get(runtime, runtime), {})
            if not entry.get('running'):
                entry.update(result)
        return {"sessions": sessions, "commands": _commands(catalog)}

    async def _activity(self, runtime, session, row):
        stats, info, agents, processes = await asyncio.gather(*(
            self._optional(method, {"session_id": runtime})
            for method in ("session.stats", "session.info", "subagent.list", "process.list")))
        status = row.get("status")
        requests = []
        pending = status == "waiting" or runtime in self._questions
        if pending and self.gateway.bindings.get(session) != runtime:
            requests = None  # Prompt bodies require an attached viewer.
        elif pending:
            async with self._reads:
                try:
                    state = await self._state(session)
                except (ValueError, PermissionError, RuntimeError, TimeoutError):
                    state = {}
                requests = [card for card, _ in _requests(state)] if state.get("session_id") == runtime else None
        turn = self._turns.get(runtime, {}) if status in ("working", "waiting") else {}
        running = {"working": True, "waiting": True, "starting": True, "idle": False}.get(status)
        count = row.get("message_count")  # Includes tool and hidden messages.
        metrics = _metrics(stats)
        model = metrics.get("model") or _display(info.get("model")) or _display(row.get("model"))
        # A full read supersedes both event levels together, even for an explicit reset.
        event_model, requested, wire = self._event_effort.get(runtime, ("", "", ""))
        model = model or event_model
        if ("reasoning_effort" in info or "reasoning_effort_wire" in info
                or (event_model and model and event_model != model)):
            self._event_effort.pop(runtime, None)
            requested = _effort(info.get("reasoning_effort"))
            wire = _effort(info.get("reasoning_effort_wire"))
        return {"status": status, "running": running, "started": turn.get("started"),
                "rawMessageCount": count if type(count) is int and count >= 0 else None,
                "recentTools": turn.get('recentTools', []),
                "tool": next(reversed(turn.get("tools", {}).values()), None),
                **metrics, "model": model,
                "reasoningEffort": requested, "reasoningEffortWire": wire,
                "agents": _resources(agents, "subagents", "subagent_id", "goal"),
                "processes": _resources(processes, "processes", "session_id", "command"),
                "requests": requests}

    async def action(self, body: dict) -> dict:
        if not isinstance(body, dict):
            raise ValueError("Invalid action")
        session, action = _field(body, "session"), _field(body, "action")
        if action == "command":
            text = _field(body, "text")
            if (not re.fullmatch(r"/[^/\s]+(?: [^\r\n]*)?", text) or
                    text.split()[0].lower() in ("/approve", "/deny")):
                raise ValueError("Use a slash command or answer a specific approval")
            runtime = (await self._state(session))["session_id"]
            # The attached viewer can list cron jobs. The authority refuses cron
            # writes here; do not detach, retry elsewhere, or run a shell instead.
            reply = await self.gateway.call("slash.exec", {"session_id": runtime, "command": text})
            if reply.get("type") not in (None, "exec", "plugin") or not isinstance(reply.get("output"), str):
                raise RuntimeError("Command requires a separate client action")
            return {"text": _display(reply["output"])}
        if action in ("stopProcess", "processOutput", "stopAgent"):
            return await self._resource(session, action, _field(body, "id"))
        if action in ("stop", "compress", "branch", "model", "reasoning"):
            return await self._control(session, action, body)
        if action in ("approve", "clarify"):
            return await self._answer(session, action, body)
        raise ValueError("Unknown action")

    async def _resource(self, session, action, identifier):
        runtime = (await self._state(session))["session_id"]
        params = {"session_id": runtime}
        agent = action == "stopAgent"
        # process.list's session_id is a process handle, NOT the chat id.
        method, field, key = (("subagent.list", "subagents", "subagent_id") if agent else
                              ("process.list", "processes", "session_id"))
        listing = await self.gateway.call(method, params)
        item = next((row for row in _rows(listing, field) if row.get(key) == identifier), None)
        if not item:
            raise PermissionError("Resource not in session")
        if action == "processOutput":
            if not isinstance(item.get("output_tail"), str):
                raise RuntimeError("Process output unavailable")
            return {"text": _display(item["output_tail"])}
        if agent:
            result = await self.gateway.call("subagent.interrupt", dict(params, subagent_id=identifier))
            if result.get(key) != identifier or result.get("found") is not True:
                raise RuntimeError("Agent stop not confirmed")
        else:
            result = await self.gateway.call("process.kill", dict(params, process_id=identifier))
            if (result.get(key) != identifier or result.get("status") not in ("killed", "already_exited")
                    or result.get("scope_stop_failed")):
                raise RuntimeError("Process stop not confirmed")
        return {}

    async def _state(self, session):
        # Same attach as Gateway.resume, retaining the atomic snapshot for this
        # write. Don't reuse revisions or prompt IDs from a previous connection.
        previous = self.gateway.bindings.get(session)
        state = await self.gateway.call("session.resume", {"session_id": session, "omit_messages": True})
        runtime = state.get("session_id")
        if not runtime or (previous and runtime != previous) or self.gateway.bindings.get(session) != runtime:
            raise PermissionError("Session changed")
        return state

    async def _control(self, session, action, body):
        payload = {}
        if action == "branch":
            identifier = _field(body, "id")
            if not re.fullmatch(r"[1-9][0-9]{0,18}", identifier) or int(identifier) > 2**63 - 1:
                raise ValueError("Invalid message id")
            payload = {"through_message_id": int(identifier)}
        elif action == "model":
            payload = {"model": _field(body, "model")}
        elif action == "reasoning":
            payload = {"effort": _field(body, "level")}
        state = await self._state(session)
        runtime, generation = state["session_id"], state.get("execution_generation")
        if type(generation) is not int:
            raise RuntimeError("Missing generation")
        if action == "stop":
            if state.get("running") is not True:
                raise RuntimeError("No running turn")
            params = {"session_id": runtime, "execution_generation": generation}
            if "queue_held" in state:
                params["hold_queue"] = True
            result = await self.gateway.call("session.interrupt", params)
            if result.get("ref", {}).get("session_id") != runtime:
                raise TimeoutError("Unconfirmed stop")
            return {}
        if type(state.get("revision")) is not int:
            raise RuntimeError("Missing revision")
        result = await self.gateway.call("session.mutate", {
            "session_id": runtime, "operation": action, "payload": payload, "request_id": str(uuid4()),
            "expected_revision": state["revision"], "expected_generation": generation})
        if result.get("session_id") != runtime or result.get("operation") != action:
            raise TimeoutError("Unconfirmed mutation")
        if result.get("status") == "confirmation_required":
            raise RuntimeError("Confirm this model in Hermes")
        if result.get("status") == "noop":
            return {"text": "No changes"}
        if type(result.get("revision")) is not int:
            raise TimeoutError("Unconfirmed mutation")
        if action == "branch":
            child = result.get("branched_session_id")
            if not isinstance(child, str) or not child or child in (runtime, session):
                raise TimeoutError("Unconfirmed branch")
            return {"session": child}
        if result.get("status") == "deferred":
            return {"text": "Change deferred to the next turn"}
        return {}

    async def _answer(self, session, action, body):
        identifier = _field(body, "id")
        kind = "approval" if action == "approve" else "clarify"
        state = await self._state(session)
        matches = [(card, keys) for card, keys in _requests(state)
                   if card["id"] == identifier and card["kind"] == kind]
        if len(matches) != 1:
            raise PermissionError("Request not pending in session")
        card, keys = matches[0]
        if kind == "approval":
            choice = _field(body, "decision")
            if choice not in card["choices"]:
                raise ValueError("Invalid decision")
            response = {"choice": choice}
        else:
            answers = body.get("answers")
            if (not isinstance(answers, list) or len(answers) != len(card["questions"])
                    or not all(isinstance(a, str) and a.strip() and len(a) <= 16384 for a in answers)):
                raise ValueError("Answer every question")
            if keys:
                # clarify.lock has no session parameter. Use only the request and
                # question IDs found on this chat's newly attached owner snapshot.
                for index, key in enumerate(keys):
                    reply = await self.gateway.call("clarify.lock", {
                        "request_id": identifier, "question_id": key, "answer": answers[index]})
                    if reply.get("status") != "ok" or reply.get("remaining") != keys[index + 1:]:
                        raise RuntimeError("Clarification changed or expired")
                return {}
            response = {"answer": answers[0]}
        result = await self.gateway.call(kind + ".respond", {
            "session_id": state["session_id"], "execution_generation": state["execution_generation"],
            "prompt_id": identifier, **response})
        if result.get("status") != "resolved" or result.get("prompt_id") != identifier:
            raise RuntimeError("Request no longer pending")
        return {}
