"""Read-only Webapp session history. Bridge owns only presentation metadata."""

import asyncio
import hashlib
import json
import re
import sqlite3
import time
from functools import lru_cache
from pathlib import Path


_REASONING = re.compile(r"<(think|thinking|reasoning|analysis)\b[^>]*>.*?(?:</\1\s*>|\Z)", re.I | re.S)


# Gateway notes can also appear in truncated list previews and search excerpts.
# Only the admission, never this text, can authorize a media read.
_AUDIO_NOTE = re.compile(
    r"\[(?:User sent audio:|The user sent (?:a voice message|an audio file attachment):"
    r"|voice message could not be transcribed automatically; the audio is available at:"
    r"|Audio attached at:|The user attached an audio file at:)[^\r\n]*", re.I,
)


_SECRET = re.compile(
    r"\b(?:bearer|basic)\s+\S|://[^/\s@]+@|\b(?:sk-|gh[pousr]_|github_pat_|xox[baprs]-)[\w.-]{8,}"
    r"|(?:password|api[_-]?key|token|secret|authorization|cookie|reasoning_content)[\"']?\s*[:=]"
    r"|--(?:password|token|api-key)\s+",
    re.I,
)


def _part(part):
    if isinstance(part, str):
        return part
    if not isinstance(part, dict):
        return ""
    kind = part.get("type")
    if kind in ("input_text", "output_text", "text") and isinstance(part.get("text"), str):
        return part["text"]
    if kind in ("image_url", "input_image", "image"):
        return "[Image]"
    if kind in ("input_audio", "audio"):
        return "[Audio]"
    return ""


@lru_cache(maxsize=1)
def _recovery_notices():
    from session_rules import turns

    # Recovery rows can lose their flags in storage. Match whole prompts only,
    # not the broader scaffold prefixes used for model context compression.
    names = (
        '_CODEX_INCOMPLETE_NUDGE', '_CODEX_ACK_CONTINUATION_NUDGE',
        '_DEGENERATE_FINAL_NUDGE', '_DROPPED_TOOLCALL_NUDGE_CONTENT',
        '_EMPTY_TOOL_RESPONSE_NUDGE', '_LENGTH_CONTINUATION_NETWORK_STUB',
        '_LEGACY_LENGTH_CONTINUATION_NETWORK_STUB', '_LENGTH_CONTINUATION_OUTPUT_LIMIT',
    )
    return frozenset(text for name in names if isinstance(text := getattr(turns, name, None), str))


def _message(record, scrub):
    from session_rules.turns import project_compaction_message_for_display

    if record is None or record.display_kind == "hidden":
        return None
    row = project_compaction_message_for_display(record.as_wire_row())
    if row is None:
        return None
    if row.get("role") not in ("user", "assistant"):
        return None
    names = []
    calls = row.get("tool_calls")
    if calls:
        if row["role"] != "assistant" or not isinstance(calls, (list, tuple)):
            return None
        for call in calls:
            if isinstance(call, dict):
                function = call.get("function", call)
                name = function.get("name") if isinstance(function, dict) else None
                if isinstance(name, str) and re.fullmatch(r"[a-zA-Z0-9_-][a-zA-Z0-9_.-]{0,127}", name):
                    names.append(name)
        if not names:
            return None
    if row.get("display_kind") not in (None, "", "chat", "final"):
        return None
    content = row.get("content")
    parts = content if isinstance(content, list) else [content]
    raw = "\n".join(filter(None, map(_part, parts)))
    if row["role"] == "user" and not getattr(record, 'platform_message_id', None) and raw.strip() in _recovery_notices():
        return None
    text = scrub(raw)
    if not text.strip() and not names:
        return None
    message = {"id": str(row["id"]), "role": row["role"], "text": text, "time": row.get("timestamp")}
    if names:
        message["toolCalls"] = names
    return message


def _validate_session(session):
    if (
        not isinstance(session, str)
        or not session.strip()
        or session in (".", "..")
        or re.search(r"[\x00-\x1f/\\]", session)
    ):
        raise ValueError("Invalid session.")


