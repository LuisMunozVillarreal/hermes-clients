from __future__ import annotations

import json
import os
import secrets
import stat
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timedelta, timezone
from pathlib import Path

from fastapi import HTTPException
from fastapi.testclient import TestClient
import pytest

from call_log_receiver.main import (
    MAX_ADDRESS_LENGTH,
    MAX_BODY_BYTES,
    MAX_BODY_LENGTH,
    MAX_SMS_MESSAGES,
    BodyLimitMiddleware,
    ConfigError,
    ReceiverConfig,
    _bound_bind_host,
    _ensure_parent_directory,
    _parse_snapshot_time,
    _validate_tls_files,
    _write_atomic_json,
    _write_if_newer,
    build_app,
    create_secret_guard,
    main,
)


@pytest.fixture
def anyio_backend() -> str:
    return "asyncio"


def make_token() -> str:
    return secrets.token_urlsafe(32)


def valid_payload(contact: str = "Alice", call_count: int = 1) -> dict[str, object]:
    now = datetime.now(timezone.utc).replace(microsecond=0)
    return {
        "generated_at": now.isoformat().replace("+00:00", "Z"),
        "contacts": [
            {
                "contact": contact,
                "last_call_at": (now - timedelta(minutes=1)).isoformat().replace("+00:00", "Z"),
                "last_direction": "outgoing",
                "call_count": call_count,
            }
        ],
    }


def client_for(tmp_path: Path, token: str) -> tuple[TestClient, Path]:
    output = tmp_path / "private" / "latest.json"
    return TestClient(build_app(token=token, output_path=output)), output


def auth(token: str) -> dict[str, str]:
    return {"Authorization": f"Bearer {token}"}


def test_health_is_authenticated_and_errors_are_generic(tmp_path: Path) -> None:
    token = make_token()
    client, _ = client_for(tmp_path, token)

    assert client.get("/v1/health").status_code == 401
    wrong = make_token()
    response = client.get("/v1/health", headers=auth(wrong))
    assert response.status_code == 401
    assert token not in response.text
    assert wrong not in response.text
    assert response.json() == {"detail": "unauthorized"}
    assert client.get("/v1/health", headers=auth(token)).json() == {"status": "ok"}


def test_dependency_guard_remains_fail_closed() -> None:
    token = make_token()
    guard = create_secret_guard(token)
    with pytest.raises(HTTPException):
        guard(None)
    with pytest.raises(HTTPException):
        guard(f"Bearer {make_token()}")
    guard(f"Bearer {token}")


def test_validation_is_strict_generic_and_does_not_echo_input(tmp_path: Path) -> None:
    token = make_token()
    client, _ = client_for(tmp_path, token)
    payload = valid_payload(contact="REJECTED_INPUT_SENTINEL")
    payload["contacts"][0]["unexpected"] = "REJECTED_VALUE_SENTINEL"  # type: ignore[index]

    response = client.post("/v1/call-summaries", headers=auth(token), json=payload)

    assert response.status_code == 422
    assert response.json() == {"detail": "invalid payload"}
    assert "REJECTED_INPUT_SENTINEL" not in response.text
    assert "REJECTED_VALUE_SENTINEL" not in response.text


@pytest.mark.parametrize(
    "mutation",
    [
        "blank_contact",
        "too_old_generated",
        "future_generated",
        "too_old_call",
        "future_call",
        "after_generation",
        "zero_count",
        "unknown_direction",
    ],
)
def test_payload_bounds_are_enforced(tmp_path: Path, mutation: str) -> None:
    token = make_token()
    client, _ = client_for(tmp_path, token)
    payload = valid_payload()
    contact = payload["contacts"][0]  # type: ignore[index]
    if mutation == "blank_contact":
        contact["contact"] = "   "
    elif mutation == "too_old_generated":
        payload["generated_at"] = "1999-12-31T23:59:59Z"
    elif mutation == "future_generated":
        payload["generated_at"] = "2100-01-01T00:00:00Z"
    elif mutation == "too_old_call":
        contact["last_call_at"] = "1999-12-31T23:59:59Z"
    elif mutation == "future_call":
        contact["last_call_at"] = "2100-01-01T00:00:00Z"
    elif mutation == "after_generation":
        generated = datetime.now(timezone.utc).replace(microsecond=0)
        payload["generated_at"] = generated.isoformat().replace("+00:00", "Z")
        contact["last_call_at"] = (generated + timedelta(minutes=1)).isoformat().replace("+00:00", "Z")
    elif mutation == "zero_count":
        contact["call_count"] = 0
    else:
        contact["last_direction"] = "sideways"

    response = client.post("/v1/call-summaries", headers=auth(token), json=payload)
    assert response.status_code == 422
    assert response.json() == {"detail": "invalid payload"}


