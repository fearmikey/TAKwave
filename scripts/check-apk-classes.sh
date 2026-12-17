#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-or-later
#
# Checks that an APK contains classes the app loads only at runtime, so a packaging mistake
# fails the build instead of crashing the app on a phone (the 0.4.x debug APK shipped without
# the kXML parser from :xmlparser and died on the first CoT event).
#
# Usage: scripts/check-apk-classes.sh <apk>   (needs ANDROID_HOME or ANDROID_SDK_ROOT)
set -euo pipefail

apk="${1:?usage: $0 <apk>}"
sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
[ -n "$sdk" ] || { echo "ANDROID_HOME is not set" >&2; exit 2; }
dexdump="$(ls -1 "$sdk"/build-tools/*/dexdump 2>/dev/null | sort -V | tail -n 1)"
[ -x "$dexdump" ] || { echo "dexdump not found under $sdk/build-tools" >&2; exit 2; }

required=(
  "Lorg/kxml2/io/KXmlParser;"
)

tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
python3 - "$apk" "$tmp" <<'EOF'
import sys, zipfile
with zipfile.ZipFile(sys.argv[1]) as z:
    for n in z.namelist():
        if n.endswith(".dex") and "/" not in n:
            z.extract(n, sys.argv[2])
EOF

descriptors="$tmp/classes.txt"
for dex in "$tmp"/*.dex; do
  "$dexdump" "$dex" | sed -n "s/^  Class descriptor *: '\(.*\)'$/\1/p"
done > "$descriptors"

status=0
for cls in "${required[@]}"; do
  if grep -qxF "$cls" "$descriptors"; then
    echo "ok: $cls"
  else
    echo "MISSING from $apk: $cls" >&2
    status=1
  fi
done
exit $status
