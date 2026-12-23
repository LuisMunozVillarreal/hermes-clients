from __future__ import annotations

import argparse
import fcntl
import ipaddress
import logging
import os
import re
import secrets
import stat
import tempfile
from dataclasses import dataclass, field
from datetime import datetime, timedelta, timezone
from pathlib import Path
from typing import Final, Literal

import orjson
from fastapi import Depends, FastAPI, Header, HTTPException, Request, status
from fastapi.exceptions import RequestValidationError
from fastapi.responses import JSONResponse
from pydantic import BaseModel, ConfigDict, Field, StrictBool, StrictInt, StrictStr, field_validator, model_validator
import uvicorn
from starlette.types import ASGIApp, Receive, Scope, Send

LOGGER: Final = logging.getLogger("call_log_receiver")
# Sized above the worst-case valid unified payload: 500 contacts (120-character names) plus
# 500 SMS messages (4000-character bodies and 320-character addresses). Each character can be
# up to 4 UTF-8 bytes, so the theoretical worst case is roughly
#   500 × (4000 + 320 + ~80) × 4  ≈ 8.8 MiB  (messages)
# + 500 × (120 + ~60) × 4         ≈ 0.4 MiB  (contacts)
# ≈ 9.2 MiB before JSON structure. 16 MiB keeps a comfortable margin while still bounded.
MAX_BODY_BYTES: Final = 16 * 1024 * 1024
MAX_CONTACTS: Final = 500
MAX_CONTACT_NAME_LENGTH: Final = 120
MAX_SMS_MESSAGES: Final = 500
MAX_ADDRESS_LENGTH: Final = 320
MAX_BODY_LENGTH: Final = 4000
MIN_TIMESTAMP: Final = datetime(2000, 1, 1, tzinfo=timezone.utc)
MAX_CLOCK_SKEW: Final = timedelta(minutes=5)
AUTHENTICATED_PATHS: Final = frozenset({"/v1/health", "/v1/phone-data", "/v1/call-summaries"})
BEARER_TOKEN_PATTERN: Final = re.compile(r"^[A-Za-z0-9._~+\-/]+={0,2}$")
PRIVATE_BIND_NETWORKS: Final = tuple(
    ipaddress.ip_network(network)
    for network in ("10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16", "fc00::/7")
)


class ConfigError(ValueError):
    pass


def _extract_content_length(scope_headers: list[tuple[bytes, bytes]]) -> int | None:
    for key, value in scope_headers:
        if key.lower() == b"content-length":
            try:
                return int(value.decode())
            except (ValueError, UnicodeDecodeError) as exc:
                raise ValueError("invalid content length") from exc
    return None


class BodyLimitMiddleware:
    def __init__(
        self,
        app: ASGIApp,
        expected_token: str,
        max_body_bytes: int = MAX_BODY_BYTES,
    ) -> None:
        self.app = app
        self.expected_token = expected_token
        self.max_body_bytes = max_body_bytes

    async def __call__(self, scope: Scope, receive: Receive, send: Send) -> None:
        if scope["type"] != "http":
            await self.app(scope, receive, send)
            return

        path = scope.get("path")
        if path not in AUTHENTICATED_PATHS and not str(path).startswith("/v2/"):
            await self.app(scope, receive, send)
            return

        if not _headers_are_authorized(
            scope["headers"],
            self.expected_token,
        ):
            await self._send_error(send, status.HTTP_401_UNAUTHORIZED, "unauthorized")
            return

        try:
            declared_size = _extract_content_length(scope["headers"])
        except ValueError:
            await self._send_error(send, status.HTTP_400_BAD_REQUEST, "invalid request")
            return
        if declared_size is not None and declared_size > self.max_body_bytes:
            await self._send_error(send, status.HTTP_413_CONTENT_TOO_LARGE, "request body too large")
            return

        chunks: list[bytes] = []
        body_size = 0
        more_body = True
        while more_body:
            message = await receive()
            if message["type"] == "http.disconnect":
                return
            if message["type"] != "http.request":
                continue
            chunk = message.get("body", b"")
            body_size += len(chunk)
            if body_size > self.max_body_bytes:
                await self._send_error(send, status.HTTP_413_CONTENT_TOO_LARGE, "request body too large")
                return
            chunks.append(chunk)
            more_body = bool(message.get("more_body", False))

        body = b"".join(chunks)
        replayed = False

        async def replay_receive():
            nonlocal replayed
            if not replayed:
                replayed = True
                return {"type": "http.request", "body": body, "more_body": False}
            return {"type": "http.request", "body": b"", "more_body": False}

        await self.app(scope, replay_receive, send)

    async def _send_error(self, send, status_code: int, detail: str) -> None:
        body = orjson.dumps({"detail": detail})
        await send(
            {
                "type": "http.response.start",
                "status": status_code,
                "headers": [(b"content-type", b"application/json")],
            },
        )
        await send(
            {
                "type": "http.response.body",
                "body": body,
                "more_body": False,
            },
        )


