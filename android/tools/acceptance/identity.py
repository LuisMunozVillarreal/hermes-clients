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
identity.update(source_sha=subprocess.check_output(['git', 'rev-parse', 'HEAD'], text=True).strip(),
                run_id=os.environ.get('GITHUB_RUN_ID'), run_attempt=os.environ.get('GITHUB_RUN_ATTEMPT'),
                shard=os.environ.get('BRIDGE_SHARD', 'all'), engine='uiautomator', uiautomator='2.3.0', apk={})
# Google's intentionally public AOSP test key, not a newly generated runner key.
cert = 'a40da80a59d170caa950cf15c18c454d47a39b26989d8b640ecd745ba71bf5dc'
artifacts = ['tested', 'automation']
if identity['shard'] in ('setup', 'all'):
    artifacts.insert(0, 'baseline')
else:
    del identity['baseline_version_code']
if {p.stem for p in (out / 'apk').glob('*.apk')} != set(artifacts):
    raise ValueError(f'Expected APKs for {identity["shard"]}: {artifacts}')
for name in artifacts:
    apk = out / f'apk/{name}.apk'
    metadata = subprocess.check_output([str(Path(os.environ['ANDROID_HOME']) / 'build-tools/35.0.0/aapt'),
                                        'dump', 'badging', str(apk)], text=True)
    package, code, version = re.search(r"package: name='([^']+)' versionCode='([^']+)' versionName='([^']+)'", metadata).groups()
    if name == 'automation':
        if (package, code, version) != ('com.lm3labs.automation', '1', '1.0'):
            raise ValueError('Unexpected UI Automator driver identity')
    else:
        expected_code = identity['baseline_version_code' if name == 'baseline' else 'version_code']
        if package != identity['package'] or int(code) != expected_code:
            raise ValueError(f'Unexpected {name} package or version code')
    signature = (out / f'apk/{name}-signature.txt').read_text()
    digests = re.findall(r'^Signer #\d+ certificate SHA-256 digest: (.*)$', signature, re.MULTILINE)
    if digests != [cert]:
        raise ValueError(f'Unexpected CI signer for {name}')
    identity['apk'][name] = {'sha256': hashlib.sha256(apk.read_bytes()).hexdigest(),
                             'bytes': apk.stat().st_size, 'certificate_sha256': cert,
                             'package': package, 'version_code': int(code), 'version_name': version}
(out / 'identity.json').write_text(json.dumps(identity, indent=2) + '\n')
print(json.dumps(identity, indent=2))