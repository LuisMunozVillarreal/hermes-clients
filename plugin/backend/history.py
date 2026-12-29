"""Read-only Webapp session history. Hermes Clients owns only presentation metadata."""

import asyncio
import hashlib
import json
import re
import sqlite3
import time
from functools import lru_cache
from pathlib import Path

from .discord_archive import DiscordArchive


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
        'MAX_ITERATIONS_SUMMARY_REQUEST', 'COMPRESSION_CONTINUATION_USER_CONTENT',
        '_LEGACY_COMPRESSION_CONTINUATION_USER_CONTENT', '_CODEX_INCOMPLETE_NUDGE', '_CODEX_ACK_CONTINUATION_NUDGE',
        '_DEGENERATE_FINAL_NUDGE', '_DROPPED_TOOLCALL_NUDGE_CONTENT',
        '_EMPTY_TOOL_RESPONSE_NUDGE', '_LENGTH_CONTINUATION_NETWORK_STUB',
        '_LEGACY_LENGTH_CONTINUATION_NETWORK_STUB', '_LENGTH_CONTINUATION_OUTPUT_LIMIT',
    )
    return frozenset(text for name in names if isinstance(text := getattr(turns, name, None), str))


def _is_recovery(text, *, clipped=False):
    # Only unwrap complete, known scaffolding. A clipped preview is just a
    # candidate: _checked_preview verifies the full row and its provenance.
    text = " ".join(text.split())
    for _ in range(4):
        if text in _recovery_notices() or (clipped and text and any(
            notice.startswith(text) for notice in _recovery_notices()
        )):
            return True
        speaker = re.match(r"\[[^\[\]]{1,80}\] ", text)
        if speaker:
            text = text[speaker.end():]
            continue
        for start, end in (("```", "```"), ("[System:", "]"), (">", ""),
                           ("<system-reminder>", "</system-reminder>"), ("<system>", "</system>")):
            if text.startswith(start) and (clipped or text.endswith(end)):
                text = text[len(start):].removesuffix(end).strip()
                break
        else:
            return False
    return False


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
    if row["role"] == "user" and not getattr(record, 'platform_message_id', None) and _is_recovery(raw):
        return None
    text = scrub(raw)
    if not text.strip() and not names:
        return None
    message = {"id": str(row["id"]), "role": row["role"], "text": text, "time": row.get("timestamp")}
    if names:
        message["toolCalls"] = names
    return message


def _acknowledge(message, admission):
    # Execution receipts, not delivery confirmations or Discord reactions.
    if admission.status == "queued" and admission.outcome is None:
        message["acknowledgement"] = "queued"
    elif admission.status == "started" and admission.outcome is None:
        message["acknowledgement"] = "processing"
    elif admission.status == "terminal" and admission.outcome in ("completed", "failed"):
        message["acknowledgement"] = admission.outcome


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


def _thread_id(row):
    origin = row.origin or {}
    if origin.get("platform", "discord") != "discord":
        return None
    # Organic routes repeat the thread ID; older handoffs used its parent
    # in the first slot. A group key's last component can instead be a user.
    route = re.fullmatch(r"agent:[^:]+:discord:thread:[^:]+:(\d+)(?::[^:]+)?", row.session_key or "")
    candidates = (row.thread_id, origin.get("thread_id"), route and route[1])
    ids = {str(value) for value in candidates if value}
    if not ids and (row.chat_type or origin.get("chat_type")) == "thread":
        ids = {str(row.chat_id or origin.get("chat_id"))}
    if len(ids) == 1:
        value = ids.pop()
        if re.fullmatch(r"[1-9][0-9]{0,19}", value):
            return value
    return None


