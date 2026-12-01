#!/bin/bash
# Controls for the Android Lint error gate, moved from Actions (android-lint.yml) to the
# Buildkite hosted pipeline (PR 155):
#   1. The workflow is gone, so the billed Actions job cannot come back silently.
#   2. The hosted pipeline runs the SAME Gradle command (:app:lintDebug --no-daemon via
#      hosted-gradle.sh) under the SAME label, so the commit status the ruleset points at
#      reads like the Actions check it replaced.
#   3. The gate's premise survives: abortOnError is set once in the root build and the
#      per-module baselines still exist.
set -u
DIR="$(cd "$(dirname "$0")/../.." && pwd)"
PASS=0; FAIL=0
check() {
  if [ "$2" = "$3" ]; then PASS=$((PASS+1)); echo "ok: $1";
  else FAIL=$((FAIL+1)); echo "FAIL: $1 (exit $3 want $2)"; fi
}
PIPE="$DIR/.buildkite/pipeline.hosted.yml"

# 1. the Actions workflow is deleted
[ ! -f "$DIR/.github/workflows/android-lint.yml" ]
check "android-lint.yml is deleted (the gate lives only on Buildkite now)" 0 $?

# 2. the pipeline carries the same command under the same label
ruby -ryaml "$DIR/.github/scripts/lint-gate-pipeline.rb" "$PIPE" > /tmp/lg.out 2>&1
check "pipeline.hosted.yml runs :app:lintDebug under the old check name" 0 $?
sed 's/^/    /' /tmp/lg.out

# 3. the gate's premise: abortOnError and the baselines. The assertion is fixture-driven so the
#    control itself is falsifiable: a root build that sets abortOnError = false (or drops it) must
#    FAIL this control, not pass via a fallback that greps the string alone.
W="$(mktemp -d)"; trap 'rm -rf "$W"' EXIT
root_gate_ok() { grep -q "abortOnError = true" "$1" 2>/dev/null; }
printf 'lint {\n        abortOnError = true\n}\n' > "$W/true.gradle"
printf 'lint {\n        abortOnError = false\n}\n' > "$W/false.gradle"
printf 'lint {\n}\n' > "$W/absent.gradle"
root_gate_ok "$W/true.gradle"; check "fixture with abortOnError = true passes" 0 $? # sanity
if root_gate_ok "$W/false.gradle"; then FAIL=$((FAIL+1)); echo "FAIL: abortOnError = false passes the gate premise"; else PASS=$((PASS+1)); echo "ok: abortOnError = false fails the gate premise"; fi
if root_gate_ok "$W/absent.gradle"; then FAIL=$((FAIL+1)); echo "FAIL: a missing abortOnError passes the gate premise"; else PASS=$((PASS+1)); echo "ok: a missing abortOnError fails the gate premise"; fi
root_gate_ok "$DIR/build.gradle.kts"
check "the root build keeps abortOnError = true" 0 $?
BASELINES="$(find "$DIR" -name 'lint-baseline.xml' -not -path '*/build/*' | wc -l | tr -d ' ')"
[ "$BASELINES" -gt 0 ]
check "per-module lint baselines still exist ($BASELINES found)" 0 $?

echo "$PASS passed, $FAIL failed"
[ "$FAIL" = 0 ]
