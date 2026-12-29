"""Client-owned media and presentation links. Never open a caller-supplied file id as a path."""

import asyncio
import hashlib
import json
import mimetypes
import os
import re
import secrets
import sqlite3
import stat
import time
from contextlib import closing
from pathlib import Path, PureWindowsPath
from urllib.parse import unquote

MAX_BYTES = 32 * 1024 * 1024
MAX_IMAGE_BYTES = 25 * 1024 * 1024  # Hermes image.attach_bytes

_BINARY = "application/octet-stream"
_TEXT = {".txt", ".md", ".csv", ".tsv", ".json", ".log"}
_ARCHIVES = {".zip", ".xlsx", ".docx", ".pptx", ".odt", ".ods", ".odp", ".apk"}
_SIGNATURES = {
    ".pdf": (b"%PDF-",), ".png": (b"\x89PNG\r\n\x1a\n",), ".jpg": (b"\xff\xd8\xff",),
    ".jpeg": (b"\xff\xd8\xff",), ".gif": (b"GIF87a", b"GIF89a"),
}
_SHARED = _ARCHIVES | set(_SIGNATURES) | {
    ".txt", ".md", ".csv", ".tsv", ".webp", ".webm", ".m4a", ".mp4", ".mov", ".oga", ".ogg",
    ".opus", ".wav", ".flac", ".mp3",
}


def _validate_name(name):
    if (not isinstance(name, str) or not name or name.startswith(".") or name.endswith(".")
            or name.strip() != name or not name.isprintable() or len(name.encode()) > 200
            or re.search(r'[/\\:"<>|?*]', name) or PureWindowsPath(name).is_reserved()):
        raise ValueError("Invalid filename")


def _type(name, data, voice):
    # Never echo a supplied Content-Type into download headers or use it to enable previews.
    ext = Path(name).suffix.lower()
    if ext == ".webm" and data.startswith(b"\x1aE\xdf\xa3") and b"webm" in data[:128]:
        return "audio/webm" if voice or b"V_" not in data[:4096] else "video/webm"
    if ext in {".m4a", ".mp4", ".mov"} and data[4:8] == b"ftyp":
        return "audio/mp4" if voice or ext == ".m4a" else "video/mp4"
    if ext in {".oga", ".ogg", ".opus"} and data.startswith(b"OggS\x00"):
        return "audio/ogg"
    if ext == ".wav" and data.startswith(b"RIFF") and data[8:12] == b"WAVE":
        return "audio/wav"
    if ext == ".flac" and data.startswith(b"fLaC"):
        return "audio/flac"
    if ext == ".mp3" and data.startswith((b"ID3", b"\xff\xfb", b"\xff\xf3", b"\xff\xf2")):
        return "audio/mpeg"
    if ext in _TEXT and b"\0" not in data:
        return "text/plain"
    if ext == ".webp" and data.startswith(b"RIFF") and data[8:12] == b"WEBP":
        return "image/webp"
    if ext == ".apk" and data.startswith(b"PK\x03\x04"):
        return "application/vnd.android.package-archive"
    if (ext in _ARCHIVES and data.startswith(b"PK\x03\x04")) or (
            ext in _SIGNATURES and data.startswith(_SIGNATURES[ext])):
        return mimetypes.guess_type("file" + ext)[0] or _BINARY
    return _BINARY


def _transcribe(path):
    # Lazy so a file-only companion can still run without the Hermes environment.
    try:
        from speech.transcription.transcriber import transcribe_audio

        result = transcribe_audio(str(path))
        text = result.get("transcript")
        if result.get("success") and isinstance(text, str) and text.strip():
            return text.strip()
    except Exception:
        # Backend errors can include credentials, request bodies or local paths.
        pass
    raise RuntimeError("Voice transcription unavailable")


# Hermes persists image/file directives and audio hints around the submitted caption.
# They are not authority to read the indicated paths.
_HINT = re.compile(
    r'(?<!\S)@(?:image|file):(?:"[^"\n]*"|`[^`\n]*`|\x27[^\x27\n]*\x27|\S+)'
    r'|\[(?:The user attached (?:an audio file at|a video at|an image):'
    r'|Examine it with the vision_analyze tool using image_url:|(?:Audio|Video) attached at:)[^\n\]]*\]'
    r'|^(?:\[Image\]|\[Audio\])$', re.M,
)


