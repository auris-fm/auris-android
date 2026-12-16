#!/usr/bin/env bash
# The seed writes to $ROBOLECTRIC_M2_DIR but Robolectric reads $HOME/.m2/repository. On the
# linux-la container those were different directories (HOME=/tmp/home, cache=/m2/repository),
# so Robolectric found an empty repository and fell back to a ~200 MB download that failed --
# BK 577, every Robolectric class dead at classMethod while the compile step passed.
#
# This runs the REAL seed script's link logic, extracted from the script rather than copied, so a
# change there changes what runs here. The seed's download work is skipped by pointing it at an
# already-seeded cache.
set -uo pipefail

REPO="$(cd "$(dirname "$0")/../.." && pwd)"
SEED="$REPO/.github/scripts/robolectric-seed.sh"
PASS=0
FAIL=0
ok() { PASS=$((PASS + 1)); }
bad() { FAIL=$((FAIL + 1)); echo "FAIL: $1" >&2; }

WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

# The function under test, taken from the script itself.
link_fn() {
  sed -n '/^ensure_robolectric_home() {/,/^}$/p' "$SEED"
}
[ -n "$(link_fn)" ] || { echo "FAIL: ensure_robolectric_home not found in the seed script" >&2; exit 1; }

# run_link HOME M2DIR -> runs the real function, prints its stderr on failure
run_link() {
  env -u ROBOLECTRIC_M2_DIR HOME="$1" ${2:+ROBOLECTRIC_M2_DIR="$2"} bash -c '
    fail() { echo "FAIL: $*" >&2; exit 1; }
    '"$(link_fn)"'
    ensure_robolectric_home
  ' 2>&1
}

# 1. THE REAL CASE. Two separate directories, as the container has them.
h="$WORK/home"; m="$WORK/m2/repository"
mkdir -p "$h" "$m/org/robolectric/android-all-instrumented"
touch "$m/org/robolectric/android-all-instrumented/android-all-instrumented-14.jar"
out="$(run_link "$h" "$m")"; rc=$?
if [ "$rc" -eq 0 ] && find "$h/.m2/repository/org/robolectric" -name 'android-all*.jar' 2>/dev/null | grep -q .; then
  ok
else
  bad "the seeded jar is not reachable through \$HOME/.m2 (this is BK 577): $out"
fi
# ...and it says so, so the next silence is visible in the log rather than only in a class.
case "$out" in
  *"user.home=$h"*) ok ;;
  *) bad "the link did not log user.home: $out" ;;
esac

# 2. A PRE-EXISTING REAL DIRECTORY that is NOT the seed's cache MUST FAIL, loudly. This is the
#    case that silently kept BK 577 alive: `[ -e ... ] || ln` skipped and the build ran on.
h2="$WORK/home2"; m2="$WORK/m2b/repository"
mkdir -p "$h2/.m2/repository/org/robolectric/keepme" "$m2/org/robolectric"
out="$(run_link "$h2" "$m2")"; rc=$?
if [ "$rc" -ne 0 ]; then
  ok
else
  bad "a real \$HOME/.m2/repository from another cache was accepted silently: $out"
fi
case "$out" in
  *"real directory, not a link"*) ok ;;
  *) bad "the refusal did not say what was wrong: $out" ;;
esac
# ...and it must not have touched the developer's own cache.
if [ -d "$h2/.m2/repository/org/robolectric/keepme" ]; then
  ok
else
  bad "the refusal deleted or replaced a pre-existing real \$HOME/.m2/repository"
fi

# 3. NOTHING TO LINK. A laptop with no ROBOLECTRIC_M2_DIR must be left alone entirely.
h3="$WORK/home3"; mkdir -p "$h3/.m2/repository/org/robolectric/keepme"
out="$(run_link "$h3" "")"; rc=$?
if [ "$rc" -eq 0 ] && [ ! -L "$h3/.m2/repository" ] && [ -d "$h3/.m2/repository/org/robolectric/keepme" ]; then
  ok
else
  bad "no-ROBOLECTRIC_M2_DIR touched \$HOME/.m2 (rc=$rc): $out"
fi

# 4. IDEMPOTENT. Running twice must not fail on its own link, or the step dies under set -e.
run_link "$h" "$m" > /dev/null 2>&1; rc1=$?
run_link "$h" "$m" > /dev/null 2>&1; rc2=$?
if [ "$rc1" -eq 0 ] && [ "$rc2" -eq 0 ]; then ok; else bad "not idempotent: second run exited $rc2"; fi

# 5. ALREADY THE SAME PLACE. A machine where .m2 IS the mount must be accepted, not refused.
h5="$WORK/home5"; mkdir -p "$h5/.m2"
ln -s "$m" "$h5/.m2/repository"
out="$(run_link "$h5" "$m")"; rc=$?
if [ "$rc" -eq 0 ]; then ok; else bad "a \$HOME/.m2/repository already linked to the cache was refused: $out"; fi

# 6. THE STEP SCRIPTS CARRY NO LINK OF THEIR OWN. The logic lives once, in the seed.
for script in hosted-voice-tests.sh hosted-all-module-tests.sh; do
  if grep -q "ln -s" "$REPO/.buildkite/commands/$script"; then
    bad "$script pastes its own link again; the seed owns it"
  else
    ok
  fi
done

echo "$PASS passed, $FAIL failed"
[ "$FAIL" = 0 ]
