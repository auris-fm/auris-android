#!/usr/bin/env bash
# Controls for hosted-release-compiles.sh, against a fixture tree and a stubbed gradle:
#   - a module with src/release/kotlin produces exactly its :path:compileReleaseKotlin
#     task in ONE gradle invocation;
#   - two modules land in one invocation, sorted;
#   - a tree with NO release source set fails hard (a vacuous pass is the trap);
#   - a gradle failure propagates non-zero;
#   - build/ directories never enter the discovery.
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
SCRIPT="$HERE/hosted-release-compiles.sh"

WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

fail() { echo "FAIL: $1" >&2; exit 1; }

GRADLE_STUB="$WORK/gradle-stub"
cat > "$GRADLE_STUB" <<'STUB'
#!/usr/bin/env bash
printf '%s\n' "$@" > "$GRADLE_ARGS_FILE"
exit "${STUB_GRADLE_EXIT:-0}"
STUB
chmod +x "$GRADLE_STUB"

mkmodule() { # <root> <module path>
  mkdir -p "$1/$2/src/release/kotlin"
}
export GRADLE_ARGS_FILE="$WORK/args"

# 1. One release module -> one task, correct path.
ROOT="$WORK/r1"
mkmodule "$ROOT" "modules/services/analytics"
RELEASE_COMPILES_ROOT="$ROOT" RELEASE_COMPILES_GRADLE="$GRADLE_STUB" bash "$SCRIPT" >/dev/null \
  || fail "case 1: the single-module invocation failed"
[ "$(cat "$GRADLE_ARGS_FILE")" = ":modules:services:analytics:compileReleaseKotlin" ] \
  || fail "case 1: expected ':modules:services:analytics:compileReleaseKotlin', got '$(cat "$GRADLE_ARGS_FILE")'"

# 2. Two modules -> ONE invocation with both, sorted.
ROOT="$WORK/r2"
mkmodule "$ROOT" "modules/features/profile"
mkmodule "$ROOT" "modules/services/analytics"
RELEASE_COMPILES_ROOT="$ROOT" RELEASE_COMPILES_GRADLE="$GRADLE_STUB" bash "$SCRIPT" >/dev/null \
  || fail "case 2: the two-module invocation failed"
TRAVESED="$(tr '\n' ' ' < "$GRADLE_ARGS_FILE" | sed 's/ $//')"
  [ "$TRAVESED" = ":modules:features:profile:compileReleaseKotlin :modules:services:analytics:compileReleaseKotlin" ] \
    || fail "case 2: expected both tasks sorted in one invocation, got '$TRAVESED'"

# 3. No release source set anywhere -> hard fail (never a vacuous pass).
ROOT="$WORK/r3"
mkdir -p "$ROOT/modules/services/analytics/src/main/kotlin"
RELEASE_COMPILES_ROOT="$ROOT" RELEASE_COMPILES_GRADLE="$GRADLE_STUB" bash "$SCRIPT" >/dev/null 2>&1 \
  && fail "case 3: an empty discovery passed vacuously"
[ $? -ne 0 ] || fail "case 3: the empty discovery did not fail"

# 4. A gradle failure propagates.
ROOT="$WORK/r4"
mkmodule "$ROOT" "modules/services/analytics"
STUB_GRADLE_EXIT=1 RELEASE_COMPILES_ROOT="$ROOT" RELEASE_COMPILES_GRADLE="$GRADLE_STUB" \
  bash "$SCRIPT" >/dev/null 2>&1 \
  && fail "case 4: a gradle failure was swallowed"

# 5. A build/ directory is never discovered as a source set.
ROOT="$WORK/r5"
mkmodule "$ROOT" "modules/services/analytics"
mkdir -p "$ROOT/modules/services/analytics/build/tmp/src/release/kotlin"
RELEASE_COMPILES_ROOT="$ROOT" RELEASE_COMPILES_GRADLE="$GRADLE_STUB" bash "$SCRIPT" >/dev/null \
  || fail "case 5: the build/ exclusion broke a valid discovery"
[ "$(cat "$GRADLE_ARGS_FILE")" = ":modules:services:analytics:compileReleaseKotlin" ] \
  || fail "case 5: the build/ directory was discovered as a source set"

echo "hosted-release-compiles controls: 5/5 green"