def _digest(text):
    return hashlib.sha256(_HINT.sub("", text).strip().replace("\r\n", "\n").encode()).digest()


# Only explicit assistant delivery tags and local Markdown destinations count.
_ARTIFACT = re.compile(
    r"""MEDIA:[ \t]*[\x60'"]?(?P<tag>/[^\n\r\x60'"*]{1,4096})[\x60'"]?"""
    r'|!?(?:\[(?P<label>[^\n\]]{0,256})\])\((?:sandbox:|file://)?(?P<link>/(?!/)[^\n)]{1,4096})\)',
    re.I,
)
_SENSITIVE = re.compile(r"(?:auth|credential|secret|password|token|private[-_]?key|id_rsa|cookie|config)", re.I)


def _open_artifact(path):
    # Walk by directory fd, including the configured prefix. Resolving and then
    # opening a path by name would permit a symlink swap between the two steps.
    flags = os.O_RDONLY | os.O_NOFOLLOW
    fd = os.open("/", flags | os.O_DIRECTORY)
    try:
        for part in path.parts[1:-1]:
            parent = fd
            fd = os.open(part, flags | os.O_DIRECTORY, dir_fd=parent)
            os.close(parent)
        return os.fdopen(os.open(path.name, flags | os.O_NONBLOCK, dir_fd=fd), "rb")
    finally:
        os.close(fd)


def _public(row):
    return {k: row[k] for k in ("id", "name", "type", "size", "transcript") if row[k] is not None}


