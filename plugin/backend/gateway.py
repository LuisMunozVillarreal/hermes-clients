"""In-process client of the Webapp's session authority.

The Webapp must restrict this workspace to authenticated owner requests.
A transcript may be a compression segment. Always use the logical session ID
returned by the authority, never a title, guessed parent or replacement chat.
"""

import asyncio
import base64
import os
import stat
from contextlib import suppress
from itertools import count
from pathlib import Path


class _Transport:
    """Deliver Hermes fanout and global broadcasts on the workspace event loop."""

    def __init__(self, event):
        self._loop = asyncio.get_running_loop()
        self._event = event
        self.closed = False
        self.unregister = None

    def _deliver(self, frame):
        if not self.closed and isinstance(frame, dict) and "method" in frame:
            self._event(frame)

    def write(self, frame):
        if self.closed:
            return False
        try:
            self._loop.call_soon_threadsafe(self._deliver, frame)
        except RuntimeError:
            return False
        return True

    async def write_many_if_current_async(self, frames, current):
        # FanoutTransport waits for this batch before draining more. Do not
        # turn its bounded mailbox into an unbounded queue of loop callbacks.
        for frame in frames:
            if self.closed or not current():
                break
            self._deliver(frame)
        return not self.closed

    def close(self):
        self.closed = True
        if self.unregister:
            self.unregister(self)
            self.unregister = None


def _connect(authority, transport):
    from gateway.session_controls import AuthorityConnection
    from tui_gateway import server

    # The host authenticates the workspace. Bind its owner to this instance
    # and profile only, without the dashboard's cross-profile host grant.
    identity = {"provider": "server-internal", "user_id": "bridge",  # Stable principal for prior receipts.
                "profile_id": authority.profile_id, "instance_id": authority.instance_id,
                "capabilities": ["session:create", "session:read", "session:submit",
                                 "session:control", "session:approve", "session:respond"]}
    connection = AuthorityConnection(authority, transport, identity, operator=True)
    transport.unregister = server.unregister_live_transport
    server.register_live_transport(transport)
    return connection


def _result(frame):
    if "error" in frame:
        error = frame["error"]
        if isinstance(error, dict):
            data = error.get("data")
            reason = data.get("reason") if isinstance(data, dict) else None
            if reason in ("permission_denied", "profile_mismatch", "not_found", "owner_mismatch"):
                raise PermissionError("Session unavailable or not authorized")
            if reason in ("runtime_draining", "runtime_retired", "execution_not_ready"):
                raise RuntimeError("Gateway not ready")
            if error.get("code") in (4001, -32602, -32601):
                raise ValueError("Gateway refused request")
        raise TimeoutError("Unconfirmed gateway operation")
    if not isinstance(frame.get("result"), dict):
        raise TimeoutError("Missing gateway result")
    return frame["result"]


def _encoded(file):
    # Only Media.get records reach here. Never pass client paths to the agent.
    try:
        path = Path(file["path"])
        size = file["size"]
        if not path.is_absolute() or not 0 < size <= 32 * 1024 * 1024:
            raise ValueError
        with os.fdopen(os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK), "rb") as stream:
            info = os.fstat(stream.fileno())
            if not stat.S_ISREG(info.st_mode) or info.st_size != size:
                raise ValueError
            data = stream.read(size + 1)
            if len(data) == size:
                return base64.b64encode(data).decode("ascii")
    except (KeyError, OSError, TypeError, ValueError):
        pass
    raise ValueError("Attachment unavailable")


