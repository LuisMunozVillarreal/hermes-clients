#!/usr/bin/env bash
set -euo pipefail
# Run from apps/hermes-bridge. Both APKs use the same source and public CI signer.
python3 tools/acceptance/prepare.py
mkdir -p build/acceptance/apk
code=$(python3 -c 'import json; print(json.load(open("build/acceptance-private/build.json"))["version_code"])')
for target in baseline tested; do
  version=$code
  if [[ "$target" == baseline ]]; then version=$((code - 1)); fi
  ./gradlew assembleEmulatorDebug -PbridgeCiVersionCode="$version" --max-workers=2
  "$ANDROID_HOME/build-tools/35.0.0/apksigner" sign \
    --key build/acceptance-private/testkey.pk8 --cert build/acceptance-private/testkey.x509.pem \
    --out "build/acceptance/apk/$target.apk" app/build/outputs/apk/emulator/debug/app-emulator-debug.apk
  "$ANDROID_HOME/build-tools/35.0.0/apksigner" verify --verbose --print-certs "build/acceptance/apk/$target.apk" > "build/acceptance/apk/$target-signature.txt"
done
./gradlew lintEmulatorDebug -PbridgeCiVersionCode="$code" --max-workers=2
BRIDGE_APK=build/acceptance/apk/tested.apk python3 tools/test_apk_scope.py
python3 tools/acceptance/identity.py