def _anchor(message):
    # Only for marked rows. Never store message bodies or match by text alone.
    if not message["time"]:
        return None
    parts = [message["time"], message["role"], message["text"]]
    if message.get("toolCalls"):
        parts.append(message["toolCalls"])
    value = json.dumps(parts)
    return hashlib.sha256(value.encode()).hexdigest()


def _toggle(items, item, on):
    if on and item not in items:
        items.append(item)
    elif not on and item in items:
        items.remove(item)


class History:
    def __init__(self, authority, directory: Path):
        from gateway.session_persistence import authority_persistence

        # Webapp owns this profile's store. Only close our presentation DB.
        self._store = authority_persistence(authority)
        if self._store is None:
            raise RuntimeError("History unavailable.")
        self._directory = directory
        self._media = None
        self._search_gate = asyncio.Semaphore(4)
        directory.mkdir(mode=0o700, parents=True, exist_ok=True)
        self._db = sqlite3.connect(directory / "presentation.sqlite3")
        self._db.execute("CREATE TABLE IF NOT EXISTS metadata (root TEXT PRIMARY KEY, state TEXT NOT NULL)")
        self._tails = {}
        # Start tracking new activity at enrollment, not thousands of
        # pre-existing sessions as unread. Keep this boundary across restarts.
        with self._db:
            self._db.execute("CREATE TABLE IF NOT EXISTS enrollment (id INTEGER PRIMARY KEY, since REAL)")
            self._db.execute("INSERT OR IGNORE INTO enrollment VALUES (1, ?)", (time.time(),))
            self._since = self._db.execute("SELECT since FROM enrollment WHERE id=1").fetchone()[0]

    def _scrub(self, text):
        text = _AUDIO_NOTE.sub("[Audio]", _REASONING.sub("", text))
        if re.search(r"(?i)-----BEGIN [^\n]*PRIVATE KEY|</?(?:think|thinking|reasoning|analysis)\b", text):
            return "[redacted]"
        return "\n".join(
            "[redacted]" if _SECRET.search(line) else line for line in text.split("\n")
        )

    async def close(self):
        self._db.close()

    async def sessions(self, query="", scope="all", session=""):
        if not isinstance(query, str) or scope not in ("all", "title", "message"):
            raise ValueError("Invalid search.")
        needle = query.strip().casefold()
        rows = await self._rows()
        states = {
            key: json.loads(value) for key, value in self._db.execute("SELECT root, state FROM metadata")
        }
        sessions = []
        for root, row in rows.items():
            if session and session != root and not (row.lineage_root_id and session in row.lineage_ids):
                continue
            state = states.get(root, {})
            item = self._session(row) | state
            if not row.session.title and not state.get("title") and row.preview:
                prefix = row.preview.removesuffix("...").strip()
                if prefix and any(
                    text == prefix or (row.preview.endswith("...") and text.startswith(prefix))
                    for text in _recovery_notices()
                ):
                    item["title"] = await self._checked_preview(item["id"], prefix, item["title"])
            if (
                state.get("_anchors")
                or item["readId"]
                or item["unread"]
                or (item["updated"] or 0) >= self._since
            ):
                await self._unread(item, row.session.message_count, root, state)
            item.pop("_anchors", None)
            sessions.append(item)
        matches = []
        if needle and scope != "title":
            # No global body endpoint. Bound the number of live transcript
            # pages; don't build a second copy or index of private messages.
            for start in range(0, len(sessions), 4):
                batch = sessions[start : start + 4]
                for hits in await asyncio.gather(*(self._find(s["id"], needle) for s in batch)):
                    matches.extend(hits)
        if needle:
            ids = {m["session"] for m in matches}
            sessions = [
                s
                for s in sessions
                if s["id"] in ids or (scope != "message" and needle in s["title"].casefold())
            ]
        return {"sessions": sessions, "matches": matches}

    async def _marked_message(self, target, mid):
        if not re.fullmatch(r"[1-9][0-9]{0,18}", mid) or int(mid) >= 2**63:
            raise ValueError("Invalid message.")
        record = await self._store.aio.messages.read_display_message(target, int(mid), include_lineage=True)
        return _message(record, self._scrub)

    async def _restore_marks(self, session, root, state):
        # In-place compaction can clone the carried tail under new row IDs.
        # Only rebind vanished IDs to a unique, exact timestamp + role +
        # content match within this same DISPLAY lineage. Leave ambiguity alone.
        anchors = state["_anchors"]
        missing = {}
        target = await self._resolve(session)
        for mid, anchor in anchors.items():
            if await self._marked_message(target, mid) is None:
                missing[mid] = anchor
        if not missing:
            return
        candidates = {anchor: [] for anchor in missing.values()}
        async for page in self._pages(session, limit=500):
            for message in page["messages"]:
                key = _anchor(message)
                if key in candidates:
                    candidates[key].append(message["id"])
        original = json.dumps(state)
        for old, anchor in missing.items():
            ids = candidates[anchor]
            if len(ids) != 1 or ids[0] in anchors or list(anchors.values()).count(anchor) != 1:
                continue
            new = ids[0]
            if state.get("readId") == old:
                state["readId"] = new
            bookmarks = state.get("bookmarks", [])
            if old in bookmarks:
                bookmarks[bookmarks.index(old)] = new
            reactions = state.get("reactions", {})
            if old in reactions:
                reactions[new] = reactions.pop(old)
            anchors[new] = anchors.pop(old)
        # Don't clobber concurrent metadata changes during transcript reads.
        with self._db:
            self._db.execute(
                "UPDATE metadata SET state=? WHERE root=? AND state=?", (json.dumps(state), root, original)
            )

    async def _unread(self, item, message_count, root, state):
        # Hermes list rows have activity times but no last visible message id;
        # raw message_count includes tools, hidden rows and compaction carriers.
        sid = item["id"]

        def version():
            return (item["updated"], message_count, item["readId"], tuple(state.get("_anchors", {})))

        if sid not in self._tails or self._tails[sid][0] != version():
            if state.get("_anchors"):
                await self._restore_marks(sid, root, state)
                item.update(state)
            last, count = await self._since_marker(sid, item["readId"])
            self._tails[sid] = (version(), last, count)
        _, item["lastId"], count = self._tails[sid]
        if item["unread"] and not count:
            # Expose the manual unread override without losing the real
            # watermark used when subsequent messages arrive.
            item["readId"] = None
        item["unread"] = max(count, int(item["unread"]))

    async def _since_marker(self, session, marker):
        last, count = None, 0
        async for page in self._pages(session):
            for message in reversed(page["messages"]):
                last = last or message["id"]
                if marker == message["id"] or (not marker and (message["time"] or 0) < self._since):
                    return last, count
                count += 1
        return last, count

    async def _find(self, session, needle):
        hits = []
        async with self._search_gate:
            async for page in self._pages(session, limit=500):
                for message in reversed(page["messages"]):
                    text = message["text"]
                    index = text.casefold().find(needle)
                    if index >= 0:
                        excerpt = text[max(0, index - 80) : index + len(needle) + 120]
                        hits.append({"session": session, "id": message["id"], "text": excerpt})
        return hits

    async def _resolve(self, session):
        _validate_session(session)
        if await self._store.aio.sessions.get(session) is None:
            raise ValueError("Unknown conversation.")
        return await self._store.aio.lineage.resolve_resume_target(session)

    async def _rows(self):
        from persistence.conversation.sessions import SessionOrder, SessionQuery, SessionWindow

        # A single unbounded listing includes pins outside the recency window
        # without appending the same backfilled pins to every page.
        entries = await self._store.aio.sessions.list_sessions(
            SessionQuery(order=SessionOrder.LAST_ACTIVE, include_pinned=True, include_archived=True),
            SessionWindow(limit=None), compact_rows=True,
        )
        rows = {}
        for entry in entries:
            row = entry.session
            if row.hidden or row.model_config.get("_delegate_from") is not None or row.source in ("kanban", "tool", "oneshot"):
                continue
            root = entry.lineage_root_id or row.session_id
            rows[root] = entry
        return rows

    async def _checked_preview(self, session, prefix, preview):
        from persistence.conversation.messages import TranscriptRead, TranscriptView

        # A clipped first-user preview cannot distinguish a nudge from a quote.
        # Check only the head of suspect sessions, never scan their whole history.
        page = await self._store.aio.messages.read_transcript_page(session, TranscriptRead(
            view=TranscriptView.DISPLAY, include_lineage=True, limit=100, tool_preview_chars=1,
        ))
        for row in page.rows:
            message = _message(row, self._scrub)
            if message and message["role"] == "user":
                text = message["text"].strip().replace("\n", " ").replace("\r", " ")
                if text.startswith(prefix):
                    return preview
                return text[:len(prefix)] + "..." if len(text) > len(prefix) else text
        return session

    def _session(self, entry):
        row = entry.session
        actual = row.actual_cost_usd
        cost = actual if actual is not None else row.estimated_cost_usd
        return {
            "cost": (f"${cost:.4f}" + (" estimated" if actual is None else "")) if cost is not None else None,
            "id": row.session_id,
            "source": row.source,
            "title": self._scrub(row.title or entry.preview or "").strip() or row.session_id,
            "updated": entry.last_active or row.started_at,
            # Admission remains a gateway decision on each attempted turn.
            "writable": not row.archived,
            "pinned": row.pinned,
            "closed": row.archived,
            "folder": "",
            "readId": None,
            "unread": 0,
            "snooze": None,
            "lastId": None,
            "bookmarks": [],
            "reactions": {},
        }

    async def _gateway_message(self, row, message):
        from .media import Media

        # Native gateway admission uses the provider message ID as request ID.
        # Bind to the original row's session, not the requested lineage tip.
        request = str(row.platform_message_id)
        records = await self._store.aio.call(
            self._store.admissions.match, session_id=row.session_id, request_id=request,
        )
        if len(records) != 1:
            return []
        record = records[0]
        if record.target_session_id != row.session_id or not record.principal_id.startswith("messaging:"):
            return []
        envelope = record.payload.get("native_text_v1")
        if not isinstance(envelope, dict):
            return []
        event = envelope.get("event")
        if not isinstance(event, dict) or str(event.get("message_id")) != request:
            return []
        source = envelope.get("source")
        speaker = source.get("user_name") if isinstance(source, dict) else None
        if isinstance(speaker, str) and speaker:
            if message["text"].startswith((f"[{speaker}] ", f"[{speaker}]\n", f"[{speaker}]\r\n")):
                message["speaker"] = speaker
            if envelope.get("message_type") in ("voice", "audio"):
                suffix = f"[{speaker}] (The user sent a message with no text content)"
                message["text"] = message["text"].rstrip().removesuffix(suffix).rstrip()
        if envelope.get("message_type") not in ("voice", "audio"):
            return []
        refs = envelope.get("media")
        if not isinstance(refs, list) or not refs:
            return []
        if self._media is None:
            self._media = await asyncio.to_thread(Media, self._directory)
        return await asyncio.to_thread(self._media.gateway_audio, refs)

    async def _pages(self, session, before="", limit=100, *, with_media=False):
        from persistence.conversation.messages import TranscriptCursor, TranscriptRead, TranscriptView

        # DISPLAY deduplicates across compaction and rotation. The store
        # checks the cursor's lineage and returns chronological rows.
        target = await self._resolve(session)
        cursor = TranscriptCursor.decode(before) if before else None
        while True:
            page = await self._store.aio.messages.read_transcript_page(target, TranscriptRead(
                view=TranscriptView.DISPLAY, latest=True, include_lineage=True,
                limit=limit, before_cursor=cursor, tool_preview_chars=1,
            ))
            if page.has_more and (page.next_cursor is None or page.next_cursor == cursor):
                raise RuntimeError("Invalid history cursor.")
            cursor = page.next_cursor
            messages = []
            for row in page.rows:
                message = _message(row, self._scrub)
                if not message:
                    continue
                if with_media and message["role"] == "user" and row.platform_message_id:
                    if files := await self._gateway_message(row, message):
                        message["files"] = files
                messages.append(message)
            if messages or not cursor:
                yield {"session": target, "messages": messages, "before": cursor.encode() if cursor else None}
            if not cursor:
                break

    async def history(self, session: str, before=""):
        return await anext(self._pages(session, before, with_media=True))

    async def meta(self, session: str, patch: dict):
        _validate_session(session)
        if not isinstance(patch, dict) or not patch:
            raise ValueError("Invalid metadata.")
        ids = set()
        for key, value in patch.items():
            if key == "readId":
                valid = isinstance(value, str)
                if valid:
                    ids.add(value)
            elif key in ("closed", "pinned", "unread"):
                valid = isinstance(value, bool)
            elif key in ("title", "folder"):
                valid = isinstance(value, str) and len(value) <= 256
            elif key == "snooze":
                valid = value is None or (type(value) in (int, float) and 0 <= value <= 253402300799)
            elif key in ("bookmark", "reaction"):
                keys = {"id", "on"} if key == "bookmark" else {"id", "on", "emoji"}
                valid = (
                    isinstance(value, dict)
                    and value.keys() == keys
                    and isinstance(value["on"], bool)
                    and isinstance(value["id"], str)
                )
                if valid:
                    ids.add(value["id"])
                    if key == "reaction":
                        emoji = value["emoji"]
                        valid = isinstance(emoji, str) and 0 < len(emoji.strip()) <= len(emoji) <= 32
            else:
                valid = False
            if not valid:
                raise ValueError("Invalid metadata field.")
        anchors = {}
        if ids:
            target = await self._resolve(session)
        for mid in ids:
            message = await self._marked_message(target, mid)
            if not message or message["id"] != mid:
                raise ValueError("Invalid message.")
            anchors[mid] = _anchor(message)
        receipt = patch.get("readId")
        if patch.get("unread") is False and "readId" not in patch:
            page = await self.history(session)
            last = page["messages"][-1] if page["messages"] else None
            if last:
                anchors[last["id"]] = _anchor(last)
            patch = dict(patch, readId=last["id"] if last else None)
        if "readId" in patch and "unread" not in patch:
            patch = dict(patch, unread=False)
        # A new session can be titled before its first turn. Only merge
        # compression continuations, never a branch sharing the same parent.
        lineage = await self._store.aio.lineage.lineage(session)
        root = lineage[0] if lineage else session
        with self._db:
            self._db.execute("BEGIN IMMEDIATE")
            row = self._db.execute("SELECT state FROM metadata WHERE root=?", (root,)).fetchone()
            state = json.loads(row[0]) if row else {}
            # Hermes message row IDs increase on append. Do not let a slower
            # device move the shared receipt back. A manual mark-read (no
            # supplied receipt) still resets a stale marker after a rewind.
            if receipt and int(receipt) < int(state.get("readId") or 0):
                patch = {k: v for k, v in patch.items() if k not in ("readId", "unread")}
            for key, value in patch.items():
                if key == "bookmark":
                    _toggle(state.setdefault("bookmarks", []), value["id"], value["on"])
                elif key == "reaction":
                    reactions = state.setdefault("reactions", {})
                    items = reactions.setdefault(value["id"], [])
                    _toggle(items, value["emoji"], value["on"])
                    if not items:
                        del reactions[value["id"]]
                elif key in ("title", "folder"):
                    cleaned = self._scrub(value).strip()
                    if not cleaned:
                        state.pop(key, None)
                    else:
                        state[key] = cleaned
                else:
                    state[key] = value
            marked = {*state.get("bookmarks", []), *state.get("reactions", {}), state.get("readId")}
            state["_anchors"] = {
                mid: key
                for mid, key in (state.get("_anchors", {}) | anchors).items()
                if key and mid in marked
            }
            self._db.execute("INSERT OR REPLACE INTO metadata VALUES (?,?)", (root, json.dumps(state)))
        return {"session": session}
