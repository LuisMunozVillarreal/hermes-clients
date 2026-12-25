from __future__ import annotations

import secrets
from pathlib import Path

from fastapi import HTTPException
from fastapi.testclient import TestClient
import pytest

from call_log_receiver.main import (
    MAX_BODY_BYTES,
    BodyLimitMiddleware,
    ConfigError,
    _bound_bind_host,
    _validate_tls_files,
    build_app,
    create_secret_guard,
    main,
)


@pytest.fixture
def anyio_backend() -> str:
    return "asyncio"


def make_token() -> str:
    return secrets.token_urlsafe(32)


def client_for(tmp_path: Path, token: str) -> TestClient:
    return TestClient(build_app(token, tmp_path / "archive.db"))


def auth(token: str) -> dict[str, str]:
    return {"Authorization": f"Bearer {token}", "X-Bridge-Environment": "production"}


def test_archive_is_authenticated_and_errors_are_generic(tmp_path: Path) -> None:
    token = make_token()
    client = client_for(tmp_path, token)

    assert client.get("/archive").status_code == 401
    wrong = make_token()
    response = client.get("/archive", headers=auth(wrong))
    assert response.status_code == 401
    assert token not in response.text
    assert wrong not in response.text
    assert response.json() == {"detail": "unauthorized"}
    assert client.get("/archive", headers=auth(token)).status_code == 200


@pytest.mark.parametrize("path", ["/reconcile", "/batches"])
def test_auth_precedes_parsing_and_validation_is_generic(tmp_path: Path, path: str) -> None:
    token = make_token()
    client = client_for(tmp_path, token)
    assert client.post(path, content="not json").status_code == 401
    response = client.post(path, headers=auth(token), json={"private": "not echoed"})
    assert response.status_code == 422
    assert response.json() == {"detail": "invalid payload"}


def test_dependency_guard_remains_fail_closed() -> None:
    token = make_token()
    guard = create_secret_guard(token)
    with pytest.raises(HTTPException):
        guard(None)
    with pytest.raises(HTTPException):
        guard(f"Bearer {make_token()}")
    guard(f"Bearer {token}")


def test_body_limit_rejects_declared_and_actual_oversize(tmp_path: Path) -> None:
    token = make_token()
    client = client_for(tmp_path, token)
    oversized = b"x" * (MAX_BODY_BYTES + 1)

    declared = client.post(
        "/batches",
        headers={**auth(token), "Content-Length": str(len(oversized))},
        content=oversized,
    )
    forged = client.post(
        "/batches",
        headers={**auth(token), "Content-Length": "1"},
        content=oversized,
    )
    malformed = client.post(
        "/batches",
        headers={**auth(token), "Content-Length": "not-a-number"},
        content=b"{}",
    )

    assert declared.status_code == 413
    assert forged.status_code == 413
    assert malformed.status_code == 400


def test_unknown_path_is_not_buffered_by_upload_body_limit(tmp_path: Path) -> None:
    token = make_token()
    client = client_for(tmp_path, token)

    response = client.post("/not-an-upload", content=b"x" * (MAX_BODY_BYTES + 1))

    assert response.status_code == 404


def test_unauthorized_oversized_body_is_rejected_before_body_processing(tmp_path: Path) -> None:
    token = make_token()
    client = client_for(tmp_path, token)
    response = client.post(
        "/batches",
        headers={"Authorization": f"Bearer {make_token()}"},
        content=b"x" * (MAX_BODY_BYTES + 1),
    )
    assert response.status_code == 401
    assert response.json() == {"detail": "unauthorized"}


def test_short_receiver_token_is_rejected(tmp_path: Path) -> None:
    for invalid in ("short", "a" * 31 + ":", "a" * 16 + "\n" + "a" * 16, "a" * 4097):
        with pytest.raises(ConfigError):
            build_app(token=invalid, archive_path=tmp_path / "archive.db")


def test_tls_key_must_exist_and_be_private(tmp_path: Path) -> None:
    cert = tmp_path / "cert.pem"
    key = tmp_path / "key.pem"
    cert.write_text("certificate-placeholder")
    with pytest.raises(SystemExit):
        _validate_tls_files(str(cert), str(key))
    key.write_text("key-placeholder")
    key.chmod(0o644)
    with pytest.raises(SystemExit):
        _validate_tls_files(str(cert), str(key))
    key.chmod(0o600)
    _validate_tls_files(str(cert), str(key))


