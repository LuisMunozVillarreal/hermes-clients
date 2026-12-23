from __future__ import annotations

import asyncio
import json
import logging
import secrets
import socket
from http.server import BaseHTTPRequestHandler, HTTPServer
from threading import Event, Thread
from types import SimpleNamespace

import pytest
from fastapi.testclient import TestClient

from call_log_receiver.main import ConfigError, build_app

ARCHIVE = secrets.token_urlsafe(32)
VOICE = secrets.token_urlsafe(32)
PLUGIN = secrets.token_urlsafe(32)
CONFIG = {
    "VOICE_NOTE_TOKEN": VOICE,
    "VOICE_NOTE_PLUGIN_TOKEN": PLUGIN,
    "VOICE_NOTE_PLUGIN_PORT": "8765",
}
NOTE = "c70a3cde-686b-46e2-839d-5c543dac5914"
PATH = f"/voice-notes/{NOTE}"
THREAD = "1234567890123456789"
LIMIT = 8 * 1024 * 1024
ACK = {"id": NOTE, "thread_id": THREAD}
HEADERS = {"Authorization": f"Bearer {VOICE}", "Content-Type": "audio/mp4"}
AUDIO = b"\x00\x00\x00\x18ftypM4A \x00\x00\x00\x00M4A isomPRIVATE_AUDIO"


@pytest.fixture
def configured(monkeypatch):
    for key, value in CONFIG.items():
        monkeypatch.setenv(key, value)


def test_off_by_default(monkeypatch, tmp_path):
    for key in CONFIG:
        monkeypatch.delenv(key, raising=False)
    with TestClient(build_app(ARCHIVE, tmp_path / "unused")) as client:
        assert client.post(PATH).status_code == 404


@pytest.mark.parametrize("key", CONFIG)
@pytest.mark.parametrize("value", [None, ""])
def test_partial_config_fails_closed(configured, monkeypatch, tmp_path, key, value):
    if value is None:
        monkeypatch.delenv(key)
    else:
        monkeypatch.setenv(key, value)
    with pytest.raises(ConfigError):
        build_app(ARCHIVE, tmp_path / "unused")


@pytest.mark.parametrize("key", ["VOICE_NOTE_TOKEN", "VOICE_NOTE_PLUGIN_TOKEN"])
@pytest.mark.parametrize(
    "value",
    [ARCHIVE, "x" * 31, "x" * 4097, VOICE + " ", PLUGIN + ":", VOICE + "é"],
    ids=["archive", "short", "long", "space", "colon", "unicode"],
)
def test_bad_secret_rejected_without_disclosure(
    configured, monkeypatch, tmp_path, key, value
):
    monkeypatch.setenv(key, value)
    with pytest.raises(ConfigError) as error:
        build_app(ARCHIVE, tmp_path / "unused")
    assert value not in str(error.value)


def test_reused_secret_rejected(configured, monkeypatch, tmp_path):
    monkeypatch.setenv("VOICE_NOTE_PLUGIN_TOKEN", VOICE)
    with pytest.raises(ConfigError):
        build_app(ARCHIVE, tmp_path / "unused")


@pytest.mark.parametrize(
    "value",
    [
        "0",
        "65536",
        "-1",
        " 42",
        "1_234",
        "９９",
        "80@host",
        pytest.param("8" * 5000, id="oversize"),
    ],
)
def test_invalid_port_rejected(configured, monkeypatch, tmp_path, value):
    monkeypatch.setenv("VOICE_NOTE_PLUGIN_PORT", value)
    with pytest.raises(ConfigError):
        build_app(ARCHIVE, tmp_path / "unused")


@pytest.fixture
def plugin(configured, monkeypatch):
    reply = SimpleNamespace(
        calls=[],
        status=200,
        body=json.dumps(ACK).encode(),
        headers={"Content-Type": "application/json; charset=utf-8"},
    )

    class Handler(BaseHTTPRequestHandler):
        def do_POST(self):
            body = self.rfile.read(int(self.headers["Content-Length"]))
            reply.calls.append((self.path, self.headers, body))
            self.send_response(reply.status)
            for name, value in reply.headers.items():
                self.send_header(name, value)
            self.end_headers()
            if gate := getattr(reply, "hold_body", None):
                gate.wait(timeout=2)
                return
            self.wfile.write(reply.body)

        def log_message(self, format, *args):
            pass

    with HTTPServer(("127.0.0.1", 0), Handler) as server:
        reply.server_port = server.server_port
        monkeypatch.setenv("VOICE_NOTE_PLUGIN_PORT", str(server.server_port))
        thread = Thread(target=server.serve_forever, args=(0.01,))
        thread.start()
        try:
            yield reply
        finally:
            server.shutdown()
            thread.join()


@pytest.fixture
def client(plugin, tmp_path):
    with TestClient(
        build_app(ARCHIVE, tmp_path / "unused"), follow_redirects=False
    ) as client:
        yield client


