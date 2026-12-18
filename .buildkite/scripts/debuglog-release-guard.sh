#!/usr/bin/env bash
# Debug-log upload exclusion proof (docs/specs/debug-log-upload.md, Tests):
# the store release artifact must NOT contain the uploader's route path, which
# survives code shrinking and symbol stripping as a plain string constant.
#
#   debuglog-release-guard.sh <app-release.aab>
#
# Exit 0 = clean. Exit 1 = the string was found, or the artifact is missing.
# The control that proves the check can fail lives in debuglog-release-guard.test.sh.
set -euo pipefail

AAB="${1:-}"
[ -n "$AAB" ] || { echo "usage: $0 <app-release.aab>" >&2; exit 1; }
[ -f "$AAB" ] || { echo "FAIL: no artifact at $AAB" >&2; exit 1; }

ROUTE='/api/v1/debug/logs'

WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

# Class names in dex files are plain UTF-8 strings, so the route path constant
# — written once, in HttpDebugLogTransport — is greppable in the dex bytes.
unzip -o -q "$AAB" 'classes*.dex' -d "$WORK"
FOUND="$(grep -rlaF "$ROUTE" "$WORK" || true)"
if [ -n "$FOUND" ]; then
  echo "FAIL: debug-log route path found in release artifact: $FOUND" >&2
  exit 1
fi
echo "clean: no debug-log route path in $(basename "$AAB")"