@pytest.mark.anyio
async def test_body_limit_handles_non_http_disconnect_and_replay() -> None:
    token = make_token()
    calls: list[dict[str, object]] = []

    async def downstream(scope, receive, send):
        calls.append(scope)
        if scope["type"] == "http":
            calls.append(await receive())
            calls.append(await receive())
            await send({"type": "http.response.start", "status": 204, "headers": []})
            await send({"type": "http.response.body", "body": b"", "more_body": False})

    middleware = BodyLimitMiddleware(downstream, expected_token=token)

    async def unused_receive():
        raise AssertionError("receive should not be called")

    async def unused_send(_message):
        return None

    await middleware({"type": "lifespan"}, unused_receive, unused_send)
    assert calls[0]["type"] == "lifespan"

    calls.clear()

    authorized_scope = {
        "type": "http",
        "path": "/archive",
        "headers": [(b"authorization", f"Bearer {token}".encode("ascii"))],
    }

    async def disconnect_receive():
        return {"type": "http.disconnect"}

    await middleware(authorized_scope, disconnect_receive, unused_send)
    assert calls == []

    request_messages = iter([
        {"type": "http.custom"},
        {"type": "http.request", "body": b"{}", "more_body": False},
    ])

    async def request_receive():
        return next(request_messages)

    sent: list[dict[str, object]] = []

    async def capture_send(message):
        sent.append(message)

    await middleware(authorized_scope, request_receive, capture_send)
    assert calls[1] == {"type": "http.request", "body": b"{}", "more_body": False}
    assert calls[2] == {"type": "http.request", "body": b"", "more_body": False}
    assert sent[0]["status"] == 204


def test_main_requires_env_token_private_bind_archive_and_tls(monkeypatch: pytest.MonkeyPatch, tmp_path: Path) -> None:
    cert = tmp_path / "cert.pem"
    key = tmp_path / "key.pem"
    cert.write_text("certificate-placeholder")
    key.write_text("key-placeholder")
    key.chmod(0o600)
    archive = tmp_path / "state" / "archive.db"
    calls: list[dict[str, object]] = []
    monkeypatch.setattr("call_log_receiver.main.uvicorn.run", lambda app, **kwargs: calls.append(kwargs))
    monkeypatch.setenv("CALL_LOG_INGEST_TOKEN", make_token())
    monkeypatch.setenv("BRIDGE_ARCHIVE_PATH", str(archive))
    monkeypatch.setenv("CALL_LOG_INGEST_BIND", "10.0.0.2")
    monkeypatch.setenv("CALL_LOG_INGEST_TLS_CERT", str(cert))
    monkeypatch.setenv("CALL_LOG_INGEST_TLS_KEY", str(key))

    main([])

    assert calls == [{
        "host": "10.0.0.2",
        "port": 8443,
        "ssl_certfile": str(cert),
        "ssl_keyfile": str(key),
        "log_level": "info",
        "access_log": False,
    }]


def test_main_rejects_wildcard_missing_or_argv_token(monkeypatch: pytest.MonkeyPatch, tmp_path: Path) -> None:
    monkeypatch.delenv("CALL_LOG_INGEST_TOKEN", raising=False)
    with pytest.raises(SystemExit):
        main([])
    with pytest.raises(SystemExit):
        main(["--token", make_token()])

    cert = tmp_path / "cert.pem"
    key = tmp_path / "key.pem"
    cert.write_text("certificate-placeholder")
    key.write_text("key-placeholder")
    key.chmod(0o600)
    monkeypatch.setenv("CALL_LOG_INGEST_TOKEN", make_token())
    monkeypatch.setenv("BRIDGE_ARCHIVE_PATH", str(tmp_path / "archive.db"))
    monkeypatch.setenv("CALL_LOG_INGEST_BIND", "0.0.0.0")
    monkeypatch.setenv("CALL_LOG_INGEST_TLS_CERT", str(cert))
    monkeypatch.setenv("CALL_LOG_INGEST_TLS_KEY", str(key))
    with pytest.raises(SystemExit):
        main([])

    monkeypatch.setenv("CALL_LOG_INGEST_BIND", "10.0.0.2")
    with pytest.raises(SystemExit):
        main(["--port", "0"])


@pytest.mark.parametrize(
    "bind",
    [
        "0.0.0.0",
        "::",
        "0:0:0:0:0:0:0:0",
        "8.8.8.8",
        "wireguard-host",
        "127.0.0.1",
        "169.254.1.1",
        "::1",
        "fe80::1",
    ],
)
def test_bind_requires_private_non_wildcard_ip_literal(bind: str) -> None:
    with pytest.raises(SystemExit):
        _bound_bind_host(bind)


@pytest.mark.parametrize("bind", ["10.0.0.2", "fd00::2"])
def test_bind_accepts_private_wireguard_ip_literals(bind: str) -> None:
    assert _bound_bind_host(bind) == bind
