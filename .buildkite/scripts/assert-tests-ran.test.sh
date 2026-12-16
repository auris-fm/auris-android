#!/usr/bin/env bash
# Controls for assert-tests-ran.sh: a green step that ran no tests must fail, and a step that
# ran tests must pass. Each case builds a real build/test-results tree and runs the script on it.
set -uo pipefail
PASS=0
FAIL=0
ok()  { PASS=$((PASS + 1)); }
bad() { FAIL=$((FAIL + 1)); echo "FAIL: $*" >&2; }
DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
SCRIPT="$DIR/.buildkite/commands/assert-tests-ran.sh"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

check_passes() { if [ "$1" -eq 0 ]; then ok; else bad "$2 (exit $1)"; fi; }
check_fails()  { if [ "$1" -ne 0 ]; then ok; else bad "$2 (exit 0, expected failure)"; fi; }

# 1. THE CASE THAT MOTIVATED THIS: BUILD SUCCESSFUL, a report directory, and every tasks' XML
#    present -- but no <testcase>. A task that executed and ran zero tests looks exactly like this.
D="$WORK/zero"; mkdir -p "$D/build/test-results/testDebugUnitTest"
printf '%s\n' '<?xml version="1.0"?><testsuite name="x" tests="0" failures="0"></testsuite>' \
  > "$D/build/test-results/testDebugUnitTest/TEST-x.xml"
zero_out="$(bash "$SCRIPT" "$D" "the suite" 2>&1)"
zero_rc=$?
check_fails $zero_rc "a suite with zero test cases passes"
case "$zero_out" in
  *"ran 0 tests"*) ok ;;
  *) bad "the failure does not say zero tests ran: $zero_out" ;;
esac

# 2. NO REPORT DIRECTORY AT ALL is zero tests. The step must not treat its absence as a pass --
#    that is precisely the silent green this exists to stop.
D="$WORK/missing"; mkdir -p "$D"
bash "$SCRIPT" "$D" "the suite" > /dev/null 2>&1
check_fails $? "a missing report directory passes"

# 3. TESTS THAT RAN pass, and several <testcase> elements on ONE line are all counted (grep would
#    otherwise count one line and undercount a real suite).
D="$WORK/ran"; mkdir -p "$D/build/test-results/testDebugUnitTest"
printf '%s\n' '<?xml version="1.0"?><testsuite name="x" tests="3"><testcase name="a"/><testcase name="b"/><testcase name="c"/></testsuite>' \
  > "$D/build/test-results/testDebugUnitTest/TEST-x.xml"
bash "$SCRIPT" "$D" "the suite" > /dev/null 2>&1
check_passes $? "a suite with test cases fails"
out="$(bash "$SCRIPT" "$D" "the suite" 2>&1)"
echo "$out" | grep -q "3 test case(s)" && ok || bad "the count is wrong (multi-per-line): $out"

# 4. A FILTERED STEP IS NOT SATISFIED BY ANOTHER MODULE'S RESULTS. The voice step covers one
#    module; another module's results must not make it look green.
D="$WORK/filter"; mkdir -p "$D/build/test-results"
mkdir -p "$D/modules/services/views/build/test-results/testDebugUnitTest"
printf '%s\n' '<testsuite><testcase name="v"/></testsuite>' \
  > "$D/modules/services/views/build/test-results/testDebugUnitTest/TEST-v.xml"
bash "$SCRIPT" "$D" "voice" "/modules/services/voice" > /dev/null 2>&1
check_fails $? "a step is satisfied by another module's results"
cp -r "$D/modules/services/views/build/test-results/testDebugUnitTest" "$D/modules/services/voice/build/test-results/" 2>/dev/null \
  || { mkdir -p "$D/modules/services/voice/build/test-results/testDebugUnitTest"; cp "$D/modules/services/views/build/test-results/testDebugUnitTest/TEST-v.xml" "$D/modules/services/voice/build/test-results/testDebugUnitTest/"; }
bash "$SCRIPT" "$D" "voice" "/modules/services/voice" > /dev/null 2>&1
check_passes $? "a step with its own module's results fails"

# 5. --exclude is the complement: a step covering "everything except voice" must not be satisfied
#    by voice's results alone, which is the exact shape of the all-modules step.
D="$WORK/exclude"; mkdir -p "$D/modules/services/voice/build/test-results/testDebugUnitTest"
printf '%s\n' '<testsuite><testcase name="v"/></testsuite>' \
  > "$D/modules/services/voice/build/test-results/testDebugUnitTest/TEST-v.xml"