def test_contact_limit_is_enforced(tmp_path: Path) -> None:
    token = make_token()
    client, _ = client_for(tmp_path, token)
    payload = valid_payload()
    payload["contacts"] = payload["contacts"] * 501  # type: ignore[operator]
    assert client.post("/v1/call-summaries", headers=auth(token), json=payload).status_code == 422


def test_maximum_contract_payload_fits_body_limit(tmp_path: Path) -> None:
    token = make_token()
    client, output = client_for(tmp_path, token)
    payload = valid_payload()
    template = payload["contacts"][0]  # type: ignore[index]
    payload["contacts"] = [
        {**template, "contact": f"{index:03d}-" + "X" * 116}
        for index in range(500)
    ]

    response = client.post("/v1/call-summaries", headers=auth(token), json=payload)

    assert response.status_code == 201
    assert len(json.loads(output.read_text())["contacts"]) == 500


def test_naive_timestamp_is_rejected(tmp_path: Path) -> None:
    token = make_token()
    client, _ = client_for(tmp_path, token)
    payload = valid_payload()
    payload["generated_at"] = "2026-01-01T00:00:00"
    assert client.post("/v1/call-summaries", headers=auth(token), json=payload).status_code == 422


@pytest.mark.parametrize(
    ("field", "value"),
    [
        ("call_count", "1"),
        ("call_count", True),
        ("contact", 123),
        ("last_call_at", 1_700_000_000),
    ],
)
def test_payload_types_are_strict(tmp_path: Path, field: str, value: object) -> None:
    token = make_token()
    client, _ = client_for(tmp_path, token)
    payload = valid_payload()
    payload["contacts"][0][field] = value  # type: ignore[index]
    response = client.post("/v1/call-summaries", headers=auth(token), json=payload)
    assert response.status_code == 422
    assert response.json() == {"detail": "invalid payload"}


def test_generated_timestamp_type_is_strict(tmp_path: Path) -> None:
    token = make_token()
    client, _ = client_for(tmp_path, token)
    payload = valid_payload()
    payload["generated_at"] = 1_700_000_000
    assert client.post("/v1/call-summaries", headers=auth(token), json=payload).status_code == 422


def test_body_limit_rejects_declared_and_actual_oversize(tmp_path: Path) -> None:
    token = make_token()
    client, _ = client_for(tmp_path, token)
    oversized = b"x" * (MAX_BODY_BYTES + 1)

    declared = client.post(
        "/v1/call-summaries",
        headers={**auth(token), "Content-Length": str(len(oversized))},
        content=oversized,
    )
    forged = client.post(
        "/v1/call-summaries",
        headers={**auth(token), "Content-Length": "1"},
        content=oversized,
    )
    malformed = client.post(
        "/v1/call-summaries",
        headers={**auth(token), "Content-Length": "not-a-number"},
        content=b"{}",
    )

    assert declared.status_code == 413
    assert forged.status_code == 413
    assert malformed.status_code == 400


def test_unknown_path_is_not_buffered_by_upload_body_limit(tmp_path: Path) -> None:
    token = make_token()
    client, _ = client_for(tmp_path, token)

    response = client.post("/not-an-upload", content=b"x" * (MAX_BODY_BYTES + 1))

    assert response.status_code == 404


def test_unauthorized_oversized_body_is_rejected_before_body_processing(tmp_path: Path) -> None:
    token = make_token()
    client, _ = client_for(tmp_path, token)
    response = client.post(
        "/v1/call-summaries",
        headers={"Authorization": f"Bearer {make_token()}"},
        content=b"x" * (MAX_BODY_BYTES + 1),
    )
    assert response.status_code == 401
    assert response.json() == {"detail": "unauthorized"}


