"""Offline fixtures only. Never invoke a live transcription backend."""

import asyncio
import io
import os
import sys
import tempfile
import threading
import time
import unittest
import wave
from pathlib import Path
from unittest.mock import Mock, patch

from plugin.backend import media


class MediaTest(unittest.IsolatedAsyncioTestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.base = Path(temp.name)
        self.store = self.base / "private"
        self.outputs = self.base / "output"
        self.outputs.mkdir()
        env = patch.dict(os.environ, HERMES_CLIENTS_ARTIFACT_ROOTS=str(self.outputs))
        env.start()
        self.addCleanup(env.stop)
        self.media = media.Media(self.store)

    async def test_private_persistent_files_with_same_name(self):
        first = await self.media.save("my notes.txt", "text/plain", b"one", False)
        second = await self.media.save("my notes.txt", "text/plain", b"two", False)
        self.assertNotEqual(first["id"], second["id"])
        self.assertEqual(first, {"id": first["id"], "name": "my notes.txt",
                                 "type": "text/plain", "size": 3})
        reopened = media.Media(self.store)
        for ref, data in [(first, b"one"), (second, b"two")]:
            entry = await reopened.get(ref["id"])
            path = Path(entry.pop("path"))
            self.assertEqual(entry, ref)
            self.assertTrue(path.is_absolute() and path.is_relative_to(self.store))
            self.assertEqual(path.read_bytes(), data)
            self.assertEqual(path.stat().st_mode & 0o777, 0o600)
            self.assertEqual(path.parent.stat().st_mode & 0o777, 0o700)
            self.assertEqual(path.suffix, ".txt")
        for bad in ("../output", first["id"] + ".txt", "0" * 32, None, []):
            with self.assertRaises(ValueError):
                await reopened.get(bad)
        path.unlink()
        path.symlink_to(self.base / "absent")
        with self.assertRaises(ValueError):
            await reopened.get(second["id"])

    async def test_untrusted_name_and_type_cannot_select_active_content(self):
        for name in ("../bad.txt", r"C:\x.jpg", ".env", "bad\r\nname.txt", "x\x00", "..", "a\u202eexe.jpg",
                     "CON.txt", ":stream", "", "X" * 256, None):
            with self.subTest(name=name), self.assertRaises(ValueError):
                await self.media.save(name, "text/plain", b"xx", False)
        for name in ("x.png", "x.svg", "x.html", "x.cmd", "x.pdf", "x.exe"):
            ref = await self.media.save(name, "image/png\r\nFake: x", b"<svg onload='x()'/>", False)
            self.assertEqual(ref["type"], "application/octet-stream")
            self.assertTrue(ref["name"].endswith(".bin"))
        png = b"\x89PNG\r\n\x1a\n" + b"\x00\x00\x00\rIHDR"
        ref = await self.media.save("photo.png", "text/html", png, False)
        self.assertEqual(ref["type"], "image/png")
        with patch.object(media, "MAX_BYTES", 3):
            for data in (b"", b"abcd"):
                with self.assertRaises(ValueError):
                    await self.media.save("x.txt", "text/plain", data, False)

    async def test_stt_uses_saved_audio_only_for_voice_and_persists_transcript(self):
        loop_thread = threading.get_ident()
        audio = b"\x1aE\xdf\xa3\x9fB\x86\x81\x01webmA_OPUS"

        def transcribe(path):
            self.assertNotEqual(threading.get_ident(), loop_thread)
            self.assertEqual(Path(path).read_bytes(), audio)
            self.assertEqual(Path(path).suffix, ".webm")
            return {"success": True, "transcript": "  ¿Hola?  ", "provider": "not-public"}

        backend = Mock()
        backend.transcribe_audio.side_effect = transcribe
        with patch.dict(sys.modules, {"speech.transcription.transcriber": backend}):
            voice = await self.media.save("clip.webm", "audio/webm;codecs=opus", audio, True)
            ordinary = await self.media.save("clip.ogg", "audio/ogg", b"OggS\x00OpusHead", False)
            with self.assertRaises(ValueError):
                await self.media.save("clip.webm", "audio/webm", b"#EXTM3U", True)
        backend.transcribe_audio.assert_called_once()
        self.assertNotIn("transcript", ordinary)
        self.assertEqual(ordinary["type"], "audio/ogg")
        self.assertEqual(voice["type"], "audio/webm")
        self.assertNotIn("provider", voice)
        self.assertEqual(voice["transcript"], "¿Hola?")
        self.assertEqual((await media.Media(self.store).get(voice["id"]))["transcript"], "¿Hola?")

    async def test_stt_failure_removes_audio_and_hides_provider_errors(self):
        backend = Mock()
        backend.transcribe_audio.side_effect = [RuntimeError("provider secret"),
                                                {"success": False, "error": "secret"},
                                                {"success": True, "transcript": " "}]
        with patch.dict(sys.modules, {"speech.transcription.transcriber": backend}):
            for _ in range(3):
                with self.assertRaisesRegex(RuntimeError, "^Voice transcription unavailable$"):
                    await self.media.save("clip.ogg", "audio/ogg", b"OggS\x00OpusHead", True)
        self.assertEqual(backend.transcribe_audio.call_count, 3)
        self.assertFalse(list(self.store.rglob("*.ogg")))

    async def test_message_links_survive_duplicates_pages_and_reconnect(self):
        a, b = [await self.media.save("test.txt", "text/plain", data, False) for data in (b"a", b"b")]
        text = "Review\n\n¿Hola?"
        await self.media.link("s", "r1", [a["id"], a["id"]], text)
        await self.media.link("s", "r1", [a["id"]], text)
        await self.media.link("s", "r2", [b["id"], a["id"]], text)
        with self.assertRaises(ValueError):
            await self.media.link("s", "r1", [b["id"]], text)
        with self.assertRaises(ValueError):
            await self.media.link("s", "bad", [a["id"], "missing"], text)
        now = time.time()
        rows = [dict(id=str(i), role="user", text=text, time=now) for i in range(5)]
        rows[0]["time"] = now - 3600
        rows[1]["role"] = "assistant"
        rows[2]["text"] += " extra words"
        rows[3]["text"] = f'[The user attached an audio file at: /private/1.ogg]\n\n{text}\n[Image]'
        rows[4]["text"] += '\n@image:/private/x.png\n@file:"/private/a file.txt"'
        old_page = await self.media.decorate("s", rows[:3])
        self.assertEqual(old_page, rows[:3])
        self.assertFalse(any(m.get("files") for m in await self.media.decorate("other", rows)))
        result = await self.media.decorate("s", rows)
        self.assertEqual([m.get("files") for m in result], [None, None, None, [a], [b, a]])
        self.assertEqual([m["text"] for m in result[-2:]], [text, text])
        self.assertNotIn("/private", str(result))
        rows.append(dict(rows[0], id="new", time=now + 1))
        reopened = media.Media(self.store)
        self.assertEqual((await reopened.decorate("s", rows))[:-1], result)
        self.assertFalse((await reopened.decorate("s", rows[-1:]))[0].get("files"))
        self.assertEqual(await reopened.decorate("s", rows[3:4]), result[3:4])
        self.assertIn("/private", rows[3]["text"])

    async def test_generated_snapshots_have_stable_ids_without_local_paths(self):
        sub = self.outputs / "nested"
        sub.mkdir()
        pdf = sub / "report one.pdf"
        pdf.write_bytes(b"%PDF-1.7\nexample")
        img = sub / "blank.gif"
        img.write_bytes(b"GIF89a\x01\x00\x01\x00")
        text = (f'Here is a [report](sandbox:{pdf.as_posix().replace(" ", "%20")}).\n'
                f'MEDIA:"{pdf}"\n![Generated]({img})\nMEDIA:{img}\n[Public](https://example.org)')
        rows = [dict(role="assistant", id="1", text=text)]
        page, other = await asyncio.gather(*(self.media.decorate("s", rows) for _ in range(2)))
        self.assertEqual(page, other)
        self.assertNotIn(str(self.outputs), str(page))
        self.assertIn("[Public](https://example.org)", page[0]["text"])
        report, image = page[0]["files"]
        self.assertEqual(report, dict(id=report["id"], name=pdf.name, type="application/pdf", size=pdf.stat().st_size))
        self.assertEqual(image["type"], "image/gif")
        reopened = media.Media(self.store)
        self.assertEqual(await reopened.decorate("s", rows), page)
        pdf.unlink()
        pdf.symlink_to(self.base / "not-shared")
        path = Path((await reopened.get(report["id"]))["path"])
        self.assertTrue(path.is_relative_to(self.store))
        self.assertEqual(path.read_bytes(), b"%PDF-1.7\nexample")
        with patch.dict(os.environ, HERMES_CLIENTS_ARTIFACT_ROOTS=""):
            disabled = media.Media(self.store)
            with self.assertRaises(ValueError):
                await disabled.get(report["id"])
            self.assertFalse((await disabled.decorate("s", rows))[0].get("files"))

    async def test_shared_package_is_a_download_not_an_inline_preview(self):
        package = self.outputs / 'client.apk'
        package.write_bytes(b'PK\x03\x04fixture')
        rows = [{'role': 'assistant', 'id': '1', 'text': f'MEDIA:{package}'}]
        result = await self.media.decorate('s', rows)
        item, = result[0]['files']
        self.assertEqual(item['name'], package.name)
        self.assertEqual(item['type'], 'application/vnd.android.package-archive')

    async def test_generated_files_deny_unsafe_sources(self):
        outside = self.base / "output-other"
        outside.mkdir()
        (outside / "private.txt").write_bytes(b"private")
        (self.outputs / "dir").symlink_to(outside)
        (self.outputs / "link.txt").symlink_to(outside / "private.txt")
        (self.outputs / "hard.txt").hardlink_to(outside / "private.txt")
        (self.outputs / ".hidden").mkdir()
        for name in (".hidden/private.txt", ".env", "auth.json", "credentials.txt", "test.key",
                     "evil.svg", "page.html", "not.png", "ok.txt"):
            (self.outputs / name).write_bytes(b"no preview")
        os.mkfifo(self.outputs / "pipe.txt")
        names = ("dir/private.txt", "link.txt", "hard.txt", "../output-other/private.txt", "pipe.txt",
                 ".hidden/private.txt", ".env", "auth.json", "credentials.txt", "test.key", "evil.svg",
                 "page.html", "not.png", "missing.txt")
        rows = [dict(role="assistant", id="1", text="\n".join(f"MEDIA:{self.outputs / n}" for n in names)
                     + f"\nMEDIA:{outside}/private.txt"),
                dict(role="user", id="2", text=f"MEDIA:{self.outputs}/ok.txt")]
        page = await self.media.decorate("s", rows)
        self.assertFalse(any(m.get("files") for m in page))
        self.assertNotIn(str(self.base), page[0]["text"])
        with patch.object(media, "MAX_BYTES", 3):
            self.assertFalse((await self.media.decorate("s", [dict(rows[1], role="assistant")]))[0].get("files"))

    async def test_never_opens_disallowed_extensions_or_sensitive_paths(self):
        for name in ("private.key", "auth.json", "secrets/shared.txt", "payload.html", ".ssh/id_ed25519",
                     "safe/../other.pdf", "note.log"):
            row = dict(role="assistant", id="1", text=f"MEDIA:{self.outputs / name}")
            with self.subTest(name=name), patch.object(media, "_open_artifact") as source:
                source.side_effect = PermissionError
                await self.media.decorate("s", [row])
                source.assert_not_called()

    async def test_hermes_file_with_spaces_and_unlinked_path_hints(self):
        ref = await self.media.save("example.txt", "text/plain", b"hello", False)
        await self.media.link("s", "r", [ref["id"]], "check it")
        rows = [dict(role="user", id="1", text="check it\n@file:`/private/a b.txt`"),
                dict(role="user", id="2", text="not linked\n[Audio attached at: /private/m.ogg]"),
                dict(role="assistant", id="3", text="[/private/abc](/private/abc)")]
        page = await self.media.decorate("s", rows)
        self.assertNotIn("/private", str(page))
        self.assertEqual(page[0]["files"], [ref])
        self.assertEqual(page[0]["text"], "check it")

    async def test_gateway_upload_ceiling_and_wav_voice(self):
        self.assertEqual(media.MAX_BYTES, 32 * 1024 * 1024)
        buffer = io.BytesIO()
        with wave.open(buffer, "wb") as wav:
            wav.setparams((1, 2, 16000, 0, "NONE", "not compressed"))
            wav.writeframes(bytes(3200))
        backend = Mock()
        backend.transcribe_audio.return_value = {"success": True, "transcript": "fixture"}
        with patch.dict(sys.modules, {"speech.transcription.transcriber": backend}):
            voice = await self.media.save("clip.wav", "audio/wav", buffer.getvalue(), True)
        self.assertEqual(voice["type"], "audio/wav")
        await self.media.link("s", "r", [voice["id"]], "fixture")
        rows = [dict(role="user", id="11", text="[Audio attached at: /private/file.wav | 0m01s]\nfixture\n[Audio]")]
        self.assertEqual((await self.media.decorate("s", rows))[0]["files"], [voice])
