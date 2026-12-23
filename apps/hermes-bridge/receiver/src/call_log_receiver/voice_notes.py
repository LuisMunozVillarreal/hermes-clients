"""Private bridge to the loopback voice note plugin."""

import asyncio
import json
import re
import secrets

import httpcore
from fastapi import FastAPI, HTTPException, Request
from starlette.requests import ClientDisconnect

NOTE_ID = re.compile(r"[a-f0-9]{8}-(?:[a-f0-9]{4}-){3}[a-f0-9]{12}")
MAX_AUDIO_BYTES = 8 * 1024 * 1024
MAX_ACK_BYTES = 4096
PLUGIN_TIMEOUT = 180.0


async def _read_audio(request: Request) -> bytes:
    media = request.headers.getlist("content-type")
    if (
        len(media) != 1
        or media[0].lower() != "audio/mp4"
        or "content-encoding" in request.headers
    ):
        raise HTTPException(415, "expected audio/mp4")

    lengths = request.headers.getlist("content-length")
    declared = None
    if lengths:
        if len(lengths) != 1 or not re.fullmatch(r"[0-9]+", lengths[0]):
            raise HTTPException(400, "invalid content length")
        digits = lengths[0].lstrip("0") or "0"
        if len(digits) > len(str(MAX_AUDIO_BYTES)) or int(digits) > MAX_AUDIO_BYTES:
            raise HTTPException(413, "voice note too large")
        declared = int(digits)

    # Validate the entire upload before the plugin sees even a partial note.
    data = bytearray()
    try:
        async for chunk in request.stream():
            if len(data) + len(chunk) > MAX_AUDIO_BYTES:
                raise HTTPException(413, "voice note too large")
            data.extend(chunk)
    except ClientDisconnect:
        raise HTTPException(400, "incomplete upload") from None
    if not data or (declared is not None and declared != len(data)):
        raise HTTPException(400, "invalid voice note")
    return bytes(data)


def _unique_fields(pairs: list[tuple[str, object]]) -> dict[str, object]:
    fields = dict(pairs)
    if len(fields) != len(pairs):
        raise ValueError("duplicate field")
    return fields


async def _acknowledgment(response: httpcore.Response, note_id: str) -> dict[str, str]:
    if response.status != 200:
        status = (
            response.status
            if response.status in {400, 409, 413, 415, 422, 429, 503}
            else 502
        )
        raise HTTPException(status, "voice note not acknowledged")

    media = [
        value.partition(b";")[0].strip().lower()
        for key, value in response.headers
        if key.lower() == b"content-type"
    ]
    if media != [b"application/json"]:
        raise HTTPException(502, "invalid plugin response")
    body = bytearray()
    async for chunk in response.aiter_stream():
        if len(body) + len(chunk) > MAX_ACK_BYTES:
            raise HTTPException(502, "invalid plugin response")
        body.extend(chunk)
    try:
        ack = json.loads(body.decode("utf-8"), object_pairs_hook=_unique_fields)
    except (ValueError, RecursionError):
        raise HTTPException(502, "invalid plugin response") from None
    if (
        not isinstance(ack, dict)
        or set(ack) != {"id", "thread_id"}
        or ack["id"] != note_id
    ):
        raise HTTPException(502, "invalid plugin response")
    thread_id = ack["thread_id"]
    if (
        not isinstance(thread_id, str)
        or not re.fullmatch(r"[1-9][0-9]{0,19}", thread_id)
        or int(thread_id) >= 2**64
    ):
        raise HTTPException(502, "invalid plugin response")
    return {"id": note_id, "thread_id": thread_id}


async def _forward(port: int, token: str, note_id: str, audio: bytes) -> dict[str, str]:
    url = f"http://127.0.0.1:{port}/v1/voice-notes/{note_id}"
    headers = [("Authorization", f"Bearer {token}"), ("Content-Type", "audio/mp4")]
    # Direct transport: no environment proxies, redirects, cookies or URL access logs.
    try:
        async with (
            asyncio.timeout(PLUGIN_TIMEOUT),
            httpcore.AsyncConnectionPool() as pool,
            pool.stream(
                "POST",
                url,
                headers=headers,
                content=audio,
                extensions={"timeout": {"connect": 3.0, "write": 10.0}},
            ) as response,
        ):
            return await _acknowledgment(response, note_id)
    except (TimeoutError, httpcore.TimeoutException):
        raise HTTPException(504, "voice note plugin timed out") from None
    except (httpcore.NetworkError, httpcore.ProtocolError):
        raise HTTPException(502, "voice note plugin unavailable") from None


def install_voice_notes(app: FastAPI, token: str, plugin_token: str, port: int) -> None:
    expected = f"Bearer {token}".encode("ascii")

    @app.post("/v1/voice-notes")
    @app.post("/v1/voice-notes/{note_id:path}")
    async def upload_voice_note(request: Request) -> dict[str, str]:
        credentials = request.headers.getlist("authorization")
        if len(credentials) != 1 or not secrets.compare_digest(
            credentials[0].encode("latin-1"), expected
        ):
            raise HTTPException(401, "unauthorized")
        note_id = request.path_params.get("note_id", "")
        if not NOTE_ID.fullmatch(note_id) or b"%" in request.scope.get("raw_path", b""):
            raise HTTPException(400, "invalid voice note id")
        return await _forward(port, plugin_token, note_id, await _read_audio(request))
