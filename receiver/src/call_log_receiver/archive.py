"""Append-preserving archive. SQLite receipts and records commit together."""
from __future__ import annotations

from contextlib import contextmanager
import hashlib
import json
import os
from pathlib import Path
import sqlite3
from typing import Literal
import uuid
from datetime import datetime, timezone

from fastapi import Depends, FastAPI, Header, HTTPException
from pydantic import BaseModel, ConfigDict, Field, StrictBool, StrictInt, StrictStr, model_validator


class StrictModel(BaseModel):
    model_config = ConfigDict(extra="forbid")


class RecordContent(StrictModel):
    category: Literal["calls", "sms"]
    timestamp: StrictInt = Field(ge=0)
    address: StrictStr | None
    label: StrictStr | None
    direction: Literal["incoming", "outgoing", "missed", "unsent", "other"]
    duration: StrictInt | None = Field(default=None, ge=0)
    body: StrictStr | None = None
    state: Literal["inbox", "sent", "draft", "outbox", "failed", "queued", "other"] | None = None
    read: StrictBool | None = None
    delivery_status: StrictInt | None = None

    @model_validator(mode="after")
    def category_contract(self):
        if self.category == "sms":
            expected = {"inbox": "incoming", "draft": "unsent", "other": "other"}.get(self.state or "", "outgoing")
            if self.state is None or self.body is None or self.read is None or self.delivery_status is None or self.direction != expected:
                raise ValueError("invalid SMS state")
        elif self.duration is None or any(v is not None for v in (self.body, self.state, self.read, self.delivery_status)):
            raise ValueError("invalid call state")
        return self


class Identity(StrictModel):
    source_id: StrictStr = Field(min_length=1, max_length=240, pattern=r"^[A-Za-z0-9:._-]+$")
    revision: StrictStr = Field(pattern=r"^[a-f0-9]{64}$")


class Observation(Identity):
    content: StrictStr = Field(max_length=1_000_000)
    expected_revision: StrictStr | None = Field(pattern=r"^[a-f0-9]{64}$")


class Manifest(StrictModel):
    archive_id: StrictStr
    records: list[Identity] = Field(max_length=128)


class Batch(StrictModel):
    archive_id: StrictStr
    batch_id: StrictStr = Field(min_length=1, max_length=160, pattern=r"^[A-Za-z0-9:._-]+$")
    records: list[Observation] = Field(max_length=128)


# SQLite matches expression indexes by syntax. Share the expressions between
# the index (built once for existing records) and both cursor lookups.
_DEVICE = "substr(source_id, 1, instr(source_id, ':') - 1)"
_TIMESTAMP = "json_extract(content, '$.timestamp')"
_ROW_ID = "CAST(substr(source_id, instr(source_id, ':') + length(category) + 2) AS INTEGER)"
# Round-trip the source ID so CAST cannot turn a malformed legacy ID into a cursor.
_CURSOR_RECORD = f"""
    typeof({_TIMESTAMP}) = 'integer' AND
    source_id = {_DEVICE} || ':' || category || ':' || {_ROW_ID} ||
        CASE WHEN category = 'calls' THEN ':' || {_TIMESTAMP} ELSE '' END
"""
_LATEST = f"""
    SELECT {_TIMESTAMP}, {_ROW_ID} FROM records
    WHERE {_DEVICE} = ? AND category = ? AND {_CURSOR_RECORD}
    ORDER BY {_TIMESTAMP} DESC, {_ROW_ID} DESC LIMIT 1
"""


