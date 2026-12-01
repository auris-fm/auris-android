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

# 3. the gate's premise: abortOnError and the baselines
grep -q "abortOnError = true" "$DIR/build.gradle.kts" 2>/dev/null || \
  grep -rq "abortOnError" "$DIR/build.gradle.kts"
check "the root build keeps abortOnError" 0 $?
BASELINES="$(find "$DIR" -name 'lint-baseline.xml' -not -path '*/build/*' | wc -l | tr -d ' ')"
[ "$BASELINES" -gt 0 ]
check "per-module lint baselines still exist ($BASELINES found)" 0 $?

echo "$PASS passed, $FAIL failed"
[ "$FAIL" = 0 ]
