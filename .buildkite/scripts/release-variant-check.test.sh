#!/usr/bin/env bash
# Controls for release-variant-check.sh: the production identity passes, a
# staging leak (the forbidden name) fails, a wrong app id fails, and a missing
# artifact fails.
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
CHECK="$HERE/release-variant-check.sh"

WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

fail() { echo "FAIL: $1" >&2; exit 1; }

make_aab() { # <dir> <app-id> <label>
  local root="$1/aab-root/base"
  mkdir -p "$root/manifest"
  printf 'fake binary pool with package %s inside\0' "$2" > "$root/manifest/AndroidManifest.xml"
  printf 'resource pool: %s and other strings\0' "$3" > "$root/resources.pb"
  (cd "$1/aab-root" && zip -q -r "$1/fake.aab" base)
}

# 1. Production identity passes.
make_aab "$WORK/prod" 'fm.auris' 'Auris'
bash "$CHECK" "$WORK/prod/fake.aab" 'fm.auris' 'Auris' 'Auris Staging' >/dev/null \
  || fail "the production identity was rejected"

# 2. A staging leak into production fails on the forbidden name.
make_aab "$WORK/leak" 'fm.auris' 'Auris Staging'
if bash "$CHECK" "$WORK/leak/fake.aab" 'fm.auris' 'Auris' 'Auris Staging' >/dev/null 2>&1; then
  fail "the forbidden name passed"
fi

# 3. A wrong app id fails.
make_aab "$WORK/wrongid" 'com.example.app' 'Auris'
if bash "$CHECK" "$WORK/wrongid/fake.aab" 'fm.auris' 'Auris' 'Auris Staging' >/dev/null 2>&1; then
  fail "a wrong app id passed"
fi

# 4. A missing artifact fails.
if bash "$CHECK" "$WORK/never.aab" 'fm.auris' 'Auris' >/dev/null 2>&1; then
  fail "a missing artifact passed"
fi

echo "release-variant-check controls passed"
