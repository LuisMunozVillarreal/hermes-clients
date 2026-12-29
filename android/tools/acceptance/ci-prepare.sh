#!/usr/bin/env bash
# Start on the disposable runner while the emulator action installs and boots.
set -euo pipefail
state="$RUNNER_TEMP/bridge-prepare"
mkdir -p "$state"
trap 'echo "$?" > "$state/status.tmp"; mv "$state/status.tmp" "$state/status"' EXIT

install_media() {
  if [[ ${BRIDGE_SHARD:-} == probe ]]; then
    sudo apt-get update -qq
    sudo apt-get install -y --no-install-recommends ffmpeg wireguard-tools socat
  elif ! (command -v ffprobe && command -v ffmpeg); then
    sudo apt-get update -qq
    sudo apt-get install -y --no-install-recommends ffmpeg
  fi
}
install_maestro() {
  local zip="$RUNNER_TEMP/maestro.zip"
  test -f "$zip" || curl -fL --retry 3 https://github.com/mobile-dev-inc/Maestro/releases/download/cli-2.12.0/maestro.zip -o "$zip"
  echo "a6044a84542f522f434c5dc3d609e60c7446d423f3ed1b2ae513f5c48663ec5e  $zip" | sha256sum -c -
  unzip -q "$zip" -d "$RUNNER_TEMP/maestro-cli"
}
install_media &
media=$!
if [[ ${BRIDGE_ENGINE:-maestro} == maestro ]]; then
  install_maestro &
  maestro=$!
fi
uv sync --project ../receiver --frozen --extra dev &
receiver=$!
bash tools/acceptance/build.sh
./gradlew --stop
wait "$media"
if [[ -n ${maestro:-} ]]; then wait "$maestro"; fi
wait "$receiver"
