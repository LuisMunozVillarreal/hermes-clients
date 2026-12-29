"""Artifact scope gate for the calls/SMS/WireGuard branch.

HERMES_CLIENTS_APK=/path/to.apk ANDROID_HOME=/path/to/sdk python3 tools/test_apk_scope.py
Run after assembleDebug. Test the packaged artifact, not just source filenames.
"""
import os
from pathlib import Path
import subprocess
import unittest
import zipfile

APK = Path(os.environ.get("HERMES_CLIENTS_APK", "app/build/outputs/apk/production/debug/app-production-debug.apk"))
SDK = Path(os.environ["ANDROID_HOME"])


class ApkScopeTest(unittest.TestCase):
    def test_no_voice_implementation_or_webrtc(self):
        with zipfile.ZipFile(APK) as apk:
            dex = b"".join(apk.read(n) for n in apk.namelist() if n.endswith(".dex"))
            self.assertFalse(b"Lcom/lm3labs/hermesbridge/voice/" in dex, "Unrelated voice classes packaged")
            self.assertFalse(b"Lorg/webrtc/" in dex, "Unrelated WebRTC classes packaged")
            self.assertNotIn("assets/voice-notices.txt", apk.namelist())
            self.assertFalse(any("jingle" in n or "webrtc" in n for n in apk.namelist()))

    def test_foreground_recording_without_live_voice(self):
        xml = subprocess.check_output([
            str(SDK / "build-tools/35.0.0/aapt"), "dump", "xmltree", str(APK),
            "AndroidManifest.xml"], text=True)
        self.assertIn("android.permission.RECORD_AUDIO", xml)
        self.assertIn(".talk.TalkActivity", xml)
        self.assertIn(".talk.TalkSettingsActivity", xml)
        for forbidden in ["android.permission.FOREGROUND_SERVICE_MICROPHONE",
                          "android.permission.MODIFY_AUDIO_SETTINGS", ".voice.VoiceActivity"]:
            self.assertNotIn(forbidden, xml)
        self.assertIn("com.wireguard.android.backend.GoBackend$VpnService", xml)

    def test_no_voice_launcher_resources(self):
        resources = subprocess.check_output([
            str(SDK / "build-tools/35.0.0/aapt"), "dump", "--values", "resources", str(APK)], text=True)
        self.assertNotIn("btn_live_voice", resources)
        self.assertNotIn("voice_title", resources)
        self.assertNotIn('"Live voice"', resources)
        self.assertIn("vpn_settings", resources)


if __name__ == "__main__":
    unittest.main(verbosity=2)
