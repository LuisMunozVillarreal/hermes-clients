"""Exercise previewing actual private snapshots without any live services."""

import base64
import io
import shutil
import struct
import tempfile
import unittest
import zipfile
from pathlib import Path
from unittest.mock import patch

from plugin.backend.media import Media
from plugin.backend.previews import preview


def two_pages():
    # Different aspect ratios let us verify page selection without an image library.
    data = b"%PDF-1.4\n"
    offsets = []
    for body in (
        "/Type /Catalog /Pages 2 0 R",
        "/Type /Pages /Kids [3 0 R 4 0 R] /Count 2 /Resources <<>>",
        "/Type /Page /Parent 2 0 R /MediaBox [0 0 200 400]",
        "/Type /Page /Parent 2 0 R /MediaBox [0 0 400 200]",
    ):
        offsets.append(len(data))
        data += f"{len(offsets)} 0 obj << {body} >> endobj\n".encode()
    start = len(data)
    data += b"xref\n0 5\n0000000000 65535 f \n"
    for offset in offsets:
        data += f"{offset:010} 00000 n \n".encode()
    return data + f"trailer << /Root 1 0 R /Size 5 >>\nstartxref\n{start}\n%%EOF\n".encode()


class PreviewTest(unittest.IsolatedAsyncioTestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.media = Media(Path(temp.name))

    async def item(self, name, data):
        ref = await self.media.save(name, "", data, False)
        return await self.media.get(ref["id"])

    async def office(self, extension, parts):
        data = io.BytesIO()
        with zipfile.ZipFile(data, "w", zipfile.ZIP_DEFLATED) as archive:
            for name, xml in parts.items():
                archive.writestr(name, xml)
        return await self.item("example." + extension, data.getvalue())

    async def test_word_and_slides_join_runs_ignore_unrelated_parts(self):
        word = await self.office("docx", {
            "word/document.xml": '<w:document xmlns:w="urn:word"><w:body><w:p><w:r><w:t>Hé</w:t></w:r>'
                                 '<w:r><w:t>llo &amp; &lt;img&gt;</w:t></w:r></w:p>'
                                 '<w:p><w:r><w:t>World</w:t></w:r></w:p></w:body></w:document>',
            "word/comments.xml": "<t>hidden</t>",
        })
        self.assertEqual((await preview(word, 1))["text"], "Héllo & <img>\nWorld")
        slides = await self.office("pptx", {
            "ppt/slides/slide10.xml": '<a:p xmlns:a="urn:drawing"><a:r><a:t>End</a:t></a:r></a:p>',
            "ppt/slides/slide2.xml": '<a:p xmlns:a="urn:drawing"><a:r><a:t>Start</a:t></a:r></a:p>',
            "ppt/notesSlides/notesSlide1.xml": "<t>hidden</t>",
        })
        text = (await preview(slides, 1))["text"]
        self.assertLess(text.index("Start"), text.index("End"))
        self.assertNotIn("hidden", text)

    async def test_sheet_shared_inline_and_cached_values_not_formula_code(self):
        book = await self.office("xlsx", {
            "xl/sharedStrings.xml": '<sst xmlns="urn:sheet"><si><t>unused</t></si>'
                                    '<si><r><t>To</t></r><r><t>tal</t></r></si></sst>',
            "xl/worksheets/sheet1.xml": '<worksheet xmlns="urn:sheet"><sheetData><row>'
                                        '<c t="s"><v>1</v></c><c t="inlineStr"><is><t>due</t></is></c>'
                                        '<c><f>SUM(2,3)</f><v>5</v></c></row></sheetData></worksheet>',
        })
        text = (await preview(book, 1))["text"]
        self.assertIn("Total\tdue\t5", text)
        self.assertNotIn("unused", text)
        self.assertNotIn("SUM", text)

    async def test_office_limits_and_unsafe_xml(self):
        dtd = '<!DOCTYPE t [<!ENTITY e "expanded">]><t>&e;</t>'
        for xml in (dtd, dtd.encode("utf-16"), '<t>', '<t>' + 'x' * 5_000_000 + '</t>'):
            item = await self.office("docx", {"word/document.xml": xml})
            with self.assertRaises(ValueError):
                await preview(item, 1)
        item = await self.office("docx", {"word/document.xml": "<t>" + "Z" * 70000 + "</t>"})
        result = await preview(item, 1)
        self.assertTrue(result["truncated"])
        self.assertLessEqual(len(result["text"]), 65536)
        with self.assertRaises(ValueError):
            await preview(item, 2)

    async def test_archive_reads_have_an_explicit_decompression_limit(self):
        item = await self.office("docx", {"word/document.xml": "<t>Valid</t>"})
        read = zipfile.ZipExtFile.read

        def bounded(part, n=-1):
            self.assertTrue(0 < n <= 4 * 1024 * 1024 + 1)
            return read(part, n)

        with patch.object(zipfile.ZipExtFile, "read", bounded):
            self.assertEqual((await preview(item, 1))["text"], "Valid")

    @unittest.skipUnless(shutil.which("pdftoppm"), "PDF previews need Poppler")
    async def test_real_pdf_one_bounded_image_per_page(self):
        item = await self.item("example.pdf", two_pages())
        for page in (1, 2):
            result = await preview(item, page)
            self.assertEqual(result["page"], page)
            prefix, payload = result["image"].split(",")
            self.assertEqual(prefix, "data:image/png;base64")
            png = base64.b64decode(payload, validate=True)
            self.assertTrue(png.startswith(b"\x89PNG\r\n\x1a\n"))
            width, height = struct.unpack(">II", png[16:24])
            self.assertLessEqual(max(width, height), 1600)
            self.assertEqual(width > height, page == 2)
        with self.assertRaises(ValueError):
            await preview(item, 3)

    async def test_invalid_page_and_nonprivate_files_never_reach_renderer(self):
        item = await self.item("example.pdf", two_pages())
        with patch("asyncio.create_subprocess_exec") as launch:
            for page in (0, -1, 1.5, True, "1", 10**10):
                with self.assertRaises(ValueError):
                    await preview(item, page)
            path = Path(item["path"])
            link = path.with_suffix(".link")
            link.symlink_to(path)
            with self.assertRaises(ValueError):
                await preview(dict(item, path=str(link)), 1)
            path.chmod(0o644)
            with self.assertRaises(ValueError):
                await preview(item, 1)
            launch.assert_not_called()

    @unittest.skipUnless(shutil.which("pdftoppm"), "PDF previews need Poppler")
    async def test_pdf_timeout_and_output_cap(self):
        item = await self.item("example.pdf", two_pages())
        with patch("plugin.backend.previews.MAX_PNG", 32), self.assertRaises(ValueError):
            await preview(item, 1)
        with patch("plugin.backend.previews.PDF_TIMEOUT", 0), self.assertRaises(RuntimeError):
            await preview(item, 1)
