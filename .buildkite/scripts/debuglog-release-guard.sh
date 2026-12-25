#!/usr/bin/env bash
# Debug-log upload exclusion proof (docs/specs/debug-log-upload.md, Tests):
# the store release artifact must NOT contain the uploader's route path, which
# survives code shrinking and symbol stripping as a plain string constant.
#
#   debuglog-release-guard.sh <app-release.aab>
#
# Exit 0 = clean. Exit 1 = the string was found, the artifact is missing, or no dex file was extracted.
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
# The bundle's dex files live at `base/dex/classes*.dex` (newer AGP nests them
# under the module dir), so the pattern must match at ANY depth: a top-level
# pattern matched nothing, unzip exited 11, and the guard died instead of
# checking — the release build's only broken gate (build 180 and every build
# from 183 on).
unzip -o -q "$AAB" '*classes*.dex' -d "$WORK" || [ $? -eq 11 ]
# A layout change that matches nothing must fail LOUDLY, not read as clean:
# zero dex files extracted means the proof examined no bytes at all.
if [ -z "$(find "$WORK" -name '*.dex' -print -quit)" ]; then
  echo "FAIL: no dex file extracted from $(basename "$AAB") — the dex layout moved again; fix the unzip pattern above" >&2
  exit 1
fi
FOUND="$(grep -rlaF "$ROUTE" "$WORK" || true)"
if [ -n "$FOUND" ]; then
  echo "FAIL: debug-log route path found in release artifact: $FOUND" >&2
  exit 1
fi
echo "clean: no debug-log route path in $(basename "$AAB")"
