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
install_media &
media=$!
uv sync --project ../receiver --frozen --extra dev &
receiver=$!
bash tools/acceptance/build.sh
./gradlew --stop
wait "$media"
wait "$receiver"
