from pathlib import Path
import tempfile
import unittest
from zipfile import ZipFile


class BuildTest(unittest.TestCase):
    def test_apk(self):
        from external.build import build
        with tempfile.TemporaryDirectory() as tmp:
            with ZipFile(build(Path(tmp))) as apk:
                self.assertIn('lib/x86_64/libwg-go.so', apk.namelist())
                self.assertIn('Lcom/wireguard/android/backend/GoBackend;'.encode(), apk.read('classes.dex'))
                self.assertNotIn('lib/x86_64/libwg.so', apk.namelist())