class _Chat:
    """One or more independent DISPLAY lineages, newest generation first."""

    def __init__(self, entries, thread_id):
        self.entries = sorted(entries, key=lambda e: e.session.started_at, reverse=True)
        self.thread_id = thread_id
        self.tip = self.entries[0].session.session_id
        self.roots = [e.lineage_root_id or e.session.session_id for e in self.entries]
        self.aliases = {e.session.session_id for e in entries}
        for entry in entries:
            if entry.lineage_root_id:
                self.aliases.update(entry.lineage_ids)
                self.aliases.add(entry.lineage_root_id)

    @property
    def discord_parent(self):
        # Newer generations can lack routing metadata that the starter has.
        for entry in self.entries:
            parent = str((entry.session.origin or {}).get("parent_chat_id") or "")
            if re.fullmatch(r"[1-9][0-9]{0,19}", parent) and parent != self.thread_id:
                return parent
        return None

    def discord_title(self, live):
        # Auto-thread names are captured before the conversation is titled.
        # Prefer the current Discord name; never replace a title with a stub.
        def useful(name):
            return isinstance(name, str) and name.strip().casefold() not in ("", "hermes")

        if useful(live):
            return live
        initial = None
        for entry in self.entries:
            row = entry.session
            origin = row.origin or {}
            path = origin.get("chat_name") or row.display_name
            if isinstance(path, str):
                name = path.split(" / ", 2)[-1].strip()
                if useful(name) and name != origin.get("auto_thread_initial_name"):
                    return name
                if useful(name) and not initial:
                    initial = name
            if useful(row.title):
                return row.title
        return initial

    def state(self, states):
        # Before grouping, each generation could have its own marks. Keep
        # all marks and prefer the newest explicit setting for scalar fields.
        merged = {}
        for root in reversed(self.roots):
            for key, value in states.get(root, {}).items():
                if key in ("_anchors", "reactions"):
                    merged.setdefault(key, {}).update(value)
                elif key == "bookmarks":
                    merged.setdefault(key, []).extend(value)
                else:
                    merged[key] = value
        return merged

    @property
    def root(self):
        return self.roots[-1]