def test_forwards_each_attempt_privately_and_returns_ack(
    client, plugin, tmp_path, monkeypatch, caplog
):
    monkeypatch.setenv("HTTP_PROXY", "http://127.0.0.1:1")
    monkeypatch.setenv("NO_PROXY", "")
    caplog.set_level(logging.INFO)
    for _ in range(2):
        response = client.post(
            PATH, headers={**HEADERS, "Cookie": "private=1"}, content=AUDIO
        )
        assert response.status_code == 200
        assert response.json() == ACK
    assert len(plugin.calls) == 2
    for path, headers, body in plugin.calls:
        assert path == PATH
        assert headers["Host"] == f"127.0.0.1:{plugin.server_port}"
        assert headers["Content-Type"] == "audio/mp4"
        assert headers.get_all("Authorization") == [f"Bearer {PLUGIN}"]
        assert "Cookie" not in headers
        assert body == AUDIO
    assert {p.name for p in tmp_path.iterdir()} == {"unused"}
    for private in (VOICE, PLUGIN, ARCHIVE, "PRIVATE_AUDIO", THREAD, "127.0.0.1"):
        assert private not in caplog.text


@pytest.mark.parametrize(
    "credentials", [[], [ARCHIVE], [PLUGIN], [VOICE, PLUGIN], [VOICE, VOICE]]
)
def test_only_single_voice_credential_authorized(client, plugin, credentials):
    headers = [("Authorization", f"Bearer {token}") for token in credentials]
    response = client.post(PATH, headers=headers, content=AUDIO)
    assert response.status_code == 401
    assert response.json() == {"detail": "unauthorized"}
    assert not plugin.calls


def test_archive_credential_boundary(configured, tmp_path):
    app = build_app(ARCHIVE, tmp_path / "archive.sqlite")
    with TestClient(app) as client:
        for token in (VOICE, PLUGIN, ARCHIVE):
            for method, path in (("GET", "/archive"), ("POST", "/batches"), ("POST", "/reconcile")):
                headers = {
                    "Authorization": f"Bearer {token}",
                    "X-Bridge-Environment": "production",
                }
                response = client.request(method, path, headers=headers)
                if token != ARCHIVE:
                    assert response.status_code == 401
                elif method == "GET":
                    assert response.status_code == 200
                else:
                    assert response.status_code != 401


@pytest.mark.parametrize(
    "suffix", [NOTE.upper(), NOTE.replace("-", ""), "bad", NOTE + "/", "%63" + NOTE[1:]]
)
def test_canonical_id_only_without_redirect(client, plugin, suffix):
    response = client.post(f"/voice-notes/{suffix}", headers=HEADERS, content=AUDIO)
    assert response.status_code == 400
    assert not plugin.calls


@pytest.mark.parametrize(
    "media",
    [
        None,
        "audio/mpeg",
        "application/json",
        "multipart/form-data",
        "audio/mp4; codecs=avc1",
    ],
)
def test_requires_raw_audio_mp4(client, plugin, media):
    headers = {"Authorization": HEADERS["Authorization"]}
    if media:
        headers["Content-Type"] = media
    assert client.post(PATH, headers=headers, content=AUDIO).status_code == 415
    assert not plugin.calls


@pytest.mark.parametrize(
    ("extra", "status"),
    [
        (("Content-Type", "audio/mp4"), 415),
        (("Content-Encoding", "gzip"), 415),
        (("Content-Length", "-1"), 400),
        (("Content-Length", "no"), 400),
        (("Content-Length", "1"), 400),
        pytest.param(("Content-Length", "9" * 5000), 413, id="oversize"),
    ],
)
def test_rejects_bad_headers(client, plugin, extra, status):
    response = client.post(PATH, headers=[*HEADERS.items(), extra], content=AUDIO)
    assert response.status_code == status
    assert not plugin.calls


def test_empty_audio(client, plugin):
    assert client.post(PATH, headers=HEADERS, content=b"").status_code == 400
    assert not plugin.calls


def test_exact_limit_forwarded(client, plugin):
    audio = AUDIO.ljust(LIMIT, b"x")
    assert client.post(PATH, headers=HEADERS, content=audio).status_code == 200
    assert plugin.calls[0][2] == audio


def send_chunks(app, headers, chunks):
    # TestClient coalesces request chunks. Drive ASGI to assert when reading stops.
    scope = {
        "type": "http",
        "method": "POST",
        "path": PATH,
        "query_string": b"",
        "headers": [(k.lower().encode(), v.encode()) for k, v in headers],
    }
    sent = []
    source = iter(chunks)

    async def receive():
        chunk = next(source, False)
        assert chunk is not False, "receiver read beyond rejection point"
        if chunk is None:
            return {"type": "http.disconnect"}
        return {"type": "http.request", "body": chunk, "more_body": True}

    async def send(message):
        sent.append(message)

    asyncio.run(app(scope, receive, send))
    return sent[0]["status"]


