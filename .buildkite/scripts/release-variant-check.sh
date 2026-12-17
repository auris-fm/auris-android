#!/usr/bin/env bash
# Each variant's packaged build reports its identity from the artifact
# (docs/specs/build-variants.md, Tests): the app ID from the binary manifest's
# string pool and the home-screen name from the resource table's pool.
#
#   release-variant-check.sh <bundle.aab> <expected-app-id> <expected-name> <forbidden-name>
#
# Exit 0 = every identity value matches. Exit 1 = a mismatch or a missing artifact.
set -euo pipefail

AAB="${1:-}"; WANT_ID="${2:-}"; WANT_NAME="${3:-}"; FORBIDDEN_NAME="${4:-}"
[ -n "$AAB" ] && [ -n "$WANT_ID" ] && [ -n "$WANT_NAME" ] || { echo "usage: $0 <aab> <app-id> <name> [forbidden-name]" >&2; exit 1; }
[ -f "$AAB" ] || { echo "FAIL: no artifact at $AAB" >&2; exit 1; }

WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT
unzip -o -q "$AAB" 'base/manifest/AndroidManifest.xml' 'base/resources.pb' -d "$WORK"

python3 - "$WORK/base/manifest/AndroidManifest.xml" "$WORK/base/resources.pb" \
  "$WANT_ID" "$WANT_NAME" "$FORBIDDEN_NAME" <<'PY'
import sys

manifest, resources, want_id, want_name, forbidden = sys.argv[1:6]
mbytes = open(manifest, 'rb').read()
rbytes = open(resources, 'rb').read()

failures = []
# The binary manifest's string pool stores the package name as UTF-8 (AAPT2).
if want_id.encode() not in mbytes:
    failures.append(f'app id {want_id!r} not in manifest')
if want_name.encode() not in rbytes:
    failures.append(f'name {want_name!r} not in resources')
if forbidden:
    if forbidden.encode() in mbytes:
        failures.append(f'forbidden name {forbidden!r} found in manifest')
    if forbidden.encode() in rbytes:
        failures.append(f'forbidden name {forbidden!r} found in resources')
if failures:
    for f in failures:
        print(f'FAIL: {f}', file=sys.stderr)
    sys.exit(1)
print(f'variant identity ok: {want_id} / {want_name}')
PY