def _headers_are_authorized(headers: list[tuple[bytes, bytes]], expected_token: str) -> bool:
    expected = f"Bearer {expected_token}".encode("ascii")
    for key, value in headers:
        if key.lower() == b"authorization":
            return secrets.compare_digest(expected, value)
    return False


def _normalize_datetime(value: datetime) -> datetime:
    if value.tzinfo is None:
        raise ValueError("missing timezone")
    max_date = datetime.now(tz=value.tzinfo) + MAX_CLOCK_SKEW
    if value < MIN_TIMESTAMP or value > max_date:
        raise ValueError("timestamp out of range")
    return value


class ContactSummary(BaseModel):
    contact: StrictStr = Field(min_length=1, max_length=MAX_CONTACT_NAME_LENGTH)
    last_call_at: datetime
    last_direction: Literal["incoming", "outgoing", "missed", "other"]
    call_count: StrictInt = Field(ge=1, le=10000)

    model_config = ConfigDict(extra="forbid")

    @field_validator("contact")
    @classmethod
    def trim_and_validate_contact(cls, value: str) -> str:
        trimmed = value.strip()
        if not trimmed:
            raise ValueError("invalid contact")
        return trimmed

    @field_validator("last_call_at", mode="before")
    @classmethod
    def require_last_call_string(cls, value: object) -> object:
        if not isinstance(value, str):
            raise ValueError("timestamp must be an ISO-8601 string")
        return value

    @field_validator("last_call_at")
    @classmethod
    def validate_last_call_at(cls, value: datetime) -> datetime:
        return _normalize_datetime(value)


class SmsMessage(BaseModel):
    address: StrictStr = Field(min_length=1, max_length=MAX_ADDRESS_LENGTH)
    body: StrictStr = Field(max_length=MAX_BODY_LENGTH)
    timestamp: datetime
    direction: Literal["incoming", "outgoing", "other"]
    read: StrictBool

    model_config = ConfigDict(extra="forbid")

    @field_validator("address")
    @classmethod
    def trim_and_validate_address(cls, value: str) -> str:
        trimmed = value.strip()
        if not trimmed:
            raise ValueError("invalid address")
        return trimmed

    @field_validator("timestamp", mode="before")
    @classmethod
    def require_timestamp_string(cls, value: object) -> object:
        if not isinstance(value, str):
            raise ValueError("timestamp must be an ISO-8601 string")
        return value

    @field_validator("timestamp")
    @classmethod
    def validate_timestamp(cls, value: datetime) -> datetime:
        return _normalize_datetime(value)