class Media:
    def __init__(self, directory: Path):
        self.root = directory.resolve() / "media"
        self.root.mkdir(mode=0o700, parents=True, exist_ok=True)
        if self.root.is_symlink() or self.root.stat().st_mode & 0o077:
            raise PermissionError("Media storage must be private")
        # Dedicated output directories only. No default access to home or temp.
        self.roots = {}
        for value in os.environ.get("HERMES_CLIENTS_ARTIFACT_ROOTS", "").split(os.pathsep):
            root = Path(value)
            if root.anchor == "/" and root != Path("/") and ".." not in root.parts:
                self.roots[root] = hashlib.sha256(bytes(root)).digest()
        self.db = self.root / "index.sqlite"
        fd = os.open(self.db, os.O_CREAT | os.O_NOFOLLOW | os.O_RDWR, 0o600)
        os.close(fd)
        with closing(self._connect()) as db:
            db.executescript("""
                CREATE TABLE IF NOT EXISTS files (
                    id TEXT PRIMARY KEY, name TEXT, type TEXT, size INTEGER, transcript TEXT,
                    origin BLOB, source BLOB UNIQUE
                );
                CREATE TABLE IF NOT EXISTS links (
                    session TEXT, request TEXT, files TEXT, caption BLOB, created REAL, message TEXT,
                    PRIMARY KEY(session, request), UNIQUE(session, message)
                );
                CREATE INDEX IF NOT EXISTS pending ON links(session, caption) WHERE message IS NULL;
            """)

    def _connect(self):
        db = sqlite3.connect(self.db)
        db.row_factory = sqlite3.Row
        return db

    def _path(self, file_id, name):
        return self.root / (file_id + Path(name).suffix.lower())

    async def save(self, name: str, content_type: str, data: bytes, voice: bool) -> dict:
        return await asyncio.to_thread(self._save, name, data, voice)

    def _save(self, name, data, voice, origin=None, source=None):
        _validate_name(name)
        if not isinstance(data, bytes) or not 0 < len(data) <= MAX_BYTES:
            raise ValueError("Invalid upload size")
        content_type = _type(name, data, voice)
        if content_type.startswith("image/") and len(data) > MAX_IMAGE_BYTES:
            raise ValueError("Image too large")
        if voice and not content_type.startswith("audio/"):
            raise ValueError("Unsupported voice recording")
        if origin and content_type == _BINARY:
            raise ValueError("Unsupported artifact")
        if content_type == _BINARY and not name.endswith(".bin"):
            name += ".bin"
        file_id = secrets.token_hex(16)
        path = self._path(file_id, name)
        fd = os.open(path, os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o600)
        try:
            with os.fdopen(fd, "wb") as stream:
                stream.write(data)
            ref = dict(id=file_id, name=name, type=content_type, size=len(data),
                       transcript=_transcribe(path) if voice else None, origin=origin, source=source)
            with closing(self._connect()) as db, db:
                db.execute("INSERT INTO files VALUES (:id, :name, :type, :size, :transcript, :origin, :source)", ref)
            return _public(ref)
        except Exception:
            path.unlink(missing_ok=True)
            raise

    async def get(self, id: str) -> dict:
        return await asyncio.to_thread(self._get, id)

    def _get(self, file_id):
        with closing(self._connect()) as db:
            row = self._lookup(db, file_id)
            return dict(_public(row), path=str(self._path(file_id, row["name"])))

    def _lookup(self, db, file_id):
        if not isinstance(file_id, str) or not re.fullmatch(r"[0-9a-f]{32}", file_id):
            raise ValueError("Unknown file")
        row = db.execute("SELECT * FROM files WHERE id=?", (file_id,)).fetchone()
        if not row or (row["origin"] is not None and row["origin"] not in self.roots.values()):
            raise ValueError("Unknown file")
        try:
            info = self._path(file_id, row["name"]).lstat()
        except OSError:
            raise ValueError("Unknown file") from None
        if not stat.S_ISREG(info.st_mode) or info.st_nlink != 1 or info.st_size != row["size"]:
            raise ValueError("Unknown file")
        return row

    async def link(self, session: str, request_id: str, files: list[str], text: str) -> None:
        if files:
            await asyncio.to_thread(self._link, session, request_id, files, text)

    def _link(self, session, request_id, files, text):
        with closing(self._connect()) as db, db:
            for file_id in files:
                self._lookup(db, file_id)
            ids = json.dumps(list(dict.fromkeys(files)))
            caption = _digest(text)
            db.execute("INSERT OR IGNORE INTO links VALUES (?, ?, ?, ?, ?, NULL)",
                       (session, request_id, ids, caption, time.time()))
            prior = db.execute("SELECT files, caption FROM links WHERE session=? AND request=?",
                               (session, request_id)).fetchone()
            if tuple(prior) != (ids, caption):
                raise ValueError("Conflicting media receipt")

    async def decorate(self, session: str, messages: list[dict]) -> list[dict]:
        return await asyncio.to_thread(self._decorate, session, [dict(m) for m in messages])

    def _decorate(self, session, messages):
        # A send receipt has no canonical message id yet. Match newest-first once,
        # then pin the association so later pages and identical captions cannot steal it.
        with closing(self._connect()) as db, db:
            db.execute("BEGIN IMMEDIATE")
            for message in reversed(messages):
                if message["role"] != "user":
                    continue
                original = message["text"]
                if _HINT.search(original):
                    message["text"] = _HINT.sub("", original).strip() or "[Attachment]"
                if message.get("files"):
                    continue  # Native admissions take precedence over pending caption matches.
                key = (session, message["id"])
                row = db.execute("SELECT files FROM links WHERE session=? AND message=?", key).fetchone()
                if not row:
                    timestamp = message.get("time")
                    # Allow for submit latency, but not old copies when a send is still queued.
                    cutoff = timestamp + 60 if isinstance(timestamp, (int, float)) else time.time()
                    row = db.execute("""
                        SELECT rowid, files FROM links WHERE session=? AND message IS NULL
                        AND caption=? AND created<=? ORDER BY rowid DESC LIMIT 1
                    """, (session, _digest(original), cutoff)).fetchone()
                    if not row:
                        continue
                    db.execute("UPDATE links SET message=? WHERE rowid=?", (message["id"], row["rowid"]))
                refs = []
                for file_id in json.loads(row["files"]):
                    try:
                        refs.append(_public(self._lookup(db, file_id)))
                    except ValueError:
                        continue  # Missing media must not hide the rest of a conversation.
                message["files"] = refs
        for message in messages:
            if message["role"] == "assistant":
                self._artifacts(message)
        return messages

    def gateway_audio(self, references):
        """Snapshot retained native inputs only after checking the gateway's identity."""
        from gateway.session_ingress_media import native_inputs_store

        root = native_inputs_store()
        files = []
        with closing(self._connect()) as db:
            for ref in references[:16]:
                try:
                    path = Path(ref["path"])
                    digest, size = ref["sha256"], ref["size"]
                    ext = path.suffix.lower()
                    if (not root.is_absolute() or ".." in root.parts or path.parent.parent != root
                            or path.parent.name != digest or not re.fullmatch(r"[0-9a-f]{64}", digest)
                            or ext not in {".wav", ".mp3", ".m4a", ".ogg", ".oga", ".opus", ".flac", ".webm"}
                            or type(size) is not int or not 0 < size <= MAX_BYTES):
                        continue
                    source = hashlib.sha256(b"gateway-audio:" + digest.encode()).digest()
                    cached = db.execute("SELECT id FROM files WHERE source=?", (source,)).fetchone()
                    if not cached:
                        with _open_artifact(path) as stream:
                            info = os.fstat(stream.fileno())
                            if not stat.S_ISREG(info.st_mode) or info.st_nlink != 1 or info.st_size != size:
                                continue
                            data = stream.read(size + 1)
                        name = "voice" + ext
                        if (len(data) != size or hashlib.sha256(data).hexdigest() != digest
                                or not _type(name, data, False).startswith("audio/")):
                            continue
                        try:
                            files.append(self._save(name, data, False, source=source))
                            continue
                        except sqlite3.IntegrityError:
                            cached = db.execute("SELECT id FROM files WHERE source=?", (source,)).fetchone()
                    if cached:
                        files.append(_public(self._lookup(db, cached["id"])))
                except (KeyError, TypeError, ValueError, OSError):
                    continue  # Expired or invalid input must not hide its transcript.
        return files

    def _artifacts(self, message):
        refs = {}
        remaining = 16

        def replace(match):
            nonlocal remaining
            label = match["label"] or ""
            if "/" in label or "\\" in label:
                label = ""
            if remaining > 0 and self.roots:
                remaining -= 1
                raw = match["tag"] or unquote(match["link"])
                try:
                    ref = self._snapshot(Path(raw.rstrip(" .,;")))
                except (OSError, ValueError):
                    return label or "[File unavailable]"
                refs[ref["id"]] = ref
                return label
            return label or "[File unavailable]"

        message["text"] = _ARTIFACT.sub(replace, message["text"]).rstrip()
        if refs:
            message["files"] = list(refs.values())

    def _snapshot(self, path):
        _validate_name(path.name)
        root = next((p for p in self.roots if path.is_relative_to(p)), None)
        if (not root or path == root or path.is_relative_to(self.root)
                or path.suffix.lower() not in _SHARED
                or any(part.startswith(".") or _SENSITIVE.search(part) for part in path.relative_to(root).parts)):
            raise ValueError("File not shared")
        origin = self.roots[root]
        with _open_artifact(path) as stream, closing(self._connect()) as db:
            info = os.fstat(stream.fileno())
            if not stat.S_ISREG(info.st_mode) or info.st_nlink != 1 or not 0 < info.st_size <= MAX_BYTES:
                raise ValueError("File not shared")
            # Cache by identity and version, not just by path. HTTP and the gateway
            # only ever see a private snapshot, never the mutable source path.
            source = hashlib.sha256(origin + bytes(path) + str((info.st_dev, info.st_ino, info.st_ctime_ns,
                                                               info.st_size)).encode()).digest()
            row = db.execute("SELECT id FROM files WHERE source=?", (source,)).fetchone()
            if not row:
                data = stream.read(MAX_BYTES + 1)
                if len(data) != info.st_size or os.fstat(stream.fileno()).st_ctime_ns != info.st_ctime_ns:
                    raise ValueError("File changed")
                try:
                    return self._save(path.name, data, False, origin, source)
                except sqlite3.IntegrityError:  # Another refresh cached this version first.
                    row = db.execute("SELECT id FROM files WHERE source=?", (source,)).fetchone()
                    if not row:
                        raise
            return _public(self._lookup(db, row["id"]))
