#!/usr/bin/env bash
# Copy the debug APK to a QQ-friendly name: HyperGlow-CN-Plus-<version>-<suffix>.apk
# Usage: ./scripts/package-debug-apk.sh p1
set -euo pipefail
cd "$(dirname "$0")/.."

suffix="${1:-p1}"
apk="app/build/outputs/apk/debug/app-debug.apk"
if [[ ! -f "$apk" ]]; then
  echo "missing $apk; run ./gradlew :app:assembleDebug first" >&2
  exit 1
fi
version="$(grep -m1 'versionName = ' app/build.gradle.kts | sed -E 's/.*"([^"]+)".*/\1/')"
mkdir -p release
out="release/HyperGlow-CN-Plus-${version}-${suffix}.apk"
cp "$apk" "$out"
echo "$out"