class History:
    def __init__(self, authority, directory: Path):
        from gateway.session_persistence import authority_persistence

        # Webapp owns this profile's store. Only close our presentation DB.
        self._store = authority_persistence(authority)
        if self._store is None:
            raise RuntimeError("History unavailable.")
        self._discord = DiscordArchive(authority)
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
        await self._discord.close()
        self._db.close()

    async def sessions(self, query="", scope="all", session=""):
        if not isinstance(query, str) or scope not in ("all", "title", "message"):
            raise ValueError("Invalid search.")
        needle = query.strip().casefold()
        rows = await self._rows()
        parents = {chat.thread_id: chat.discord_parent for chat in rows if chat.thread_id}
        archive = await self._discord.statuses(parents)
        states = {
            key: json.loads(value) for key, value in self._db.execute("SELECT root, state FROM metadata")
        }
        sessions = []
        chats = {}
        for chat in rows:
            if session and session not in chat.aliases:
                continue
            chats[chat.tip] = chat
            root, row = chat.root, chat.entries[0]
            state = chat.state(states)
            item = self._session(row) | state
            if chat.thread_id:
                item["threadId"] = chat.thread_id
                if chat.thread_id in archive:
                    item["discordArchived"] = archive[chat.thread_id]
                if not state.get("title"):
                    name = chat.discord_title(self._discord.names.get(chat.thread_id))
                    if name:
                        item["title"] = self._scrub(name).strip() or item["title"]
            if (not row.session.title and not state.get("title") and row.preview
                    and item["title"] == self._scrub(row.preview).strip()):
                prefix = row.preview.removesuffix("...").strip()
                if prefix and _is_recovery(prefix, clipped=row.preview.endswith("...")):
                    item["title"] = await self._checked_preview(item["id"], prefix, item["title"])
            if (
                state.get("_anchors")
                or item["readId"]
                or item["unread"]
                or (item["updated"] or 0) >= self._since
            ):
                await self._unread(item, chat, root, state)
            item["closed"] = row.session.archived or item["closed"]
            item.pop("_anchors", None)
            sessions.append(item)
        matches = []
        if needle and scope != "title":
            # No global body endpoint. Bound the number of live transcript
            # pages; don't build a second copy or index of private messages.
            for start in range(0, len(sessions), 4):
                batch = sessions[start : start + 4]
                for hits in await asyncio.gather(*(self._find(chats[s["id"]], needle) for s in batch)):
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
        for entry in target.entries:
            record = await self._store.aio.messages.read_display_message(
                entry.session.session_id, int(mid), include_lineage=True,
            )
            if record is not None:
                return _message(record, self._scrub)
        return None

    async def _restore_marks(self, session, root, state):
        # In-place compaction can clone the carried tail under new row IDs.
        # Only rebind vanished IDs to a unique, exact timestamp + role +
        # content match within this same chat. Leave ambiguity alone.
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

    async def _unread(self, item, chat, root, state):
        # Hermes list rows have activity times but no last visible message id;
        # raw message_count includes tools, hidden rows and compaction carriers.
        sid = item["id"]

        message_count = tuple((e.session.session_id, e.session.message_count, e.last_active) for e in chat.entries)

        def version():
            return (item["updated"], message_count, item["readId"], tuple(state.get("_anchors", {})))

        if sid not in self._tails or self._tails[sid][0] != version():
            if state.get("_anchors"):
                await self._restore_marks(chat, root, state)
                item.update(state)
            last, count, first = await self._since_marker(chat, item["readId"])
            self._tails[sid] = (version(), last, count, first)
        _, item["lastId"], count, item["firstUnreadId"] = self._tails[sid]
        if item["unread"] and not count:
            # Expose the manual unread override without losing the real
            # watermark used when subsequent messages arrive.
            item["readId"] = None
        item["unread"] = max(count, int(item["unread"]))

    async def _since_marker(self, session, marker):
        last, count, first = None, 0, None
        async for page in self._pages(session):
            for message in reversed(page["messages"]):
                last = last or message["id"]
                if marker == message["id"] or (not marker and (message["time"] or 0) < self._since):
                    return last, count, first
                if message["role"] == "assistant" and not message.get("toolCalls"):
                    count += 1
                    first = message["id"]
        return last, count, first

    async def _find(self, session, needle):
        hits = []
        async with self._search_gate:
            async for page in self._pages(session, limit=500):
                for message in reversed(page["messages"]):
                    text = message["text"]
                    index = text.casefold().find(needle)
                    if index >= 0:
                        excerpt = text[max(0, index - 80) : index + len(needle) + 120]
                        hits.append({"session": session.tip, "id": message["id"], "text": excerpt})
        return hits

    async def _resolve(self, session):
        if isinstance(session, _Chat):
            return session
        _validate_session(session)
        for chat in await self._rows():
            if session in chat.aliases:
                return chat
        raise ValueError("Unknown conversation.")

    async def _rows(self):
        from persistence.conversation.sessions import SessionOrder, SessionQuery, SessionWindow

        # A single unbounded listing includes pins outside the recency window
        # without appending the same backfilled pins to every page.
        entries = await self._store.aio.sessions.list_sessions(
            SessionQuery(order=SessionOrder.LAST_ACTIVE, include_pinned=True, include_archived=True),
            SessionWindow(limit=None), compact_rows=True,
        )
        groups = {}
        for entry in entries:
            row = entry.session
            if row.hidden or row.model_config.get("_delegate_from") is not None:
                continue
            if row.source == "discord":
                thread = _thread_id(row)
                if not thread or row.branched_from:
                    continue
                key = (thread, None)
            else:
                source = row.created_source if row.source == "local" else row.source
                if source not in ("gui", "desktop", "cli", "tui"):
                    continue
                key = (None, row.session_id)
            groups.setdefault(key, []).append(entry)
        return [_Chat(group, thread) for (thread, _), group in groups.items()]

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
            "firstUnreadId": None,
            "bookmarks": [],
            "reactions": {},
        }

    async def _gateway_message(self, owner, row, message):
        from gateway.session_operator import is_viewer_input
        from .media import Media

        # Native Discord rows carry a provider ID (the request ID). For
        # prompt.submit, even on a Discord route, session_ingress instead
        # writes the admission ID (uuid4().hex). Check the client stamp too
        # when present. Never use a client-chosen ID alone as provenance.
        inbound = str(row.platform_message_id)
        submission = (row.display_metadata or {}).get("submission_id")
        if submission is not None and not isinstance(submission, str):
            return []
        viewer = submission is not None or re.fullmatch(r"[0-9a-f]{32}", inbound)
        # SessionAuthority.logical_owner is this compression root, not the
        # tip or any other generation grouped under the same Discord thread.
        records = await self._store.aio.call(
            self._store.admissions.match, session_id=owner, request_id=submission if viewer else inbound,
            admission_id=inbound if viewer else None,
        )
        if len(records) != 1 or records[0].target_session_id != owner:
            return []
        record = records[0]
        if viewer:
            if is_viewer_input({"request_id": record.request_id, "payload": record.payload}):
                _acknowledge(message, record)
            return []
        if not record.principal_id.startswith("messaging:"):
            return []
        envelope = record.payload.get("native_text_v1")
        if not isinstance(envelope, dict) or "automation" in envelope:
            return []
        event = envelope.get("event")
        if not isinstance(event, dict) or str(event.get("message_id") or "") != inbound:
            return []
        _acknowledge(message, record)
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
        chat = await self._resolve(session)
        cursor = None
        index = 0
        if before:
            # A boundary token starts an older generation. Within each one
            # retain Hermes's opaque cursor, including pre-grouping links.
            if before.startswith("previous."):
                tag = before.removeprefix("previous.")
            else:
                cursor = TranscriptCursor.decode(before)
                tag = cursor.lineage_tag
            tags = [TranscriptCursor.lineage_tag_for(root) for root in chat.roots]
            if tag not in tags:
                raise ValueError("Invalid history cursor.")
            index = tags.index(tag)
        while True:
            target = chat.entries[index].session.session_id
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
                    if files := await self._gateway_message(chat.roots[index], row, message):
                        message["files"] = files
                messages.append(message)
            token = cursor.encode() if cursor else None
            if not cursor and index + 1 < len(chat.entries):
                index += 1
                token = "previous." + TranscriptCursor.lineage_tag_for(chat.roots[index])
            if messages or not token:
                yield {"session": chat.tip, "messages": messages, "before": token}
            if not token:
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
        target = await self._resolve(session)
        for mid in ids:
            message = await self._marked_message(target, mid)
            if not message or message["id"] != mid:
                raise ValueError("Invalid message.")
            anchors[mid] = _anchor(message)
        receipt = patch.get("readId")
        if patch.get("unread") is False and "readId" not in patch:
            page = await anext(self._pages(target))
            last = page["messages"][-1] if page["messages"] else None
            if last:
                anchors[last["id"]] = _anchor(last)
            patch = dict(patch, readId=last["id"] if last else None)
        if "readId" in patch and "unread" not in patch:
            patch = dict(patch, unread=False)
        root = target.root
        with self._db:
            self._db.execute("BEGIN IMMEDIATE")
            states = {}
            for key in target.roots:
                row = self._db.execute("SELECT state FROM metadata WHERE root=?", (key,)).fetchone()
                if row:
                    states[key] = json.loads(row[0])
            state = target.state(states)
            # Consolidate legacy presentation metadata only on explicit edit,
            # atomically with the new state so clearing a field stays cleared.
            self._db.executemany("DELETE FROM metadata WHERE root=?", [(k,) for k in states if k != root])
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
