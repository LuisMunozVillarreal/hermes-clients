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

    def test_recorded_notes_only_no_live_calls_or_background_microphone(self):
        xml = subprocess.check_output([
            str(SDK / "build-tools/35.0.0/aapt"), "dump", "xmltree", str(APK),
            "AndroidManifest.xml"], text=True)
        self.assertIn("android.permission.RECORD_AUDIO", xml)
        microphone = next(block for block in xml.split("E: uses-feature")[1:]
                          if "android.hardware.microphone" in block.split("E:", 1)[0])
        self.assertRegex(microphone.split("E:", 1)[0], r"android:required.*\)0x0\b")
        self.assertIn(".conversations.WorkspaceActivity", xml)
        for forbidden in ["android.permission.FOREGROUND_SERVICE_MICROPHONE",
                          "android.permission.MODIFY_AUDIO_SETTINGS", ".voice.VoiceActivity"]:
            self.assertNotIn(forbidden, xml)
        self.assertIn("com.wireguard.android.backend.GoBackend$VpnService", xml)

    def test_conversations_are_native(self):
        with zipfile.ZipFile(APK) as apk:
            for name in apk.namelist():
                self.assertFalse(name.lower().endswith(('.html', '.js', '.mjs', '.css')), name)
            dex = b''.join(apk.read(n) for n in apk.namelist() if n.endswith('.dex'))
            for component in ('NativeList', 'NativeThread', 'NativeComposer', 'NativeClient', 'NativeActivityCentre'):
                self.assertIn(('Lcom/lm3labs/hermesbridge/conversations/' + component + ';').encode(), dex, component)
            self.assertFalse(b'Lcom/lm3labs/hermesbridge/conversations/WorkspacePage;' in dex)

    def test_no_voice_launcher_resources(self):
        resources = subprocess.check_output([
            str(SDK / "build-tools/35.0.0/aapt"), "dump", "--values", "resources", str(APK)], text=True)
        self.assertNotIn("btn_live_voice", resources)
        self.assertNotIn("voice_title", resources)
        self.assertNotIn('"Live voice"', resources)
        self.assertIn("vpn_settings", resources)


if __name__ == "__main__":
    unittest.main(verbosity=2)
