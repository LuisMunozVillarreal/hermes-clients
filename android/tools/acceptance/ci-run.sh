#!/usr/bin/env bash
# The emulator action runs this in a new step, not the process that started the build.
set -euo pipefail
state="$RUNNER_TEMP/bridge-prepare"
deadline=$((SECONDS + 900))
until [[ -f "$state/status" ]]; do
  if (( SECONDS >= deadline )); then
    cat "$state/log"
    echo 'Timed out waiting for APKs and tools' >&2
    exit 1
  fi
  sleep 1
done
cat "$state/log"
[[ $(<"$state/status") == 0 ]] || exit 1
exec ../receiver/.venv/bin/python tools/acceptance/run.py
