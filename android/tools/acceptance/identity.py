"""Bind evidence to the exact signed APKs and checkout, never a later rebuild."""
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess

root = Path(__file__).resolve().parents[2]
out = root / 'build/acceptance'
identity = json.loads((root / 'build/acceptance-private/build.json').read_text())
engine = os.environ.get('BRIDGE_ENGINE', 'maestro')
identity.update(source_sha=subprocess.check_output(['git', 'rev-parse', 'HEAD'], text=True).strip(),
                run_id=os.environ.get('GITHUB_RUN_ID'), run_attempt=os.environ.get('GITHUB_RUN_ATTEMPT'),
                shard=os.environ.get('BRIDGE_SHARD', 'all'), engine=engine, apk={})
identity[engine] = {'maestro': '2.12.0', 'uiautomator': '2.3.0'}[engine]
artifacts = ['baseline', 'tested']
if engine == 'uiautomator':
    artifacts.append('automation')
for name in artifacts:
    apk = out / f'apk/{name}.apk'
    metadata = subprocess.check_output([str(Path(os.environ['ANDROID_HOME']) / 'build-tools/35.0.0/aapt'),
                                        'dump', 'badging', str(apk)], text=True)
    package, code, version = re.search(r"package: name='([^']+)' versionCode='([^']+)' versionName='([^']+)'", metadata).groups()
    if name == 'automation':
        assert package == 'com.lm3labs.automation' and int(code) == 1 and version == '1.0'
    else:
        assert package == identity['package']
        assert int(code) == identity['baseline_version_code' if name == 'baseline' else 'version_code']
    signature = (out / f'apk/{name}-signature.txt').read_text()
    cert = re.search(r'certificate SHA-256 digest: ([a-f0-9]+)', signature).group(1)
    # Google's intentionally public AOSP test key, not a newly generated runner key.
    assert cert == 'a40da80a59d170caa950cf15c18c454d47a39b26989d8b640ecd745ba71bf5dc', 'Unexpected CI signer'
    identity['apk'][name] = {'sha256': hashlib.sha256(apk.read_bytes()).hexdigest(),
                             'bytes': apk.stat().st_size, 'certificate_sha256': cert,
                             'package': package, 'version_code': int(code), 'version_name': version}
assert identity['apk']['baseline']['certificate_sha256'] == identity['apk']['tested']['certificate_sha256']
(out / 'identity.json').write_text(json.dumps(identity, indent=2) + '\n')
print(json.dumps(identity, indent=2))
