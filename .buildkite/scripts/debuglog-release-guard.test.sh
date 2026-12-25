#!/usr/bin/env bash
# Control for debuglog-release-guard.sh: the check FAILS on an artifact that
# carries the route path (what a sink copy in `main` would produce) — at the
# dex layout the bundle actually ships (`base/dex/classes*.dex`, nested) — and
# PASSES on a clean one. An artifact with NO dex at all must also fail with a
# named cause, never read as clean, and a contaminated FLAT top-level
# `classes.dex` (the pre-nesting layout) must fail naming the route, so
# neither layout can regress the unzip pattern again. Runs on fake dex files;
# no AAB build needed.
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
GUARD="$HERE/debuglog-release-guard.sh"

WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

fail() { echo "FAIL: $1" >&2; exit 1; }

# A fake AAB whose dex carries the route string — what compiling the sink into
# main would produce. The dex lives at the nested path the bundle actually
# uses (`base/dex/`). A top-level unzip pattern is what let the old flat-only
# fixture "pass" without reading any dex bytes; case 5 keeps the flat layout
# covered so neither layout can regress the pattern again.
make_aab() { # <path> <with-route: yes|no> [no-dex]
  local dir="$1/aab-root"
  mkdir -p "$dir/base/dex"
  if [ "${3:-}" = nodex ]; then
    (cd "$dir" && zip -q -r "$1/fake.aab" base)
    return
  fi
  if [ "$2" = yes ]; then
    printf 'Lpackage/au/com/shiftyjelly/pocketcasts/debuglog/HttpDebugLogTransport;\0/api/v1/debug/logs\0' > "$dir/base/dex/classes2.dex"
  else
    printf 'Lpackage/au/com/shiftyjelly/pocketcasts/SomeOtherClass;\0/some/other/route\0' > "$dir/base/dex/classes2.dex"
  fi
  (cd "$dir" && zip -q -r "$1/fake.aab" base)
}

# 1. A contaminated NESTED dex (the layout the bundle ships) must FAIL, and
# must fail naming the route, not the vacuous no-dex branch.
make_aab "$WORK/contaminated-nested" yes
OUT="$(bash "$GUARD" "$WORK/contaminated-nested/fake.aab" 2>&1 >/dev/null)" &&
  fail "the guard passed an artifact whose nested base/dex carries the route path"
case "$OUT" in
  *"debug-log route path found"*) : ;;
  *) fail "the nested failure did not name the route (got: $OUT)" ;;
esac

# 2. A clean artifact must PASS.
make_aab "$WORK/clean" no
bash "$GUARD" "$WORK/clean/fake.aab" >/dev/null || fail "the guard failed a clean artifact"

# 3. A missing artifact must FAIL, not pass vacuously.
if bash "$GUARD" "$WORK/never-built.aab" >/dev/null 2>&1; then
  fail "the guard passed a missing artifact"
fi

# 4. An artifact with NO dex at all must FAIL with a cause, never read as clean.
make_aab "$WORK/nodex" no nodex
OUT="$(bash "$GUARD" "$WORK/nodex/fake.aab" 2>&1 >/dev/null)" && fail "the guard passed a dex-less artifact"
case "$OUT" in
  *"no dex file extracted"*) : ;;
  *) fail "the dex-less failure did not name its cause (got: $OUT)" ;;
esac

# 5. A contaminated FLAT dex (classes.dex at the bundle's top level, the
# pre-nesting layout) must FAIL naming the route — proving both layouts.
make_flat_aab() { # <path>
  local dir="$1/aab-root"
  mkdir -p "$dir"
  printf 'Lpackage/au/com/shiftyjelly/pocketcasts/debuglog/HttpDebugLogTransport;\0/api/v1/debug/logs\0' > "$dir/classes.dex"
  (cd "$dir" && zip -q -r "$1/fake.aab" classes.dex)
}
make_flat_aab "$WORK/contaminated-flat"
OUT="$(bash "$GUARD" "$WORK/contaminated-flat/fake.aab" 2>&1 >/dev/null)" &&
  fail "the guard passed an artifact whose flat top-level classes.dex carries the route path"
case "$OUT" in
  *"debug-log route path found"*) : ;;
  *) fail "the flat failure did not name the route (got: $OUT)" ;;
esac

echo "debuglog-release-guard controls passed"
