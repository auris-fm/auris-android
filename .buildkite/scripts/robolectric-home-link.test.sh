#!/usr/bin/env bash
# The seed writes to $ROBOLECTRIC_M2_DIR but Robolectric reads $HOME/.m2/repository. On the
# linux-la container those are different directories (HOME=/tmp/home, cache=/m2/repository), so
# the seeded jars were invisible and every Robolectric class fell back to a Maven fetch that
# linux-la's egress blocks -- BK 577.
#
# This runs the exact block from the two step scripts. It is extracted rather than copied: the
# test reads the link command out of the real scripts, so a change there changes what runs here.
set -uo pipefail

REPO="$(cd "$(dirname "$0")/../.." && pwd)"
PASS=0
FAIL=0
ok() { PASS=$((PASS + 1)); }
bad() { FAIL=$((FAIL + 1)); echo "FAIL: $1" >&2; }

WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

# Runs a step script's link block with the given env. The block is taken from the script itself,
# between its marker comment and the line after `fi`.
link_block() {
  sed -n '/^# ROBOLECTRIC MUST LOOK WHERE THE SEED WROTE\./,/^fi$/p' "$1"
}

run_with() { # home, m2dir, script
  env -u ROBOLECTRIC_M2_DIR HOME="$1" ${2:+ROBOLECTRIC_M2_DIR="$2"} \
    bash -c "$(link_block "$3")" > /dev/null 2>&1
}

for script in hosted-voice-tests.sh hosted-all-module-tests.sh; do
  p="$REPO/.buildkite/commands/$script"

  # 1. THE REAL CASE. Two separate directories, as the container has them.
  h="$WORK/home-$script"; m="$WORK/m2-$script"
  mkdir -p "$h" "$m/repository/org/robolectric/android-all-instrumented"
  touch "$m/repository/org/robolectric/android-all-instrumented/android-all-instrumented-14.jar"
  run_with "$h" "$m/repository" "$p"
  if find "$h/.m2/repository/org/robolectric" -name 'android-all*.jar' 2>/dev/null | grep -q .; then
    ok
  else
    bad "$script: the seeded jar is not reachable through \$HOME/.m2 (this is BK 577)"
  fi

  # 2. NOTHING TO LINK. On a machine with no ROBOLECTRIC_M2_DIR (a laptop) the block must do
  #    nothing rather than create a link over the developer's real ~/.m2.
  h2="$WORK/laptop-$script"; mkdir -p "$h2/.m2/repository/org/robolectric/keepme"
  run_with "$h2" "" "$p"
  if [ -d "$h2/.m2/repository/org/robolectric/keepme" ] && [ ! -L "$h2/.m2" ]; then
    ok
  else
    bad "$script: the block touched \$HOME/.m2 when ROBOLECTRIC_M2_DIR was unset"
  fi

  # 3. IDEMPOTENT. Running twice must not fail on an existing link, or the step dies under set -e.
  run_with "$h" "$m/repository" "$p"
  rc=$?
  if [ "$rc" -eq 0 ]; then ok; else bad "$script: second run exited $rc (not idempotent)"; fi
done

# 4. THE EVIDENCE LINE. Both scripts must print where Robolectric will look, so a future silence
#    is visible in the log rather than only in a failing class.
for script in hosted-voice-tests.sh hosted-all-module-tests.sh; do
  if grep -q 'echo "user.home=\$HOME"' "$REPO/.buildkite/commands/$script"; then ok; else
    bad "$script does not log user.home, so a wrong HOME is invisible"
  fi
done

echo "$PASS passed, $FAIL failed"
[ "$FAIL" = 0 ]
