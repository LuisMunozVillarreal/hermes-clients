# Embedded WireGuard source and build

Pinned Android upstream: https://git.zx2c4.com/wireguard-android/
Release `1.0.20260102`, commit `09b75c2bd37f749e2a8c85876394854113c74be7`.
Java parser and crypto classes come from the official Maven AAR. Its SHA-256 is
`2b9c16db026496123e4db695d26d03d1958a201096c7c4c89b21077dc70f3119`.
The transform validates that digest before using it. It replaces only the Java
GoBackend classes and native libraries, excluding unused root-tool executables.

The files `api-android.go`, `jni.c`, `go.mod`, `go.sum`, and
`goruntime-boottime-over-monotonic.diff` originate in upstream
`tunnel/tools/libwg-go/`. Hermes Clients modifies the Go adapter to select a silent
logger and remove the Android logger and signal-triggered stack dump. The Java
adapter in `src/main/java/com/wireguard/android/backend/GoBackend.java` changes
foreground service admission, preparation, teardown, and logging. Protocol and
cryptography implementations remain the upstream pinned modules.

Original source SHA-256 values:

- api-android.go: `42cd27f8f4744aaed4d77bb8c1ac6a679501925576050edfec9245a1b6c902c0`
- jni.c: `f8758d642c1d2cd1dd1abe45f54b95481006c8b797347dd6e0f35703320b246b`
- go.mod: `0967ad9b3b9e28a0457fea1d96cfd8d5028bfa84864d5624bb256ea9c1106971`
- go.sum: `5ee72cabd556981382ad463873228b6b0d54004664ec4aa3ada9e81efc288204`
- goruntime-boottime-over-monotonic.diff: `149ab7d9a1c20dad61fe279a837e0e0c81c6b2f5584614ac4d4cde67008755f0`

## Build

Gradle invokes `build.py` automatically. Use JDK 17, Android platform 36,
Build Tools 35.0.0, NDK 28.2.13676358, Python 3.12+, and `patch`. Set
`ANDROID_HOME` or `ANDROID_SDK_ROOT`, or use `sdk.dir` in local.properties.
Supported hosts are Linux x86_64 and macOS x86_64/arm64; Linux was verified.
The script downloads Go 1.24.3, validates the upstream pinned SHA-256, applies
upstream's boottime clock patch, and builds the four Android ABIs serially with
at most two Go compilation workers. Go module verification uses upstream go.sum.
Native builds target Android API 28 and align ELF segments for 16 KiB pages.
No prebuilt modified binaries or local SDK paths are committed.

Build output and toolchain downloads live in `app/build/wireguard/`. A clean
build needs network access to the Go distribution and module proxy, as well as
Maven for Java dependencies. Native files are regenerated after native source
changes. Run Gradle serially in one checkout.

## Notices

`src/main/assets/wireguard-notices.txt` preserves the upstream Android Apache-2.0
license and attribution, modification disclosure, all LICENSE/PATENTS files from
the exact Go module distributions in go.mod, the Go 1.24.3 runtime and bundled
licenses, and full NDK 28.2.13676358 NOTICE and NOTICE.toolchain texts. Some
build-only component notices are retained conservatively. The unused root tools
are not included in the APK. Update the packaged-notices SHA-256 regression when
changing any native version, and inspect the resulting APK rather than only the
source bundle.

The binary contract test verifies all four JNI exports and absence of the
upstream Android logging sink. Physical-device acceptance must still check
actual JNI load, VPN establishment, handshake, routing and revocation.
