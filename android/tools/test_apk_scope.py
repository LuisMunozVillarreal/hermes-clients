"""Artifact scope gate for Bridge calls/SMS/WireGuard and foreground Live voice.

HERMES_CLIENTS_APK=/path/to.apk ANDROID_HOME=/path/to/sdk python3 tools/test_apk_scope.py
Run after assembleDebug. Test the packaged artifact, not just source filenames.
"""
import hashlib
import os
from pathlib import Path
import subprocess
import unittest
import zipfile

APK = Path(os.environ.get("HERMES_CLIENTS_APK", "app/build/outputs/apk/production/debug/app-production-debug.apk"))
SDK = Path(os.environ["ANDROID_HOME"])


class ApkScopeTest(unittest.TestCase):
    def test_voice_and_vpn_implementations_and_notices_are_packaged(self):
        with zipfile.ZipFile(APK) as apk:
            dex = b"".join(apk.read(n) for n in apk.namelist() if n.endswith(".dex"))
            for required in (b"Lcom/lm3labs/hermesbridge/voice/VoiceActivity;",
                             b"Lorg/webrtc/PeerConnection;",
                             b"Lcom/wireguard/android/backend/GoBackend;"):
                self.assertIn(required, dex)
            names = apk.namelist()
            self.assertTrue(any(n.endswith("/libjingle_peerconnection_so.so") for n in names))
            self.assertTrue(any(n.endswith("/libwg-go.so") for n in names))
            notices = apk.read("assets/voice-notices.txt").decode("utf-8")
            self.assertIn("io.github.webrtc-sdk:android:137.7151.04", notices)
            third_party = notices.split("=== Complete WebRTC third-party notices ===\n\n", 1)[1]
            self.assertEqual(
                "d1f9382c6878ac024155fd6d44a5977329108bb8b0a01cea40e4a2f1d7de252e",
                hashlib.sha256(third_party.encode("utf-8")).hexdigest(),
            )

    def test_recorded_notes_and_live_voice_without_background_microphone(self):
        xml = subprocess.check_output([
            str(SDK / "build-tools/35.0.0/aapt"), "dump", "xmltree", str(APK),
            "AndroidManifest.xml"], text=True)
        self.assertIn("android.permission.RECORD_AUDIO", xml)
        microphone = next(block for block in xml.split("E: uses-feature")[1:]
                          if "android.hardware.microphone" in block.split("E:", 1)[0])
        self.assertRegex(microphone.split("E:", 1)[0], r"android:required.*\)0x0\b")
        self.assertIn(".conversations.WorkspaceActivity", xml)
        for required in ("android.permission.MODIFY_AUDIO_SETTINGS", ".voice.VoiceActivity",
                         "android.permission.READ_CALL_LOG", "android.permission.READ_SMS",
                         "android.permission.READ_CONTACTS", ".ui.ReceiverActivity"):
            self.assertIn(required, xml)
        for forbidden in ["android.permission.FOREGROUND_SERVICE_MICROPHONE",
                          "android.permission.CAMERA", "com.wireguard.android.permission.CONTROL_TUNNELS"]:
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

    def test_voice_entry_and_phone_settings_resources_are_packaged(self):
        resources = subprocess.check_output([
            str(SDK / "build-tools/35.0.0/aapt"), "dump", "--values", "resources", str(APK)], text=True)
        for required in ("btn_live_voice", "voice_title", '"Live voice"', "vpn_settings"):
            self.assertIn(required, resources)

    def test_existing_flavor_identity_and_version_are_preserved(self):
        badging = subprocess.check_output([
            str(SDK / "build-tools/35.0.0/aapt"), "dump", "badging", str(APK)], text=True)
        if APK.name in ("app-emulator-debug.apk", "tested.apk"):
            code = int(os.environ["BRIDGE_CI_VERSION_CODE"]) if APK.name == "tested.apk" else 1
            self.assertIn(f"package: name='com.lm3labs.hermesbridge.ci' versionCode='{code}' versionName='3.1-emulator'", badging)
            return
        sandbox = APK.name == "app-sandbox-debug.apk"
        package = "com.lm3labs.hermesbridge.testing" if sandbox else "com.lm3labs.hermesbridge"
        version = "3.1-testing" if sandbox else "3.1"
        self.assertIn(f"package: name='{package}' versionCode='22' versionName='{version}'", badging)


if __name__ == "__main__":
    unittest.main(verbosity=2)
