"""Inert, on-demand previews of private snapshots returned by Media.get."""

import asyncio
import base64
import os
import re
import stat
import zipfile
import zlib
from pathlib import Path
from xml.etree.ElementTree import TreeBuilder
from xml.parsers import expat

from .media import MAX_BYTES, _open_artifact

MAX_PNG = 6 * 1024 * 1024
PDF_TIMEOUT = 10
MAX_TEXT = 65536
MAX_XML = 4 * 1024 * 1024
OFFICE = {
    "application/vnd.openxmlformats-officedocument.wordprocessingml.document": "docx",
    "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet": "xlsx",
    "application/vnd.openxmlformats-officedocument.presentationml.presentation": "pptx",
}
_slots = asyncio.Semaphore(2)


async def _pdf(stream, page):
    # Pass the already checked descriptor, never a file name, URL or output path.
    try:
        proc = await asyncio.create_subprocess_exec(
            "pdftoppm", "-f", str(page), "-l", str(page), "-singlefile", "-scale-to", "1400", "-png", "-",
            stdin=stream, stdout=asyncio.subprocess.PIPE, stderr=asyncio.subprocess.DEVNULL,
            env={"PATH": os.environ.get("PATH", os.defpath)},
        )
    except OSError:
        raise RuntimeError("PDF renderer unavailable") from None
    try:
        async with asyncio.timeout(PDF_TIMEOUT):
            assert proc.stdout is not None
            try:
                await proc.stdout.readexactly(MAX_PNG + 1)
                raise ValueError("Preview too large")
            except asyncio.IncompleteReadError as end:
                png = end.partial
            if await proc.wait() or not png.startswith(b"\x89PNG\r\n\x1a\n"):
                raise ValueError("PDF page unavailable")
    except TimeoutError:
        raise RuntimeError("PDF preview timed out") from None
    finally:
        if proc.returncode is None:
            proc.kill()
            await proc.communicate()  # Drain the pipe after killing, including on cancellation.
    return {"page": page, "image": "data:image/png;base64," + base64.b64encode(png).decode("ascii")}


def _xml(data):
    # Parse local names only. Reject DTDs before entity expansion, even in UTF-16.
    parser = expat.ParserCreate()
    tree = TreeBuilder()
    depth = nodes = 0

    def reject(*args):
        raise ValueError("Unsafe document")

    def start(name, attrs):
        nonlocal depth, nodes
        depth += 1
        nodes += 1
        if depth > 80 or nodes > 100000:
            reject()
        tree.start(name.rsplit(":", 1)[-1], attrs)

    def end(name):
        nonlocal depth
        depth -= 1
        tree.end(name.rsplit(":", 1)[-1])

    parser.StartDoctypeDeclHandler = reject
    parser.StartElementHandler = start
    parser.EndElementHandler = end
    parser.CharacterDataHandler = tree.data
    parser.Parse(data, True)
    return tree.close()


def _chunks(archive, kind):
    remaining = MAX_XML

    def read(name):
        nonlocal remaining
        part = archive.getinfo(name)
        remaining -= part.file_size
        if remaining < 0 or part.flag_bits & 1 or part.compress_type not in (zipfile.ZIP_STORED, zipfile.ZIP_DEFLATED):
            raise ValueError("Unsupported document")
        # Unbounded ZipFile.read can inflate past a forged uncompressed size.
        with archive.open(part) as member:
            return _xml(member.read(part.file_size + 1))

    if kind == "docx":
        parts = [(0, "word/document.xml")]
    else:
        prefix = "xl/worksheets/sheet" if kind == "xlsx" else "ppt/slides/slide"
        parts = sorted((int(match[1]), name) for name in archive.namelist()
                       if (match := re.fullmatch(prefix + r"([0-9]{1,6})\.xml", name)))
        if not parts or len(parts) > 256:
            raise ValueError("Invalid document")
    shared = []
    if kind == "xlsx" and "xl/sharedStrings.xml" in archive.namelist():
        shared = ["".join(t.text or "" for t in si.iter("t")) for si in read("xl/sharedStrings.xml").findall("si")]
    for number, name in parts:
        root = read(name)
        if kind == "xlsx":
            yield f"\nSheet {number}\n"
            for row in root.iter("row"):
                for index, cell in enumerate(row.findall("c")):
                    if index:
                        yield "\t"
                    value = cell.findtext("v", "")  # Cached values only, never formulas.
                    if cell.get("t") == "s":
                        ref = int(value) if value.isdecimal() else -1
                        value = shared[ref] if 0 <= ref < len(shared) else ""
                    elif cell.get("t") == "inlineStr":
                        value = "".join(t.text or "" for t in cell.iter("t"))
                    yield value
                yield "\n"
        else:
            if kind == "pptx":
                yield f"\nSlide {number}\n"
            for node in root.iter():
                if node.tag == "t":
                    yield node.text or ""
                elif node.tag in ("p", "br"):
                    yield "\n"
                elif node.tag == "tab":
                    yield "\t"


def _office(stream, kind):
    # Only standard, comment-free ZIP: 22-byte end record, no preceding 20-byte
    # ZIP64 locator. Bound the directory before ZipFile builds its in-memory index.
    stream.seek(-42, os.SEEK_END)
    tail = stream.read(42)
    if (tail[20:24] != b"PK\x05\x06" or tail[-2:] != b"\0\0" or tail.startswith(b"PK\x06\x07")
            or int.from_bytes(tail[32:36], "little") > 512 * 1024):
        raise ValueError("Unsupported archive")
    with zipfile.ZipFile(stream) as archive:
        if len(archive.namelist()) != len(set(archive.namelist())):
            raise ValueError("Duplicate document parts")
        output = []
        left = MAX_TEXT
        for chunk in _chunks(archive, kind):
            output.append(chunk[:left])
            left -= len(chunk)
            if left < 0:
                break
        return {"text": "".join(output).strip(), "truncated": left < 0}


async def preview(item: dict, page: int) -> dict:
    if type(page) is not int or not 1 <= page <= 10000:
        raise ValueError("Invalid page")
    path = Path(item["path"])
    office = OFFICE.get(item["type"])
    if path.anchor != "/" or ".." in path.parts or not (item["type"] == "application/pdf" or office and page == 1):
        raise ValueError("Unsupported preview")
    async with _slots:
        try:
            with _open_artifact(path) as stream:
                info = os.fstat(stream.fileno())
                if (not stat.S_ISREG(info.st_mode) or info.st_nlink != 1 or info.st_mode & 0o077
                        or info.st_uid != os.getuid() or not 0 < info.st_size == item["size"] <= MAX_BYTES):
                    raise ValueError("Invalid snapshot")
                if office:
                    return await asyncio.to_thread(_office, stream, office)
                return await _pdf(stream, page)
        except (OSError, EOFError, zipfile.BadZipFile, expat.ExpatError, zlib.error, LookupError, ValueError):
            raise ValueError("Preview unavailable") from None