class Gateway:
    def __init__(self, authority, emit):
        self._authority, self._emit = authority, emit
        self.bindings: dict[str, str] = {}
        self.listeners = []
        self._lock = asyncio.Lock()
        self._serial = asyncio.Lock()
        self._control = asyncio.Lock()
        self._ids = count(1)
        self._connection = None
        self._closed = False
        self._tails = {}
        self._recovery = None
        self._lost = set()
        # Markers can span delta frames. Hold back only a possible prefix, not
        # a whole response, and leave the final display to sanitized history.
        self._markers = ("<think", "<analysis", "<reasoning", "bearer ",
                         "password", "api_key", "api-key", "access_token", "secret=", "token=",
                         "sk-", "ghp_", "github_pat_", "xoxb-", "-----begin ")
        self._marker_length = max(map(len, self._markers))

    async def open(self):
        async with self._lock:
            if self._closed:
                raise RuntimeError("Gateway closed")
            if self._authority is None:
                raise RuntimeError("Gateway requires session authority")
            if self._connection is not None:
                return
            transport = _Transport(self._event)
            connection = _connect(self._authority, transport)
            try:
                info = await self._rpc(connection, "runtime.describe", {})
                capabilities = info.get("capabilities")
                if not isinstance(capabilities, list) or "durable-admission-v1" not in capabilities:
                    raise RuntimeError("Gateway requires durable admission")
                if self._closed:
                    raise RuntimeError("Gateway closed")
                self._connection = connection
            finally:
                if self._connection is None:
                    transport.close()
                    await connection.close()
            self._event({"method": "event", "params": {"type": "gateway.ready",
                         "payload": {"session_authority": True}}})

    async def close(self):
        self._closed = True
        if self._recovery:
            self._recovery.cancel()
            with suppress(asyncio.CancelledError):
                await self._recovery
        # Do not detach while a dispatch can still attach a subscription.
        async with self._lock, self._serial, self._control:
            connection, self._connection = self._connection, None
            self.bindings.clear()
            self._tails.clear()
            self._lost.clear()
            if connection is not None:
                connection.transport.close()
                await connection.close()

    def _schedule_recovery(self):
        if self._recovery is None or self._recovery.done():
            self._recovery = asyncio.create_task(self._recover())

    async def _recover(self):
        # Restore subscriptions only. No prompt, correction or action is ever replayed.
        delay = 1
        while not self._closed:
            await asyncio.sleep(delay)
            try:
                await self.open()
                for sid in tuple(self._lost):
                    try:
                        await self.resume(sid)
                    except (PermissionError, ValueError):
                        self._lost.discard(sid)
                if not self._lost:
                    self._emit({"type": "reset", "session": None})
                    return
            except PermissionError:
                return
            except (RuntimeError, TimeoutError):
                delay = min(30, delay * 2)

    def _delta(self, runtime, session, text):
        tail = self._tails.get(runtime, "")
        if tail is None or not isinstance(text, str) or not text:
            return
        text = tail + text
        lower = text.lower()
        if any(marker in lower for marker in self._markers):
            self._tails[runtime] = None
            return
        withheld = next((n for n in range(min(len(lower), self._marker_length - 1), 0, -1)
                         if any(marker.startswith(lower[-n:]) for marker in self._markers)), 0)
        end = len(text) - withheld
        self._tails[runtime] = text[end:]
        if end:
            self._emit({"type": "delta", "session": session, "text": text[:end]})

    def _event(self, frame):
        for listener in tuple(self.listeners):
            with suppress(Exception):
                listener(frame)
        params = frame.get("params")
        if not isinstance(params, dict):
            return
        kind = params.get("type") if frame["method"] == "event" else frame["method"]
        if kind == "sessions.changed":
            self._emit({"type": "refresh", "session": None})
            return
        runtime = params.get("session_id")
        session = next((sid for sid in reversed(self.bindings) if self.bindings[sid] == runtime), None)
        if session is None:
            return
        payload = params.get("payload")
        payload = payload if isinstance(payload, dict) else {}
        if kind == "message.delta":
            return self._delta(runtime, session, payload.get("text"))
        if kind in ("message.start", "message.complete"):
            tail = self._tails.pop(runtime, None)
            if tail and kind == "message.complete":
                self._emit({"type": "delta", "session": session, "text": tail})
        if kind == "session.updated" and payload.get("operation") == "compress":
            target = payload.get("target_session_id")
            if isinstance(target, str) and target:
                self.bindings[target] = runtime
        if kind == "message.complete":
            signal = "attention" if payload.get('status') == 'error' else "done"
        elif kind in ("approval.request", "clarify.request", "clarify"):
            self._emit({"type": "attention", "session": session, "request": True})
            return
        elif kind == "session.replay_gap":
            # A missed chunk may contain the start of a private section.
            self._tails[runtime] = None
            self._lost.add(session)
            self._schedule_recovery()
            signal = "reset"
        elif kind in ("message.start", "session.updated", "session.info", "session.pending",
                      "approval.settled", "clarify.settled", "tool.start", "tool.complete", "request.cancel"):
            signal = "refresh"
        else:
            return
        self._emit({"type": signal, "session": session})

    async def _rpc(self, connection, method, params):
        # Keep attachment and subscription changes ordered. Like the Webapp,
        # do not park a generation-fenced stop behind an unrelated slow call.
        control = method in ("session.interrupt", "session.steer", "session.redirect")
        async with self._control if control else self._serial:
            if self._closed or connection is None or connection.transport.closed:
                raise RuntimeError("Disconnected before submission")
            rid = next(self._ids)
            try:
                async with asyncio.timeout(660 if params.get("operation") == "compress" else 30):
                    frame = await connection.dispatch({"jsonrpc": "2.0", "method": method,
                                                       "params": dict(params), "id": rid})
            except Exception:
                # The owner may already have committed this operation. Never
                # expose handler details, resend or fall back to another writer.
                raise TimeoutError("Unconfirmed gateway operation") from None
            if not isinstance(frame, dict) or frame.get("id") != rid:
                raise TimeoutError("Missing gateway result")
            return _result(frame)

    async def call(self, method: str, params: dict) -> dict:
        await self.open()
        connection = self._connection
        result = await self._rpc(connection, method, params)
        if method in ("session.resume", "session.create"):
            runtime = result.get("session_id")
            stored = params.get("session_id") if method == "session.resume" else result.get("stored_session_id")
            if not runtime or not isinstance(runtime, str) or not stored or not isinstance(stored, str):
                raise TimeoutError("Missing session identity")
            subscription = result.get("subscription_id")
            if not isinstance(subscription, str) or not subscription:
                raise RuntimeError("No active subscription")
            self.bindings[stored] = runtime
            self._lost.discard(stored)
        return result

    async def resume(self, session: str) -> str:
        if not isinstance(session, str) or not session.strip():
            raise ValueError("Session ID required")
        result = await self.call("session.resume", {"session_id": session, "omit_messages": True})
        return result["session_id"]

    async def send(self, session: str | None, text: str, files: list[dict], mode: str,
                   request_id: str) -> dict:
        if (mode not in ("queue", "interrupt", "steer") or not isinstance(text, str)
                or not isinstance(request_id, str) or not request_id.strip()
                or not isinstance(files, list) or (not text.strip() and not files)):
            raise ValueError("Invalid submission")
        if session is None:
            snapshot = await self.call("session.create", {"request_id": request_id, "source": "gui"})
            session = snapshot["stored_session_id"]
        else:
            if not isinstance(session, str) or not session.strip():
                raise ValueError("Session ID required")
            snapshot = await self.call("session.resume", {"session_id": session, "omit_messages": True})
        connection, runtime = self._connection, snapshot["session_id"]
        if mode != "queue" and snapshot.get("running") is not False:
            generation = snapshot.get("execution_generation")
            if snapshot.get("running") is not True or type(generation) is not int:
                raise RuntimeError("No confirmed running turn")
            # The companion has already transcribed voice notes into `text`.
            # Busy-turn RPCs only carry text, never drop other attachments.
            if any(not f.get('type', '').startswith('audio/') or not f.get('transcript')
                   or f['transcript'] not in text for f in files):
                raise ValueError("Queue attachments separately")
            # Redirect is the single generation-fenced interrupt-with-text verb.
            verb = "session.steer" if mode == "steer" else "session.redirect"
            ack = await self._rpc(connection, verb, {
                "session_id": runtime, "text": text, "execution_generation": generation})
            if ack.get("status") == "queued":
                return {"session": session, "status": "queued"}
            if ack.get("status") == "redirected":
                return {"session": session, "status": "accepted"}
            if ack.get("status") == "rejected" and ack.get("delivered") is False:
                raise ValueError("Correction not delivered")
            # A rejection without delivered:false can follow delivery. Never retry as chat.
            raise TimeoutError("Unconfirmed correction")
        params = {"session_id": runtime, "submission_id": request_id, "text": text}
        for file in files:
            attachment = await self._upload(connection, runtime, file)
            if isinstance(attachment, str):
                params["text"] += "\n" + attachment
            else:
                params.setdefault("attachments", []).append(attachment)
        ack = await self._rpc(connection, "prompt.submit", params)
        ref = ack.get("ref")
        if (not isinstance(ref, dict) or ref.get("session_id") != runtime
                or not isinstance(ack.get("admission_id"), str) or not ack["admission_id"]):
            raise TimeoutError("Unconfirmed admission")
        status = ack.get("status")
        if status == "terminal" and ack.get("outcome") == "completed":
            return {"session": session, "status": "completed"}
        if status not in ("queued", "started"):
            raise TimeoutError("Unconfirmed outcome")
        return {"session": session, "status": "queued" if status == "queued" else "accepted"}

    async def _upload(self, connection, runtime, file):
        data = await asyncio.to_thread(_encoded, file)
        mime, name = file["type"], file["name"]
        if mime.startswith(("audio/", "video/", "image/")):
            method = "image.attach_bytes" if mime.startswith("image/") else "media.attach_bytes"
            result = await self._rpc(connection, method, {
                "session_id": runtime, "content_base64": data, "filename": name})
            if result.get("attached") is True and result.get("path") and result.get("mime"):
                return {"path": result["path"], "mime": result["mime"]}
        else:
            result = await self._rpc(connection, "file.attach", {
                "session_id": runtime, "name": name, "data_url": "data:application/octet-stream;base64," + data})
            ref = result.get("ref_text")
            if result.get("attached") is True and isinstance(ref, str) and ref.startswith("@file:"):
                return ref
        raise RuntimeError("Gateway did not stage attachment")