class CallSummariesPayload(BaseModel):
    generated_at: datetime
    contacts: list[ContactSummary] | None = Field(default=None, max_length=MAX_CONTACTS)
    messages: list[SmsMessage] | None = Field(default=None, max_length=MAX_SMS_MESSAGES)

    model_config = ConfigDict(extra="forbid")

    @field_validator("generated_at", mode="before")
    @classmethod
    def require_generated_string(cls, value: object) -> object:
        if not isinstance(value, str):
            raise ValueError("timestamp must be an ISO-8601 string")
        return value

    @field_validator("generated_at")
    @classmethod
    def validate_generated_at(cls, value: datetime) -> datetime:
        return _normalize_datetime(value)

    @model_validator(mode="after")
    def validate_call_order(self) -> "CallSummariesPayload":
        if self.contacts is not None and any(
            contact.last_call_at > self.generated_at for contact in self.contacts
        ):
            raise ValueError("call timestamp after snapshot generation")
        return self

    @model_validator(mode="after")
    def validate_message_order(self) -> "CallSummariesPayload":
        if self.messages is not None and any(
            message.timestamp > self.generated_at for message in self.messages
        ):
            raise ValueError("message timestamp after snapshot generation")
        return self


@dataclass(frozen=True)
class ReceiverConfig:
    token: str = field(repr=False)
    output_path: Path


def _validation_error_handler(_: Request, __: RequestValidationError) -> JSONResponse:
    return JSONResponse(
        status_code=status.HTTP_422_UNPROCESSABLE_CONTENT,
        content={"detail": "invalid payload"},
    )


def create_secret_guard(expected: str):
    def authorize(authorization: str | None = Header(None)) -> None:
        if authorization is None or not authorization.startswith("Bearer "):
            raise HTTPException(
                status_code=status.HTTP_401_UNAUTHORIZED,
                detail="unauthorized",
            )
        provided = authorization.removeprefix("Bearer ").strip()
        if not secrets.compare_digest(expected, provided):
            raise HTTPException(
                status_code=status.HTTP_401_UNAUTHORIZED,
                detail="unauthorized",
            )

    return authorize


def _ensure_parent_directory(path: Path) -> None:
    parent = path.parent
    if parent == path:
        raise ConfigError("invalid output parent")
    parent.mkdir(mode=0o700, parents=True, exist_ok=True)
    if stat.S_IMODE(parent.stat().st_mode) & 0o077:
        raise ConfigError("output parent must be private")


def _fsync_parent_directory(parent: Path) -> None:
    parent_fd = os.open(str(parent), os.O_RDONLY)
    try:
        os.fsync(parent_fd)
    finally:
        os.close(parent_fd)


def _write_atomic_json(path: Path, payload: dict[str, object]) -> None:
    _ensure_parent_directory(path)
    encoded = orjson.dumps(payload, option=orjson.OPT_SORT_KEYS | orjson.OPT_UTC_Z) + b"\n"
    temp_path: Path | None = None

    try:
        with tempfile.NamedTemporaryFile(
            dir=path.parent,
            prefix=f".{path.name}.",
            suffix=".tmp",
            delete=False,
        ) as tmp:
            temp_path = Path(tmp.name)
            tmp.write(encoded)
            tmp.flush()
            os.fsync(tmp.fileno())

        os.chmod(temp_path, 0o600)
        os.replace(temp_path, path)
        _fsync_parent_directory(path.parent)
    finally:
        if temp_path is not None and temp_path.exists():
            temp_path.unlink(missing_ok=True)


def _parse_snapshot_time(value: object) -> datetime:
    if not isinstance(value, str):
        raise ConfigError("invalid stored snapshot")
    try:
        parsed = datetime.fromisoformat(value.replace("Z", "+00:00"))
    except ValueError as exc:
        raise ConfigError("invalid stored snapshot") from exc
    if parsed.tzinfo is None:
        raise ConfigError("invalid stored snapshot")
    return parsed


