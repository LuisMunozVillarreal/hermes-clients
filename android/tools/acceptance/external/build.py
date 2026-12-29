"""Build after assembleEmulatorDebug, reusing its parser and no-logging JNI."""
import os
from pathlib import Path
import secrets
import subprocess
from zipfile import ZipFile, ZIP_DEFLATED

HERE = Path(__file__).resolve().parent
AAR = HERE.parents[2] / 'app/build/wireguard/tunnel-adapted.aar'


def build(tmp: Path) -> Path:
    sdk = Path(os.environ.get('ANDROID_HOME') or os.environ['ANDROID_SDK_ROOT'])
    android = sdk / 'platforms/android-36/android.jar'
    tools = sdk / 'build-tools/35.0.0'
    password = secrets.token_hex(16)

    def run(*args):
        subprocess.run(args, cwd=tmp, check=True, env=dict(os.environ, FIXTURE_PASS=password))

    with ZipFile(AAR) as aar:
        aar.extract('classes.jar', tmp)
        run('javac', '--release', '17', '-classpath', f'{android}{os.pathsep}classes.jar',
            '-d', '.', HERE / 'Start.java', HERE / 'GoBackend.java')
        run(tools / 'd8', '--min-api', '34', '--lib', android, '--output', '.',
            'classes.jar', *tmp.rglob('*.class'))
        run(tools / 'aapt2', 'link', '-I', android, '--manifest', HERE / 'AndroidManifest.xml',
            '-o', 'unsigned.apk')
        with ZipFile(tmp / 'unsigned.apk', 'a', compression=ZIP_DEFLATED) as apk:
            apk.write(tmp / 'classes.dex', 'classes.dex')
            for abi in ('x86_64', 'arm64-v8a'):
                lib = f'{abi}/libwg-go.so'
                apk.writestr('lib/' + lib, aar.read('jni/' + lib))
    run(tools / 'zipalign', '4', 'unsigned.apk', 'aligned.apk')
    run('keytool', '-genkeypair', '-keystore', 'fixture.p12', '-storepass:env', 'FIXTURE_PASS',
        '-alias', 'fixture', '-keyalg', 'RSA', '-dname', 'CN=Disposable emulator fixture')
    run(tools / 'apksigner', 'sign', '--ks', 'fixture.p12', '--ks-pass', 'env:FIXTURE_PASS',
        '--out', 'fixture.apk', 'aligned.apk')
    run(tools / 'apksigner', 'verify', 'fixture.apk')
    return tmp / 'fixture.apk'