bash "$SCRIPT" "$D" "all-module" --exclude /modules/services/voice > /dev/null 2>&1
check_fails $? "an excluded module's results satisfy the step"
mkdir -p "$D/modules/services/views/build/test-results/testDebugUnitTest"
printf '%s\n' '<testsuite><testcase name="w"/></testsuite>' \
  > "$D/modules/services/views/build/test-results/testDebugUnitTest/TEST-w.xml"
out="$(bash "$SCRIPT" "$D" "all-module" --exclude /modules/services/voice 2>&1)"
check_passes $? "a step with its own modules' results fails"
echo "$out" | grep -q "1 test case(s)" \
  && ok || bad "the excluded module was counted: $out"

# 6. STALE REPORTS DO NOT COUNT. A persistent checkout keeps last run's XML; an up-to-date or
#    skipped task never rewrites it. With a sentinel written after that file, the run must be judged
#    as zero tests -- the same false green, one step removed.
D="$WORK/stale"; mkdir -p "$D/build/test-results/testDebugUnitTest"
printf '%s\n' '<testsuite><testcase name="old"/></testsuite>' \
  > "$D/build/test-results/testDebugUnitTest/TEST-old.xml"
sleep 1
SENTINEL="$WORK/stale.sentinel"; : > "$SENTINEL"
bash "$SCRIPT" "$D" "the suite" --not-before "$SENTINEL" > /dev/null 2>&1
check_fails $? "a report older than the step's start satisfies the guard"

# 7. AND A REPORT WRITTEN DURING THIS STEP DOES COUNT, so the guard is not merely disabled.
D="$WORK/fresh"; mkdir -p "$D/build/test-results/testDebugUnitTest"
SENTINEL="$WORK/fresh.sentinel"; : > "$SENTINEL"
# -newer is strictly newer: on a coarse-clock filesystem the report can land on the sentinel's
# own timestamp if written in the same tick, so give the ordering real distance.
sleep 1
printf '%s\n' '<testsuite><testcase name="new"/></testsuite>' \
  > "$D/build/test-results/testDebugUnitTest/TEST-new.xml"
bash "$SCRIPT" "$D" "the suite" --not-before "$SENTINEL" > /dev/null 2>&1
check_passes $? "a report written during the step counts"

# 8. A MISSING SENTINEL IS A FAILURE, not silently "judge everything": a typo in the caller would
#    otherwise turn the guard back into the stale-tolerant version it replaced.
bash "$SCRIPT" "$D" "the suite" --not-before "$WORK/no-such-sentinel" > /dev/null 2>&1
check_fails $? "a missing sentinel passes"

# 9. A FAILING TEST MAKES THE STEP RED, even though the guard counts the failure's own XML as
#    tests that ran: the step script must remember Gradle's exit code and fail the step.
#    Run the real step script against a stub Gradle that fails and a report the guard accepts.
SD="$WORK/step"; mkdir -p "$SD/cmds" "$SD/modules/services/repositories/build/test-results/testDebugUnitTest"
cat > "$SD/cmds/hosted-gradle.sh" <<'STUB'
#!/bin/bash
printf '%s\n' '<testsuite><testcase name="ran-then-failed"/></testsuite>' \
  > modules/services/repositories/build/test-results/testDebugUnitTest/TEST-fail.xml
exit 1
STUB
chmod +x "$SD/cmds/hosted-gradle.sh"
STEP="$WORK/step.sh"
sed "s|\.buildkite/commands/hosted-gradle.sh|$SD/cmds/hosted-gradle.sh|;
     s|\.buildkite/commands/assert-tests-ran.sh|$SCRIPT|" \
  "$(dirname "$SCRIPT")/../commands/hosted-cloud-transport-tests.sh" > "$STEP"
(cd "$SD" && bash "$STEP") > /dev/null 2>&1
check_fails $? "a failing test makes the guarded step red"
# And a passing stub that wrote its report must leave it green, so the red above is the
# exit code, not the report. Sleep first so the report is strictly newer than the sentinel.
cat > "$SD/cmds/hosted-gradle.sh" <<'STUB'
#!/bin/bash
sleep 1
printf '%s\n' '<testsuite><testcase name="passed"/></testsuite>' \
  > modules/services/repositories/build/test-results/testDebugUnitTest/TEST-pass.xml
exit 0
STUB
(cd "$SD" && bash "$STEP") > /dev/null 2>&1
check_passes $? "a passing suite keeps the guarded step green"