def _write_if_newer(
    path: Path,
    payload: dict[str, object],
    *,
    preserve_existing_contacts: bool = False,
    preserve_existing_messages: bool = False,
) -> bool:
    _ensure_parent_directory(path)
    lock_path = path.parent / f".{path.name}.lock"
    with lock_path.open("a+b") as lock_handle:
        os.chmod(lock_path, 0o600)
        fcntl.flock(lock_handle.fileno(), fcntl.LOCK_EX)
        existing: dict[str, object] | None = None
        if path.exists():
            if path.is_symlink() or not path.is_file() or stat.S_IMODE(path.stat().st_mode) != 0o600:
                raise ConfigError("stored snapshot must be a private regular file")
            try:
                existing = orjson.loads(path.read_bytes())
            except (OSError, orjson.JSONDecodeError) as exc:
                raise ConfigError("invalid stored snapshot") from exc
            if not isinstance(existing, dict):
                raise ConfigError("invalid stored snapshot")
            if _parse_snapshot_time(existing.get("generated_at")) >= _parse_snapshot_time(
                payload.get("generated_at"),
            ):
                return False
        # A category the client omitted (permission not granted) is carried forward from the
        # existing snapshot so a partial upload cannot silently wipe previously stored data.
        # Existing data was written from an already-validated payload by this receiver (0600 +
        # symlink-checked); re-validating would reject legitimate stored data if validation rules
        # ever evolve, so it is deliberately skipped.
        merged = dict(payload)
        if preserve_existing_contacts:
            merged["contacts"] = existing.get("contacts", []) if existing else []
        else:
            merged.setdefault("contacts", [])
        if preserve_existing_messages:
            merged["messages"] = existing.get("messages", []) if existing else []
        else:
            merged.setdefault("messages", [])
        _write_atomic_json(path, merged)
        return True


def _valid_bearer(token: str) -> bool:
    return 32 <= len(token) <= 4096 and BEARER_TOKEN_PATTERN.fullmatch(token) is not None


def _configure_voice_notes(app: FastAPI, archive_token: str) -> None:
    token = os.getenv("VOICE_NOTE_TOKEN")
    plugin_token = os.getenv("VOICE_NOTE_PLUGIN_TOKEN")
    port = os.getenv("VOICE_NOTE_PLUGIN_PORT")
    if token is None and plugin_token is None and port is None:
        return
    if not token or not plugin_token or not port:
        raise ConfigError("incomplete voice note configuration")
    if not _valid_bearer(token) or not _valid_bearer(plugin_token):
        raise ConfigError("invalid voice note token")
    if len({token, plugin_token, archive_token}) != 3:
        raise ConfigError("voice note and archive tokens must be distinct")
    if not re.fullmatch(r"[1-9][0-9]{0,4}", port) or int(port) > 65535:
        raise ConfigError("invalid VOICE_NOTE_PLUGIN_PORT")

    from .voice_notes import install_voice_notes
    install_voice_notes(app, token, plugin_token, int(port))


def build_app(token: str, output_path: Path, *, archive_path: Path | None = None,
              environment: str = "production") -> FastAPI:
    if not _valid_bearer(token):
        raise ConfigError("CALL_LOG_INGEST_TOKEN required")

    if archive_path is not None and archive_path.resolve() == output_path.resolve():
        raise ConfigError("archive and legacy output must use separate paths")

    app = FastAPI(
        title="call-log-receiver",
        docs_url=None,
        redoc_url=None,
        openapi_url=None,
    )
    app.add_middleware(BodyLimitMiddleware, expected_token=token)
    app.add_exception_handler(RequestValidationError, _validation_error_handler)

    _configure_voice_notes(app, token)
    authorize = create_secret_guard(token)

    @app.get("/v1/health")
    def health(_: None = Depends(authorize)):
        return {"status": "ok"}

    def store_snapshot(payload: CallSummariesPayload) -> dict[str, str]:
        # A category is preserved when it is absent OR explicitly null; only a provided list
        # (including an empty one) replaces it. This keeps the "no permission => preserve" and
        # "granted but empty => wipe" semantics distinct regardless of how a client encodes
        # "not provided".
        if not _write_if_newer(
            output_path,
            payload.model_dump(mode="json", exclude_none=True),
            preserve_existing_contacts=payload.contacts is None,
            preserve_existing_messages=payload.messages is None,
        ):
            raise HTTPException(status_code=status.HTTP_409_CONFLICT, detail="stale snapshot")
        return {"status": "accepted"}

    @app.post("/v1/call-summaries", status_code=201)
    def upload_call_summaries(payload: CallSummariesPayload, _: None = Depends(authorize)):
        return store_snapshot(payload)

    @app.post("/v1/phone-data", status_code=201)
    def upload_phone_data(payload: CallSummariesPayload, _: None = Depends(authorize)):
        return store_snapshot(payload)

    if archive_path is not None:
        from .archive import install_archive
        install_archive(app, authorize, archive_path, environment)

    return app


