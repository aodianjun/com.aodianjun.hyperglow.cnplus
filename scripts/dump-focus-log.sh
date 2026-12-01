#!/usr/bin/env bash
# Grab the HyperGlow log lines needed to debug the notification/focus folding.
# Reproduce first (lock screen with a focus notification, fold/unfold it), then run:
#   ./scripts/dump-focus-log.sh [adb-serial]
# The output file can be sent as-is; it is a few KB, not the whole logcat.
set -euo pipefail
cd "$(dirname "$0")/.."

serial="${1:-}"
adb_cmd=(adb)
if [[ -n "$serial" ]]; then
  adb_cmd=(adb -s "$serial")
fi

stamp="$(date +%Y%m%d-%H%M%S)"
raw="focus-raw-${stamp}.log"
out="focus-log-${stamp}.log"

"${adb_cmd[@]}" logcat -d -v threadtime > "$raw"

grep -E \
  "HyperGlow|folded notification|NotificationNum|Focus|lockHmc|island placed|module_loaded version" \
  "$raw" > "$out" || true

rm -f "$raw"
lines="$(wc -l < "$out" | tr -d ' ')"
echo "$out ($lines lines)"
if [[ "$lines" -eq 0 ]]; then
  echo "No HyperGlow lines in the current buffer. Make sure the module is active and reproduce again." >&2
fi