class Archive:
    def __init__(self, path: Path, environment: str):
        self.path = path
        self.environment = environment
        path.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
        fd = os.open(path, os.O_CREAT | os.O_RDWR | os.O_NOFOLLOW, 0o600)
        os.close(fd)
        os.chmod(path, 0o600)
        with self.connect() as db:
            db.executescript("""
                CREATE TABLE IF NOT EXISTS metadata (key TEXT PRIMARY KEY, value TEXT NOT NULL);
                CREATE TABLE IF NOT EXISTS records (
                    source_id TEXT PRIMARY KEY, revision TEXT NOT NULL, content TEXT NOT NULL,
                    category TEXT NOT NULL, hint TEXT NOT NULL, ambiguity INTEGER NOT NULL DEFAULT 0);
                CREATE INDEX IF NOT EXISTS record_hint ON records(hint);
                CREATE TABLE IF NOT EXISTS receipts (
                    batch_id TEXT PRIMARY KEY, digest TEXT NOT NULL, response TEXT NOT NULL);
            """)
            db.execute("INSERT OR IGNORE INTO metadata VALUES ('archive_id', ?)", (str(uuid.uuid4()),))
            db.execute("INSERT OR IGNORE INTO metadata VALUES ('environment', ?)", (environment,))
            metadata = dict(db.execute("SELECT key, value FROM metadata"))
            if metadata["environment"] != environment:
                raise ValueError("archive environment mismatch")
            self.archive_id = metadata["archive_id"]
            db.execute(f"""CREATE INDEX IF NOT EXISTS record_latest ON records(
                {_DEVICE}, category, {_TIMESTAMP} DESC, {_ROW_ID} DESC)
                WHERE {_CURSOR_RECORD}""")

    @contextmanager
    def connect(self):
        db = sqlite3.connect(self.path, timeout=15)
        try:
            db.execute("PRAGMA synchronous=FULL")
            with db:
                yield db
        finally:
            db.close()

    def latest(self, device: str):
        result = {}
        with self.connect() as db:
            db.execute("BEGIN")
            for category in ("calls", "sms"):
                row = db.execute(_LATEST, (device, category)).fetchone()
                result[category] = {"timestamp": row[0], "id": row[1]} if row else None
        return result

    def records_summary(self):
        digest = hashlib.sha256()
        ambiguous_count = 0
        with self.connect() as db:
            rows = db.execute("SELECT source_id, revision, ambiguity FROM records ORDER BY source_id COLLATE BINARY")
            for source_id, revision, ambiguity in rows:
                digest.update(f"{source_id}\t{revision}\n".encode("utf-8"))
                ambiguous_count += bool(ambiguity)
        return {"records_digest": digest.hexdigest(), "ambiguous_count": ambiguous_count}

    def check_archive(self, archive_id):
        if archive_id != self.archive_id:
            raise HTTPException(409, "archive changed")

    def reconcile(self, manifest: Manifest):
        self.check_archive(manifest.archive_id)
        with self.connect() as db:
            db.execute("BEGIN")
            result = []
            for item in manifest.records:
                row = db.execute("SELECT revision, ambiguity FROM records WHERE source_id=?", (item.source_id,)).fetchone()
                result.append({"source_id": item.source_id, "revision": row[0] if row else None,
                               "present": bool(row and row[0] == item.revision),
                               "ambiguous": bool(row and row[1])})
            return {"archive_id": self.archive_id, "records": result}

    def accept(self, batch: Batch):
        self.check_archive(batch.archive_id)
        if len({r.source_id for r in batch.records}) != len(batch.records):
            raise HTTPException(422, "duplicate record identity")
        digest = hashlib.sha256(batch.model_dump_json().encode()).hexdigest()
        with self.connect() as db:
            db.execute("BEGIN IMMEDIATE")
            receipt = db.execute("SELECT digest, response FROM receipts WHERE batch_id=?", (batch.batch_id,)).fetchone()
            if receipt:
                if receipt[0] != digest:
                    raise HTTPException(409, "batch identity reused")
                return json.loads(receipt[1])
            accepted = []
            for item in batch.records:
                if hashlib.sha256(item.content.encode()).hexdigest() != item.revision:
                    raise HTTPException(422, "invalid revision")
                try:
                    content = RecordContent.model_validate_json(item.content)
                except ValueError:
                    raise HTTPException(422, "invalid record") from None
                row = db.execute("SELECT revision FROM records WHERE source_id=?", (item.source_id,)).fetchone()
                if row and row[0] != item.revision and row[0] != item.expected_revision:
                    raise HTTPException(409, "reconcile required")
                if not row and item.expected_revision is not None:
                    raise HTTPException(409, "reconcile required")
                # This hint only flags uncertainty. It NEVER establishes identity or merges rows.
                hint = hashlib.sha256(json.dumps([content.category, content.timestamp, content.address]).encode()).hexdigest()
                # SMS providers can assign a new row and timestamp when sending a draft.
                # Equal content is only an uncertainty signal, never a deduplication key.
                candidates = db.execute("""SELECT source_id FROM records WHERE source_id!=? AND
                    (hint=? OR (?='sms' AND category='sms' AND json_extract(content, '$.body')=?
                    AND json_extract(content, '$.address') IS ?))""",
                    (item.source_id, hint, content.category, content.body, content.address)).fetchall()
                ambiguous = bool(candidates)
                db.execute("""INSERT INTO records(source_id, revision, content, category, hint, ambiguity)
                    VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT(source_id) DO UPDATE SET
                    revision=excluded.revision, content=excluded.content, hint=excluded.hint,
                    ambiguity=MAX(records.ambiguity, excluded.ambiguity)""",
                    (item.source_id, item.revision, item.content, content.category, hint, int(ambiguous)))
                if ambiguous:
                    db.executemany("UPDATE records SET ambiguity=1 WHERE source_id=?", candidates)
                accepted.append({"source_id": item.source_id, "revision": item.revision,
                                 "ambiguous": bool(db.execute("SELECT ambiguity FROM records WHERE source_id=?", (item.source_id,)).fetchone()[0])})
            for acknowledgement in accepted:
                acknowledgement["ambiguous"] = bool(db.execute("SELECT ambiguity FROM records WHERE source_id=?",
                    (acknowledgement["source_id"],)).fetchone()[0])
            response = {"archive_id": self.archive_id, "batch_id": batch.batch_id,
                        "acknowledged_at": datetime.now(timezone.utc).isoformat(), "accepted": accepted}
            db.execute("INSERT INTO receipts VALUES (?, ?, ?)", (batch.batch_id, digest, json.dumps(response)))
            return response


def install_archive(app: FastAPI, authorize, path: Path, environment: str):
    if environment not in ("production", "sandbox"):
        raise ValueError("invalid archive environment")
    archive = Archive(path, environment)

    def environment_guard(x_bridge_environment: str | None = Header(default=None), _: None = Depends(authorize)):
        if x_bridge_environment != environment:
            raise HTTPException(403, "wrong environment")

    @app.get("/archive", dependencies=[Depends(environment_guard)])
    def identity(x_bridge_device: str | None = Header(default=None, pattern=r"^[A-Za-z0-9._-]+$")):
        details = archive.records_summary() if x_bridge_device is None else {"latest": archive.latest(x_bridge_device)}
        return {"archive_id": archive.archive_id, "environment": environment, "max_batch": 128, **details}

    @app.post("/reconcile", dependencies=[Depends(environment_guard)])
    def reconcile(manifest: Manifest):
        return archive.reconcile(manifest)

    @app.post("/batches", dependencies=[Depends(environment_guard)])
    def accept(batch: Batch):
        return archive.accept(batch)