@pytest.mark.parametrize(
    ("headers", "status"),
    [
        ([("Content-Length", str(LIMIT + 1))], 401),
        ([*HEADERS.items(), ("Content-Length", str(LIMIT + 1))], 413),
        ([*HEADERS.items(), ("Content-Length", "1"), ("Content-Length", "2")], 400),
    ],
)
def test_early_rejection_without_body_reads(client, plugin, headers, status):
    assert send_chunks(client.app, headers, []) == status
    assert not plugin.calls


@pytest.mark.parametrize("extra", [[], [("Content-Length", "1")]])
def test_stream_stops_at_first_excess_even_with_false_length(client, plugin, extra):
    chunks = [AUDIO, bytes(LIMIT - len(AUDIO)), b"!"]
    assert send_chunks(client.app, [*HEADERS.items(), *extra], chunks) == 413
    assert not plugin.calls


def test_disconnected_upload_not_forwarded(client, plugin):
    assert send_chunks(client.app, HEADERS.items(), [AUDIO, None]) == 400
    assert not plugin.calls


@pytest.mark.parametrize(
    "bad_ack",
    [
        None,
        [],
        {},
        {"id": NOTE},
        {"thread_id": THREAD},
        {**ACK, "id": NOTE.upper()},
        {**ACK, "transcript": "PRIVATE_TEXT"},
        {**ACK, "thread_id": int(THREAD)},
        {**ACK, "thread_id": "0"},
        {**ACK, "thread_id": "01" + THREAD},
        {**ACK, "thread_id": "9" * 20},
        {**ACK, "thread_id": "９" * 18},
        {**ACK, "thread_id": THREAD + " "},
        {**ACK, "thread_id": "not-a-thread"},
    ],
)
def test_invalid_ack_never_confirms_delivery(client, plugin, bad_ack):
    plugin.body = json.dumps(bad_ack).encode()
    response = client.post(PATH, headers=HEADERS, content=AUDIO)
    assert response.status_code == 502
    assert response.json() == {"detail": "invalid plugin response"}


@pytest.mark.parametrize(
    "body",
    [
        b"PRIVATE_TEXT",
        b"\xff",
        pytest.param(b"[" * 1500 + b"]" * 1500, id="depth"),
        b'{"id":"wrong",' + json.dumps(ACK).encode()[1:],
        pytest.param(json.dumps(ACK).encode() + b" " * 4096, id="oversize"),
    ],
)
def test_malformed_or_oversized_reply(client, plugin, body, caplog):
    plugin.body = body
    response = client.post(PATH, headers=HEADERS, content=AUDIO)
    assert response.status_code == 502
    assert "PRIVATE_TEXT" not in response.text + caplog.text


def test_reply_must_be_json(client, plugin):
    plugin.headers = {"Content-Type": "text/plain"}
    assert client.post(PATH, headers=HEADERS, content=AUDIO).status_code == 502


@pytest.mark.parametrize(
    ("upstream", "expected"),
    [
        (201, 502),
        (202, 502),
        (307, 502),
        (401, 502),
        (409, 409),
        (422, 422),
        (429, 429),
        (500, 502),
        (503, 503),
    ],
)
def test_plugin_failure_never_redirects_or_echoes(
    client, plugin, upstream, expected, caplog
):
    plugin.status = upstream
    plugin.headers["Location"] = "/PRIVATE_LOCATION"
    if upstream >= 400:
        plugin.body = b"PRIVATE_TEXT"
    response = client.post(PATH, headers=HEADERS, content=AUDIO)
    assert response.status_code == expected
    assert "Location" not in response.headers
    assert len(plugin.calls) == 1
    assert "PRIVATE_TEXT" not in response.text + caplog.text
    assert "PRIVATE_LOCATION" not in response.text + caplog.text


def test_plugin_unreachable(configured, monkeypatch, tmp_path, caplog):
    with socket.socket() as unused:
        unused.bind(("127.0.0.1", 0))
        monkeypatch.setenv("VOICE_NOTE_PLUGIN_PORT", str(unused.getsockname()[1]))
        with TestClient(build_app(ARCHIVE, tmp_path / "unused")) as client:
            response = client.post(PATH, headers=HEADERS, content=AUDIO)
    assert response.status_code == 502
    for private in (PLUGIN, VOICE, "PRIVATE_AUDIO", "127.0.0.1"):
        assert private not in response.text + caplog.text


def test_deadline_includes_wait_for_ack_body(client, plugin, monkeypatch):
    plugin.hold_body = Event()
    monkeypatch.setattr("call_log_receiver.voice_notes.PLUGIN_TIMEOUT", 0.2)
    try:
        response = client.post(PATH, headers=HEADERS, content=AUDIO)
        assert response.status_code == 504
        assert len(plugin.calls) == 1
    finally:
        plugin.hold_body.set()


def test_missing_id_never_redirects(client, plugin):
    response = client.post("/voice-notes", headers=HEADERS, content=AUDIO)
    assert response.status_code == 400
    assert not plugin.calls