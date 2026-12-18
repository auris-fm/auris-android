#!/usr/bin/env bash
# Control for debuglog-release-guard.sh: the check FAILS on an artifact that
# carries the route path (what a sink copy in `main` would produce) and PASSES
# on a clean one. Runs on fake dex files; no AAB build needed.
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
GUARD="$HERE/debuglog-release-guard.sh"

WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

fail() { echo "FAIL: $1" >&2; exit 1; }

# A fake AAB whose dex carries the route string — what compiling the sink into
# main would produce.
make_aab() { # <path> <with-route: yes|no>
  local dir="$1/aab-root"
  mkdir -p "$dir"
  if [ "$2" = yes ]; then
    printf 'Lpackage/au/com/shiftyjelly/pocketcasts/debuglog/HttpDebugLogTransport;\0/api/v1/debug/logs\0' > "$dir/classes3.dex"
  else
    printf 'Lpackage/au/com/shiftyjelly/pocketcasts/SomeOtherClass;\0/some/other/route\0' > "$dir/classes3.dex"
  fi
  (cd "$dir" && zip -q -r "$1/fake.aab" classes3.dex)
}

# 1. The control: a contaminated artifact must FAIL.
make_aab "$WORK/contaminated" yes
if bash "$GUARD" "$WORK/contaminated/fake.aab" >/dev/null 2>&1; then
  fail "the guard passed an artifact carrying the route path"
fi

# 2. A clean artifact must PASS.
make_aab "$WORK/clean" no
bash "$GUARD" "$WORK/clean/fake.aab" >/dev/null || fail "the guard failed a clean artifact"

# 3. A missing artifact must FAIL, not pass vacuously.
if bash "$GUARD" "$WORK/never-built.aab" >/dev/null 2>&1; then
  fail "the guard passed a missing artifact"
fi

echo "debuglog-release-guard controls passed"