def test_upload_atomically_writes_private_deterministic_snapshot(tmp_path: Path) -> None:
    token = make_token()
    client, output = client_for(tmp_path, token)
    payload = valid_payload(contact=" Alice ", call_count=2)

    response = client.post("/v1/call-summaries", headers=auth(token), json=payload)

    assert response.status_code == 201
    assert response.json() == {"status": "accepted"}
    assert stat.S_IMODE(output.stat().st_mode) == 0o600
    assert stat.S_IMODE(output.parent.stat().st_mode) & 0o077 == 0
    stored = json.loads(output.read_text())
    assert stored["contacts"][0]["contact"] == "Alice"
    assert output.read_bytes().endswith(b"\n")
    assert list(output.parent.glob(f".{output.name}.*.tmp")) == []


def test_sequential_and_concurrent_overwrites_leave_one_valid_snapshot(tmp_path: Path) -> None:
    token = make_token()
    client, output = client_for(tmp_path, token)
    first = valid_payload(contact="First")
    second = valid_payload(contact="Second")
    first["generated_at"] = "2026-01-01T00:00:00Z"
    first["contacts"][0]["last_call_at"] = "2025-12-31T23:59:00Z"  # type: ignore[index]
    second["generated_at"] = "2026-01-01T00:01:00Z"
    second["contacts"][0]["last_call_at"] = "2026-01-01T00:00:30Z"  # type: ignore[index]
    assert client.post("/v1/call-summaries", headers=auth(token), json=first).status_code == 201
    assert client.post("/v1/call-summaries", headers=auth(token), json=second).status_code == 201
    assert json.loads(output.read_text())["contacts"][0]["contact"] == "Second"
    stale = client.post("/v1/call-summaries", headers=auth(token), json=first)
    assert stale.status_code == 409
    assert stale.json() == {"detail": "stale snapshot"}

    def upload(payload: dict[str, object]) -> int:
        with TestClient(build_app(token=token, output_path=output)) as thread_client:
            return thread_client.post("/v1/call-summaries", headers=auth(token), json=payload).status_code

    with ThreadPoolExecutor(max_workers=2) as pool:
        assert sorted(pool.map(upload, [first, second])) == [409, 409]
    assert json.loads(output.read_text())["contacts"][0]["contact"] == "Second"
    assert list(output.parent.glob(f".{output.name}.*.tmp")) == []


def test_concurrent_first_write_creates_private_parent_without_race(tmp_path: Path) -> None:
    token = make_token()
    output = tmp_path / "new-private-parent" / "latest.json"
    payloads = [valid_payload(contact="First"), valid_payload(contact="Second")]
    payloads[0]["generated_at"] = "2026-01-01T00:00:00Z"
    payloads[0]["contacts"][0]["last_call_at"] = "2025-12-31T23:59:00Z"  # type: ignore[index]
    payloads[1]["generated_at"] = "2026-01-01T00:01:00Z"
    payloads[1]["contacts"][0]["last_call_at"] = "2026-01-01T00:00:30Z"  # type: ignore[index]

    def upload(payload: dict[str, object]) -> int:
        with TestClient(build_app(token=token, output_path=output)) as client:
            return client.post("/v1/call-summaries", headers=auth(token), json=payload).status_code

    with ThreadPoolExecutor(max_workers=2) as pool:
        statuses = sorted(pool.map(upload, payloads))
        assert statuses in ([201, 201], [201, 409])
    assert stat.S_IMODE(output.parent.stat().st_mode) & 0o077 == 0
    assert json.loads(output.read_text())["contacts"][0]["contact"] == "Second"


def test_receiver_config_repr_redacts_token(tmp_path: Path) -> None:
    token = make_token()
    rendered = repr(ReceiverConfig(token=token, output_path=tmp_path / "out.json"))
    assert token not in rendered


def test_short_receiver_token_is_rejected(tmp_path: Path) -> None:
    for invalid in ("short", "a" * 31 + ":", "a" * 16 + "\n" + "a" * 16, "a" * 4097):
        with pytest.raises(ConfigError):
            build_app(token=invalid, output_path=tmp_path / "out.json")


def test_atomic_failure_cleans_temporary_file(monkeypatch: pytest.MonkeyPatch, tmp_path: Path) -> None:
    output = tmp_path / "private" / "latest.json"

    def fail_replace(*_args) -> None:
        raise OSError("replace failed")

    monkeypatch.setattr("call_log_receiver.main.os.replace", fail_replace)
    with pytest.raises(OSError):
        _write_atomic_json(output, valid_payload())
    assert list(output.parent.glob(f".{output.name}.*.tmp")) == []


