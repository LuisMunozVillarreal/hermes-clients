from __future__ import annotations

import argparse
import ipaddress
import logging
import os
import re
import secrets
import stat
from pathlib import Path
from typing import Final

import orjson
from fastapi import FastAPI, Header, HTTPException, Request, status
from fastapi.exceptions import RequestValidationError
from fastapi.responses import JSONResponse
import uvicorn
from starlette.types import ASGIApp, Receive, Scope, Send

from .archive import install_archive

MAX_BODY_BYTES: Final = 16 * 1024 * 1024
AUTHENTICATED_PATHS: Final = frozenset({"/archive", "/reconcile", "/batches"})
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

        if scope["path"] not in AUTHENTICATED_PATHS:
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


def build_app(token: str, archive_path: Path, *, environment: str = "production") -> FastAPI:
    if not _valid_bearer(token):
        raise ConfigError("CALL_LOG_INGEST_TOKEN required")

    app = FastAPI(
        title="call-log-receiver",
        docs_url=None,
        redoc_url=None,
        openapi_url=None,
    )
    app.add_middleware(BodyLimitMiddleware, expected_token=token)
    app.add_exception_handler(RequestValidationError, _validation_error_handler)

    _configure_voice_notes(app, token)
    install_archive(app, create_secret_guard(token), archive_path, environment)
    return app


def build_argument_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser()
    parser.add_argument("--bind", help="WireGuard bind host")
    parser.add_argument("--port", type=int, default=8443)
    parser.add_argument("--archive", help="SQLite archive database path")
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
    archive = _resolve_required_value(args.archive, "BRIDGE_ARCHIVE_PATH", "BRIDGE_ARCHIVE_PATH required")

    bind = _bound_bind_host(
        _resolve_required_value(args.bind, "CALL_LOG_INGEST_BIND", "CALL_LOG_INGEST_BIND required"),
    )
    port = _bound_port(args.port)
    cert = _resolve_required_value(args.cert, "CALL_LOG_INGEST_TLS_CERT", "TLS cert required")
    key = _resolve_required_value(args.key, "CALL_LOG_INGEST_TLS_KEY", "TLS key required")
    _validate_tls_files(cert, key)

    environment = args.environment or os.environ.get("BRIDGE_ENVIRONMENT", "production")
    app = build_app(token=token, archive_path=Path(archive), environment=environment)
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
