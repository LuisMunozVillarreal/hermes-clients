#!/usr/bin/env bash
set -euo pipefail
# Run from android. Only the replacement journey needs an earlier version.
targets=(baseline tested)
if [[ -v BRIDGE_SHARD ]]; then
  case $BRIDGE_SHARD in
    setup) ;;
    sync|probe) targets=(tested) ;;
    *) echo 'Invalid BRIDGE_SHARD' >&2; exit 1 ;;
  esac
fi
apk_dir=build/acceptance/apk
mkdir -p "$apk_dir"
rm -f build/acceptance/identity.json "$apk_dir"/{baseline,tested,automation}.{apk,apk.idsig} \
  "$apk_dir"/{baseline,tested,automation}-signature.txt
python3 tools/acceptance/prepare.py
sign() {
  local signer="$ANDROID_HOME/build-tools/35.0.0/apksigner"
  "$signer" sign --key build/acceptance-private/testkey.pk8 --cert build/acceptance-private/testkey.x509.pem \
    --out "$apk_dir/$1.apk" "$2"
  "$signer" verify --verbose --print-certs "$apk_dir/$1.apk" > "$apk_dir/$1-signature.txt"
}
code=$(python3 -c 'import json; print(json.load(open("build/acceptance-private/build.json"))["version_code"])')
for target in "${targets[@]}"; do
  version=$code
  if [[ "$target" == baseline ]]; then version=$((code - 1)); fi
  tasks=(:app:assembleEmulatorDebug)
  if [[ $target == tested ]]; then
    tasks+=(:automation:assembleDebug)
  fi
  ./gradlew "${tasks[@]}" -PbridgeCiVersionCode="$version" --build-cache --max-workers="${BRIDGE_BUILD_WORKERS:-2}"
  sign "$target" app/build/outputs/apk/emulator/debug/app-emulator-debug.apk
done
sign automation automation/build/outputs/apk/debug/automation-debug.apk
# Hosted CI runs lint in a dedicated job; retain it for local builds.
if [[ -z "${BRIDGE_SHARD:-}" ]]; then
  ./gradlew lintEmulatorDebug -PbridgeCiVersionCode="$code" --max-workers=2
fi
HERMES_CLIENTS_APK=build/acceptance/apk/tested.apk python3 tools/test_apk_scope.py
python3 tools/acceptance/identity.py