def test_output_parent_must_be_valid_and_private(tmp_path: Path) -> None:
    with pytest.raises(ConfigError):
        _ensure_parent_directory(Path("/"))

    public_parent = tmp_path / "public"
    public_parent.mkdir(mode=0o755)
    public_parent.chmod(0o755)
    with pytest.raises(ConfigError):
        _ensure_parent_directory(public_parent / "latest.json")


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


def test_invalid_stored_snapshot_is_rejected(tmp_path: Path) -> None:
    for value in (None, 123, "not-a-date", "2026-01-01T00:00:00"):
        with pytest.raises(ConfigError):
            _parse_snapshot_time(value)

    output = tmp_path / "private" / "latest.json"
    _ensure_parent_directory(output)
    incoming = valid_payload()
    output.write_text("{}")
    output.chmod(0o644)
    with pytest.raises(ConfigError):
        _write_if_newer(output, incoming)
    output.write_text("not-json")
    output.chmod(0o600)
    with pytest.raises(ConfigError):
        _write_if_newer(output, incoming)
    output.write_text("[]")
    output.chmod(0o600)
    with pytest.raises(ConfigError):
        _write_if_newer(output, incoming)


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
        "path": "/v1/health",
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


def test_main_requires_env_token_private_bind_output_and_tls(monkeypatch: pytest.MonkeyPatch, tmp_path: Path) -> None:
    cert = tmp_path / "cert.pem"
    key = tmp_path / "key.pem"
    cert.write_text("certificate-placeholder")
    key.write_text("key-placeholder")
    key.chmod(0o600)
    output = tmp_path / "state" / "latest.json"
    calls: list[dict[str, object]] = []
    monkeypatch.setattr("call_log_receiver.main.uvicorn.run", lambda app, **kwargs: calls.append(kwargs))
    monkeypatch.setenv("CALL_LOG_INGEST_TOKEN", make_token())
    monkeypatch.setenv("CALL_LOG_INGEST_OUTPUT", str(output))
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
    monkeypatch.setenv("CALL_LOG_INGEST_OUTPUT", str(tmp_path / "out.json"))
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


def valid_sms(
    body: str = "hello",
    address: str = "+15551234",
    read: bool = True,
) -> dict[str, object]:
    now = datetime.now(timezone.utc).replace(microsecond=0)
    return {
        "address": address,
        "body": body,
        "timestamp": (now - timedelta(minutes=2)).isoformat().replace("+00:00", "Z"),
        "direction": "incoming",
        "read": read,
    }


def valid_unified_payload() -> dict[str, object]:
    payload = valid_payload()
    payload["messages"] = [valid_sms()]
    return payload


def test_phone_data_endpoint_accepts_unified_payload(tmp_path: Path) -> None:
    token = make_token()
    client, output = client_for(tmp_path, token)
    payload = valid_unified_payload()

    response = client.post("/v1/phone-data", headers=auth(token), json=payload)

    assert response.status_code == 201
    assert response.json() == {"status": "accepted"}
    stored = json.loads(output.read_text())
    assert stored["messages"][0]["body"] == "hello"
    assert stored["messages"][0]["address"] == "+15551234"
    assert stored["messages"][0]["direction"] == "incoming"
    assert stored["messages"][0]["read"] is True


def test_legacy_endpoint_preserves_existing_sms_when_field_is_absent(tmp_path: Path) -> None:
    token = make_token()
    client, output = client_for(tmp_path, token)
    unified = valid_unified_payload()
    unified["generated_at"] = "2026-01-01T00:00:00Z"
    unified["contacts"][0]["last_call_at"] = "2025-12-31T23:59:00Z"  # type: ignore[index]
    unified["messages"][0]["timestamp"] = "2025-12-31T23:58:00Z"  # type: ignore[index]
    legacy = valid_payload(contact="Newer call")
    legacy["generated_at"] = "2026-01-01T00:01:00Z"
    legacy["contacts"][0]["last_call_at"] = "2026-01-01T00:00:30Z"  # type: ignore[index]

    assert client.post("/v1/phone-data", headers=auth(token), json=unified).status_code == 201
    assert client.post("/v1/call-summaries", headers=auth(token), json=legacy).status_code == 201

    stored = json.loads(output.read_text())
    assert stored["contacts"][0]["contact"] == "Newer call"
    assert stored["messages"] == unified["messages"]


