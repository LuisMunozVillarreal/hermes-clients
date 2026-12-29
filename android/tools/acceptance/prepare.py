"""Generate disposable TLS material; fetch the public AOSP emulator signing key."""
import json
from pathlib import Path
import subprocess
import time
import urllib.request

ROOT = Path(__file__).resolve().parents[2]
STATE = ROOT / 'build/acceptance-private'
STATE.mkdir(parents=True, exist_ok=True, mode=0o700)
STATE.chmod(0o700)

def run(*args):
    subprocess.run(args, check=True, stdout=subprocess.DEVNULL, stderr=subprocess.PIPE)

# This certificate is trusted ONLY by the emulator flavor, not either user app.
run('openssl', 'req', '-x509', '-newkey', 'rsa:2048', '-nodes', '-days', '2',
    '-subj', '/CN=Hermes disposable emulator receiver',
    '-addext', 'subjectAltName=IP:10.0.2.2,IP:127.0.0.1,IP:10.77.0.1',
    '-keyout', str(STATE / 'receiver.key'), '-out', str(STATE / 'receiver.crt'))
(STATE / 'receiver.key').chmod(0o600)
resource = ROOT / 'app/src/emulator/res/raw/call_log_receiver_ca.crt'
resource.parent.mkdir(parents=True, exist_ok=True)
resource.write_bytes((STATE / 'receiver.crt').read_bytes())
# Public, deliberately insecure AOSP test identity. Never use it for user builds.
# Immutable Android 15 release commit. No repository/vault secrets are used.
revision = '3d9c9aacdb6ca0b745b3048dad88d0db4680d50e'
for name in ('testkey.pk8', 'testkey.x509.pem'):
    url = f'https://raw.githubusercontent.com/aosp-mirror/platform_build/{revision}/target/product/security/{name}'
    with urllib.request.urlopen(url, timeout=60) as response:
        (STATE / name).write_bytes(response.read())
    (STATE / name).chmod(0o600)
# Seconds since 2020 leave ample Android signed-int space, including reruns.
code = int(time.time()) - 1577836800
identity = {'version_code': code, 'baseline_version_code': code - 1,
            'package': 'com.lm3labs.hermesbridge.ci', 'signing': 'public AOSP testkey; NOT a user upgrade',
            'signing_source': revision}
(STATE / 'build.json').write_text(json.dumps(identity, indent=2))
print(f'Prepared isolated emulator build {code}; production/testing identities unchanged')