# 10. THE REAL RED: a --tests filter that matches nothing. Gradle exits 0 having written no
#     report at all, and the guard must fail the step naming what is missing. A fresh tree, so
#     no report from the case above can race the new sentinel.
SD2="$WORK/step-empty"; mkdir -p "$SD2/cmds" "$SD2/modules/services/repositories/build/test-results/testDebugUnitTest"
cat > "$SD2/cmds/hosted-gradle.sh" <<'STUB'
#!/bin/bash
exit 0
STUB
STEP2="$WORK/step-empty.sh"
sed "s|\.buildkite/commands/hosted-gradle.sh|$SD2/cmds/hosted-gradle.sh|;
     s|\.buildkite/commands/assert-tests-ran.sh|$SCRIPT|" \
  "$(dirname "$SCRIPT")/../commands/hosted-cloud-transport-tests.sh" > "$STEP2"
(cd "$SD2" && bash "$STEP2" > "$SD2/step.out" 2>&1)
check_fails $? "an empty --tests filter fails the step"
grep -q "ran 0 tests" "$SD2/step.out" \
  && ok "and the guard names the empty result" \
  || bad "the guard's failure line is missing from the step output"

# 11. A RETRY ON A WARM AGENT: the previous run's reports are still on disk and the retried Gradle
#     invocation runs nothing (every task up to date). The guard must fail the step, because no test
#     ran this time -- BK 517's all-module step went red for exactly this, on a legitimate retry.
SD3="$WORK/step-warm"; mkdir -p "$SD3/cmds" "$SD3/modules/services/repositories/build/test-results/testDebugUnitTest"
printf '%s\n' '<testcase name="from-the-previous-run"/>' \
  > "$SD3/modules/services/repositories/build/test-results/testDebugUnitTest/TEST-old.xml"
sleep 1
cat > "$SD3/cmds/hosted-gradle.sh" <<'STUB'
#!/bin/bash
# Up to date: exits 0 and writes nothing. The old XML stays exactly where it was.
exit 0
STUB
STEP3="$WORK/step-warm.sh"
sed "s|\.buildkite/commands/hosted-gradle.sh|$SD3/cmds/hosted-gradle.sh|;
     s|\.buildkite/commands/assert-tests-ran.sh|$SCRIPT|;
     s|\.buildkite/commands/clear-test-results.sh|$DIR/.buildkite/commands/clear-test-results.sh|" \
  "$(dirname "$SCRIPT")/../commands/hosted-cloud-transport-tests.sh" > "$STEP3"
(cd "$SD3" && bash "$STEP3" > "$SD3/step.out" 2>&1)
check_fails $? "a retry that ran nothing passes on the previous run's reports"
grep -q "ran 0 tests" "$SD3/step.out" \
  && ok "and the failure names zero tests rather than a missing directory" \
  || bad "the retry failure line is missing from the step output"

# 12. THE SAME WARM TREE, WITH THE STEP'S CLEANUP: the stale reports are gone before Gradle runs, so
#     the identical retry is judged on the same (empty) evidence and still fails -- and a run that
#     does write fresh reports passes even though the tree was warm.
cat > "$SD3/cmds/hosted-gradle.sh" <<'STUB'
#!/bin/bash
printf '%s\n' '<testsuite><testcase name="fresh"/></testsuite>' \
  > modules/services/repositories/build/test-results/testDebugUnitTest/TEST-fresh.xml
exit 0
STUB
# Case 11's cleanup emptied the result directory. Put the directory back (as a warm checkout has
# it) with a stale report, and a stub that refreshes the existing file in place -- the shape a
# retried Gradle run has when it does write, since it never creates the directory itself.
rm -rf "$SD3/modules/services/repositories/build/test-results/testDebugUnitTest"
mkdir -p "$SD3/modules/services/repositories/build/test-results/testDebugUnitTest"
printf '%s\n' '<testcase name="from-the-previous-run"/>' \
  > "$SD3/modules/services/repositories/build/test-results/testDebugUnitTest/TEST-fresh.xml"
cat > "$SD3/cmds/hosted-gradle.sh" <<'STUB'
#!/bin/bash
printf '%s\n' '<testsuite><testcase name="fresh"/></testsuite>' \
  > modules/services/repositories/build/test-results/testDebugUnitTest/TEST-fresh.xml
exit 0
STUB
# Rewriting the stub clears its executable bit; without this the step would fail for the wrong reason.
chmod +x "$SD3/cmds/hosted-gradle.sh"
(cd "$SD3" && bash "$STEP3" > "$SD3/step2.out" 2>&1)
check_passes $? "a warm tree whose run did write reports passes"
grep -q 'testcase name="fresh"' "$SD3/modules/services/repositories/build/test-results/testDebugUnitTest/TEST-fresh.xml" \
  && ok \
  || bad "the fresh report is not the one on disk after the run"
grep -q 'from-the-previous-run' "$SD3/step2.out" \
  && bad "the previous run's test name still appears in this run's evidence" \
  || ok

echo "$PASS passed, $FAIL failed"
[ "$FAIL" = 0 ]