def test_legacy_endpoint_explicit_empty_messages_replaces_snapshot(tmp_path: Path) -> None:
    token = make_token()
    client, output = client_for(tmp_path, token)
    unified = valid_unified_payload()
    unified["generated_at"] = "2026-01-01T00:00:00Z"
    unified["contacts"][0]["last_call_at"] = "2025-12-31T23:59:00Z"  # type: ignore[index]
    unified["messages"][0]["timestamp"] = "2025-12-31T23:58:00Z"  # type: ignore[index]
    legacy = valid_payload(contact="Newer call")
    legacy["generated_at"] = "2026-01-01T00:01:00Z"
    legacy["contacts"][0]["last_call_at"] = "2026-01-01T00:00:30Z"  # type: ignore[index]
    legacy["messages"] = []

    assert client.post("/v1/phone-data", headers=auth(token), json=unified).status_code == 201
    assert client.post("/v1/call-summaries", headers=auth(token), json=legacy).status_code == 201

    stored = json.loads(output.read_text())
    assert stored["contacts"][0]["contact"] == "Newer call"
    assert stored["messages"] == []


def test_legacy_endpoint_defaults_messages_to_empty(tmp_path: Path) -> None:
    token = make_token()
    client, output = client_for(tmp_path, token)

    response = client.post("/v1/call-summaries", headers=auth(token), json=valid_payload())

    assert response.status_code == 201
    assert json.loads(output.read_text())["messages"] == []


def test_phone_data_call_only_preserves_existing_sms(tmp_path: Path) -> None:
    token = make_token()
    client, output = client_for(tmp_path, token)
    unified = valid_unified_payload()
    unified["generated_at"] = "2026-01-01T00:00:00Z"
    unified["contacts"][0]["last_call_at"] = "2025-12-31T23:59:00Z"  # type: ignore[index]
    unified["messages"][0]["timestamp"] = "2025-12-31T23:58:00Z"  # type: ignore[index]
    call_only = valid_payload(contact="Newer call")
    call_only["generated_at"] = "2026-01-01T00:01:00Z"
    call_only["contacts"][0]["last_call_at"] = "2026-01-01T00:00:30Z"  # type: ignore[index]

    assert client.post("/v1/phone-data", headers=auth(token), json=unified).status_code == 201
    assert client.post("/v1/phone-data", headers=auth(token), json=call_only).status_code == 201

    stored = json.loads(output.read_text())
    assert stored["contacts"][0]["contact"] == "Newer call"
    assert stored["messages"] == unified["messages"]


def test_phone_data_sms_only_preserves_existing_contacts(tmp_path: Path) -> None:
    token = make_token()
    client, output = client_for(tmp_path, token)
    first = valid_payload(contact="Alice")
    first["generated_at"] = "2026-01-01T00:00:00Z"
    first["contacts"][0]["last_call_at"] = "2025-12-31T23:59:00Z"  # type: ignore[index]
    sms_only = {
        "generated_at": "2026-01-01T00:01:00Z",
        "messages": [valid_sms()],
    }
    sms_only["messages"][0]["timestamp"] = "2026-01-01T00:00:30Z"  # type: ignore[index]

    assert client.post("/v1/phone-data", headers=auth(token), json=first).status_code == 201
    assert client.post("/v1/phone-data", headers=auth(token), json=sms_only).status_code == 201

    stored = json.loads(output.read_text())
    assert stored["contacts"] == first["contacts"]
    assert stored["messages"] == sms_only["messages"]


def test_explicit_null_category_preserves_existing_data(tmp_path: Path) -> None:
    token = make_token()
    client, output = client_for(tmp_path, token)
    unified = valid_unified_payload()
    unified["generated_at"] = "2026-01-01T00:00:00Z"
    unified["contacts"][0]["last_call_at"] = "2025-12-31T23:59:00Z"  # type: ignore[index]
    unified["messages"][0]["timestamp"] = "2025-12-31T23:58:00Z"  # type: ignore[index]
    null_messages = valid_payload(contact="Newer call")
    null_messages["generated_at"] = "2026-01-01T00:01:00Z"
    null_messages["contacts"][0]["last_call_at"] = "2026-01-01T00:00:30Z"  # type: ignore[index]
    null_messages["messages"] = None

    assert client.post("/v1/phone-data", headers=auth(token), json=unified).status_code == 201
    assert client.post("/v1/phone-data", headers=auth(token), json=null_messages).status_code == 201

    stored = json.loads(output.read_text())
    assert stored["contacts"][0]["contact"] == "Newer call"
    assert stored["messages"] == unified["messages"]


