#!/usr/bin/env python3
"""Build the pinned upstream JNI module with the app’s no-logging adapter.

Requires Python 3, patch, and Android NDK 28.2.13676358. Downloads the upstream
Go toolchain with its pinned checksum and applies upstream's Android clock fix.
Builds ABIs serially and caps Go compilation at two workers.
"""
import hashlib
import os
from pathlib import Path
import platform
import subprocess
import sys
import tarfile
import urllib.request

SOURCE = Path(__file__).resolve().parent
OUT = Path(sys.argv[1]).resolve()
SDK = Path(sys.argv[2]).resolve()
NDK_VERSION = "28.2.13676358"
GO_VERSION = "1.24.3"
HOST = (platform.system().lower(), platform.machine())
TOOLCHAINS = {
    ("linux", "x86_64"): ("linux-amd64", "3333f6ea53afa971e9078895eaa4ac7204a8c6b5c68c10e6bc9a33e8e391bdd8"),
    ("darwin", "x86_64"): ("darwin-amd64", "13e6fe3fcf65689d77d40e633de1e31c6febbdbcb846eb05fc2434ed2213e92b"),
    ("darwin", "arm64"): ("darwin-arm64", "64a3fa22142f627e78fac3018ce3d4aeace68b743eff0afda8aae0411df5e4fb"),
}
if HOST not in TOOLCHAINS:
    raise SystemExit("Native build supports Linux x86_64 or macOS. See wireguard-native/README.md.")
archive_platform, digest = TOOLCHAINS[HOST]
clang = SDK / "ndk" / NDK_VERSION / "toolchains/llvm/prebuilt" / (HOST[0] + "-x86_64") / "bin"
if not clang.is_dir():
    raise SystemExit(f"Install Android SDK package ndk;{NDK_VERSION} before building")

cache = OUT.parent / "toolchain"
cache.mkdir(parents=True, exist_ok=True)
archive = cache / f"go{GO_VERSION}.{archive_platform}.tar.gz"
if not archive.exists():
    temporary = archive.with_suffix(".download")
    urllib.request.urlretrieve(f"https://dl.google.com/go/{archive.name}", temporary)
    if hashlib.sha256(temporary.read_bytes()).hexdigest() != digest:
        temporary.unlink()
        raise SystemExit("Go toolchain checksum mismatch")
    temporary.rename(archive)
if hashlib.sha256(archive.read_bytes()).hexdigest() != digest:
    raise SystemExit("Go toolchain checksum mismatch")
go = cache / "go"
marker = cache / "patched"
if not marker.exists():
    with tarfile.open(archive) as tar:
        tar.extractall(cache, filter="data")
    with (SOURCE / "goruntime-boottime-over-monotonic.diff").open("rb") as patch:
        subprocess.run(["patch", "-p1", "--batch"], cwd=go, stdin=patch, check=True)
    marker.touch()

abis = {
    "arm64-v8a": ("arm64", "aarch64-linux-android28"),
    "armeabi-v7a": ("arm", "armv7a-linux-androideabi28"),
    "x86": ("386", "i686-linux-android28"),
    "x86_64": ("amd64", "x86_64-linux-android28"),
}
for abi, (arch, target) in abis.items():
    dest = OUT / abi / "libwg-go.so"
    dest.parent.mkdir(parents=True, exist_ok=True)
    env = dict(os.environ, GOROOT=str(go), GOOS="android", GOARCH=arch,
               CGO_ENABLED="1", GOTOOLCHAIN="local", GOMAXPROCS="2", GOARM="7",
               CC=str(clang / (target + "-clang")),
               CGO_LDFLAGS="-Wl,-soname=libwg-go.so -Wl,-z,max-page-size=16384")
    print(f"Building WireGuard {abi}", flush=True)
    subprocess.run([str(go / "bin/go"), "build", "-p=2", "-mod=readonly", "-tags", "linux",
                    "-ldflags=-X golang.zx2c4.com/wireguard/ipc.socketDirectory=/data/data/com.lm3labs.hermesbridge/cache/wireguard -buildid=",
                    "-trimpath", "-buildvcs=false", "-o", str(dest), "-buildmode", "c-shared"],
                   cwd=SOURCE, env=env, check=True)