def build_argument_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser()
    parser.add_argument("--bind", help="WireGuard bind host")
    parser.add_argument("--port", type=int, default=8443)
    parser.add_argument("--output", help="Legacy output snapshot path")
    parser.add_argument("--archive", help="Opt-in v2 archive database path")
    parser.add_argument("--environment", choices=("production", "sandbox"), help="Archive environment")
    parser.add_argument("--cert", help="Path to PEM certificate")
    parser.add_argument("--key", help="Path to PEM key")
    return parser


def _bound_bind_host(bind: str) -> str:
    try:
        address = ipaddress.ip_address(bind)
    except ValueError as exc:
        raise SystemExit("explicit private WireGuard IP address required") from exc
    if not any(address in network for network in PRIVATE_BIND_NETWORKS):
        raise SystemExit("explicit WireGuard bind host required")
    return str(address)


def _bound_port(port: int | None) -> int:
    if port is None or not (1 <= port <= 65535):
        raise SystemExit("port must be between 1 and 65535")
    return port


def _resolve_required_value(arg: str | None, env: str, error_message: str) -> str:
    value = arg if arg else os.environ.get(env)
    if not value:
        raise SystemExit(error_message)
    return value


def _validate_tls_files(cert: str, key: str) -> None:
    cert_path = Path(cert)
    key_path = Path(key)
    if not cert_path.is_file() or not key_path.is_file():
        raise SystemExit("TLS certificate and key must be regular files")
    if stat.S_IMODE(key_path.stat().st_mode) & 0o077:
        raise SystemExit("TLS key must not be accessible by group or others")


def main(argv: list[str] | None = None) -> None:
    args = build_argument_parser().parse_args(argv)
    token = _resolve_required_value(None, "CALL_LOG_INGEST_TOKEN", "CALL_LOG_INGEST_TOKEN required")
    output = _resolve_required_value(args.output, "CALL_LOG_INGEST_OUTPUT", "CALL_LOG_INGEST_OUTPUT required")

    bind = _bound_bind_host(
        _resolve_required_value(args.bind, "CALL_LOG_INGEST_BIND", "CALL_LOG_INGEST_BIND required"),
    )
    port = _bound_port(args.port)
    cert = _resolve_required_value(args.cert, "CALL_LOG_INGEST_TLS_CERT", "TLS cert required")
    key = _resolve_required_value(args.key, "CALL_LOG_INGEST_TLS_KEY", "TLS key required")
    _validate_tls_files(cert, key)

    archive = args.archive or os.environ.get("BRIDGE_ARCHIVE_PATH")
    environment = args.environment or os.environ.get("BRIDGE_ENVIRONMENT", "production")
    app = build_app(token=token, output_path=Path(output),
                    archive_path=Path(archive) if archive else None, environment=environment)
    uvicorn.run(
        app,
        host=bind,
        port=port,
        ssl_certfile=cert,
        ssl_keyfile=key,
        log_level="info",
        access_log=False,
    )


if __name__ == "__main__":  # pragma: no cover - console entrypoint is tested through main()
    logging.basicConfig(level=logging.INFO)
    main()