def test_phone_data_endpoint_is_authenticated(tmp_path: Path) -> None:
    token = make_token()
    client, _ = client_for(tmp_path, token)

    assert client.post("/v1/phone-data", json=valid_unified_payload()).status_code == 401
    assert (
        client.post("/v1/phone-data", headers=auth(make_token()), json=valid_unified_payload()).status_code
        == 401
    )


def test_sms_validation_is_strict_generic_and_does_not_echo_input(tmp_path: Path) -> None:
    token = make_token()
    client, _ = client_for(tmp_path, token)
    payload = valid_unified_payload()
    payload["messages"][0]["address"] = "REJECTED_ADDRESS_SENTINEL"  # type: ignore[index]
    payload["messages"][0]["unexpected"] = "REJECTED_VALUE_SENTINEL"  # type: ignore[index]

    response = client.post("/v1/phone-data", headers=auth(token), json=payload)

    assert response.status_code == 422
    assert response.json() == {"detail": "invalid payload"}
    assert "REJECTED_ADDRESS_SENTINEL" not in response.text
    assert "REJECTED_VALUE_SENTINEL" not in response.text


@pytest.mark.parametrize(
    "mutation",
    [
        "blank_address",
        "long_address",
        "long_body",
        "too_old_timestamp",
        "future_timestamp",
        "naive_timestamp",
        "after_generation",
        "unknown_direction",
        "read_not_bool",
        "timestamp_not_string",
    ],
)
def test_sms_bounds_are_enforced(tmp_path: Path, mutation: str) -> None:
    token = make_token()
    client, _ = client_for(tmp_path, token)
    payload = valid_unified_payload()
    message = payload["messages"][0]  # type: ignore[index]
    if mutation == "blank_address":
        message["address"] = "   "
    elif mutation == "long_address":
        message["address"] = "A" * (MAX_ADDRESS_LENGTH + 1)
    elif mutation == "long_body":
        message["body"] = "B" * (MAX_BODY_LENGTH + 1)
    elif mutation == "too_old_timestamp":
        message["timestamp"] = "1999-12-31T23:59:59Z"
    elif mutation == "future_timestamp":
        message["timestamp"] = "2100-01-01T00:00:00Z"
    elif mutation == "naive_timestamp":
        message["timestamp"] = "2026-01-01T00:00:00"
    elif mutation == "after_generation":
        generated = datetime.now(timezone.utc).replace(microsecond=0)
        payload["generated_at"] = generated.isoformat().replace("+00:00", "Z")
        message["timestamp"] = (generated + timedelta(minutes=1)).isoformat().replace("+00:00", "Z")
    elif mutation == "unknown_direction":
        message["direction"] = "sideways"
    elif mutation == "read_not_bool":
        message["read"] = "true"
    else:
        message["timestamp"] = 1_700_000_000

    response = client.post("/v1/phone-data", headers=auth(token), json=payload)
    assert response.status_code == 422
    assert response.json() == {"detail": "invalid payload"}


def test_message_limit_is_enforced(tmp_path: Path) -> None:
    token = make_token()
    client, _ = client_for(tmp_path, token)
    payload = valid_unified_payload()
    payload["messages"] = [valid_sms()] * (MAX_SMS_MESSAGES + 1)
    assert client.post("/v1/phone-data", headers=auth(token), json=payload).status_code == 422


def test_maximum_unified_payload_fits_body_limit(tmp_path: Path) -> None:
    token = make_token()
    client, output = client_for(tmp_path, token)
    payload = valid_payload()
    template = payload["contacts"][0]  # type: ignore[index]
    payload["contacts"] = [
        {**template, "contact": f"{index:03d}-" + "X" * 116}
        for index in range(500)
    ]
    payload["messages"] = [
        {**valid_sms(body="Y" * MAX_BODY_LENGTH, address="+" + "Z" * (MAX_ADDRESS_LENGTH - 1))}
        for _ in range(MAX_SMS_MESSAGES)
    ]

    response = client.post("/v1/phone-data", headers=auth(token), json=payload)

    assert response.status_code == 201
    stored = json.loads(output.read_text())
    assert len(stored["contacts"]) == 500
    assert len(stored["messages"]) == MAX_SMS_MESSAGES
