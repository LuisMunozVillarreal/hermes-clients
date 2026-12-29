"""External WireGuard owner for the host-checked, fresh API 35 acceptance emulator."""
from pathlib import Path
import re
import subprocess
import tempfile
import time

from .build import build

PACKAGE = 'com.lm3labs.externalvpn.ci'
SERVICE = PACKAGE + '/com.wireguard.android.backend.GoBackend'


def _adb(*args, stdin=None):
    return subprocess.run(['adb', *args], input=stdin, capture_output=True,
                          text=True, check=True, timeout=30).stdout.strip()


def _emulator():
    serial = _adb('get-serialno')
    if not re.fullmatch(r'emulator-[0-9]+', serial):
        raise RuntimeError('External VPN requires an emulator')
    target = ('-s', serial)
    if (_adb(*target, 'shell', 'getprop', 'ro.kernel.qemu') != '1' or
            _adb(*target, 'shell', 'getprop', 'ro.build.version.sdk') != '35'):
        raise RuntimeError('External VPN requires an API 35 emulator')
    return target


def _active(target):
    report = _adb(*target, 'shell', 'dumpsys', 'activity', 'service', SERVICE)
    return any(line.strip() == 'EXTERNAL_VPN_UP' for line in report.splitlines())


def active() -> bool:
    return _active(_emulator())


def _send(target, config):
    # A private FIFO, not an intent extra, command argument, or regular file.
    _adb(*target, 'shell', '-T', 'run-as', PACKAGE, 'sh', '-c',
         "'test -p files/config.pipe && cat > files/config.pipe'", stdin=config)


def start(config: str):
    target = _emulator()
    with tempfile.TemporaryDirectory() as tmp:
        apk = build(Path(tmp))
        _adb(*target, 'install', '-R', '-t', str(apk))
    try:
        _adb(*target, 'shell', 'appops', 'set', PACKAGE, 'ACTIVATE_VPN', 'allow')
        _adb(*target, 'shell', 'am', 'start', '-W', '-n', PACKAGE + '/.Start')
        _send(target, config)
        deadline = time.monotonic() + 15
        while time.monotonic() < deadline:
            if _active(target):
                return
            time.sleep(0.3)
        raise RuntimeError('External fixture did not acquire VPN ownership')
    except BaseException:
        _adb(*target, 'uninstall', PACKAGE)
        raise


def stop():
    target = _emulator()
    if 'package:' + PACKAGE in _adb(*target, 'shell', 'pm', 'list', 'packages', PACKAGE).splitlines():
        _adb(*target, 'uninstall', PACKAGE)
