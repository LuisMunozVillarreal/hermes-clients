"""Run the acceptance build in isolation without Gradle, network or an SDK."""
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest


CERT = 'a40da80a59d170caa950cf15c18c454d47a39b26989d8b640ecd745ba71bf5dc'
PACKAGE = 'com.lm3labs.hermesbridge.ci'


class BuildTests(unittest.TestCase):
    def setUp(self):
        self.root = Path(self.enterContext(tempfile.TemporaryDirectory()))
        self.out = self.root / 'build/acceptance'
        scripts = self.root / 'tools/acceptance'
        scripts.mkdir(parents=True)
        for name in ('build.sh', 'identity.py'):
            shutil.copy(Path(__file__).with_name(name), scripts)
        (scripts / 'prepare.py').touch()
        (scripts.parent / 'test_apk_scope.py').write_text(
            "import os; assert os.environ['HERMES_CLIENTS_APK'] == 'build/acceptance/apk/tested.apk'")
        config = self.root / 'build/acceptance-private/build.json'
        config.parent.mkdir(parents=True)
        config.write_text(json.dumps(dict(package=PACKAGE, version_code=42, baseline_version_code=41)))
        self.tool('git', 'echo ' + 'a' * 40)
        self.tool('gradlew', 'echo "$@" >> tasks')
        self.tool('build-tools/35.0.0/apksigner', """
case $1 in
    sign) if [ "${7##*/}" != "${SKIP:-}" ]; then echo "$8" > "$7"; fi ;;
    verify) echo "Signer #1 certificate SHA-256 digest: $CERT" ;;
    *) exit 1 ;;
esac""")
        self.tool('build-tools/35.0.0/aapt', f"""
case $3 in
    */automation.apk) package=com.lm3labs.automation; code=1; version=1.0 ;;
    */baseline.apk) package={PACKAGE}; code=41; version=3.1-emulator ;;
    */tested.apk) package={PACKAGE}; code=42; version=3.1-emulator ;;
    *) exit 1 ;;
esac
if [ "${{3##*/}}" = "${{BAD_APK:-}}" ]; then package=wrong; fi
echo "package: name='$package' versionCode='$code' versionName='$version'"
""")

    def tool(self, name, script):
        path = self.root / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text('#!/bin/sh\nset -eu\n' + script + '\n')
        path.chmod(0o755)

    def build(self, shard, **overrides):
        env = dict(PATH=f"{self.root}:{os.environ['PATH']}", ANDROID_HOME=str(self.root),
                   CERT=CERT, GITHUB_RUN_ID='123', GITHUB_RUN_ATTEMPT='2')
        if shard is not None:
            env['BRIDGE_SHARD'] = shard
        return subprocess.run(['bash', 'tools/acceptance/build.sh'], cwd=self.root,
                              env={**env, **overrides}, capture_output=True, text=True)

    def test_build_and_evidence_by_shard(self):
        for shard in ('setup', 'sync', None, 'probe'):
            with self.subTest(shard=shard):
                tasks = self.root / 'tasks'
                tasks.unlink(missing_ok=True)
                result = self.build(shard)
                self.assertEqual(result.returncode, 0, result.stderr)
                expected = {'tested': (PACKAGE, 42, '3.1-emulator'),
                            'automation': ('com.lm3labs.automation', 1, '1.0')}
                commands = [':app:assembleEmulatorDebug :automation:assembleDebug -PbridgeCiVersionCode=42']
                if shard in (None, 'setup'):
                    expected['baseline'] = (PACKAGE, 41, '3.1-emulator')
                    commands.insert(0, ':app:assembleEmulatorDebug -PbridgeCiVersionCode=41')
                if shard is None:
                    commands.append('lintEmulatorDebug -PbridgeCiVersionCode=42')
                self.assertEqual([line.split(' --')[0] for line in tasks.read_text().splitlines()], commands)
                evidence = json.loads((self.out / 'identity.json').read_text())
                self.assertEqual('baseline_version_code' in evidence, 'baseline' in expected)
                self.assertEqual(evidence['source_sha'], 'a' * 40)
                self.assertEqual(evidence['shard'], shard or 'all')
                self.assertEqual(evidence['engine'], 'uiautomator')
                self.assertEqual(evidence['uiautomator'], '2.3.0')
                self.assertEqual(set(evidence['apk']), set(expected))
                self.assertEqual({p.name for p in (self.out / 'apk').iterdir()},
                                 {n + suffix for n in expected for suffix in ('.apk', '-signature.txt')})
                for name, (package, code, version) in expected.items():
                    data = (self.out / f'apk/{name}.apk').read_bytes()
                    self.assertEqual(evidence['apk'][name], dict(
                        package=package, version_code=code, version_name=version,
                        certificate_sha256=CERT, bytes=len(data), sha256=hashlib.sha256(data).hexdigest()))

    def test_invalid_shard_does_not_build(self):
        for shard in ('', 'all', 'local', 'Sync'):
            with self.subTest(shard=shard):
                self.assertNotEqual(self.build(shard).returncode, 0)
                self.assertFalse((self.root / 'tasks').exists())

    def test_rejects_bad_evidence_even_with_python_optimization(self):
        for overrides in (dict(CERT='0' * 64), dict(CERT=CERT + 'f'), dict(SKIP='tested.apk'),
                          dict(BAD_APK='baseline.apk'), dict(BAD_APK='automation.apk')):
            with self.subTest(overrides=overrides):
                result = self.build('setup', PYTHONOPTIMIZE='1', **overrides)
                self.assertNotEqual(result.returncode, 0)
                self.assertFalse((self.out / 'identity.json').exists())
