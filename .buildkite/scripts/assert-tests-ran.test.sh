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

# 13. OPTIONS IN ANY ORDER. The real steps pass --exclude before --not-before, or a path filter
#     before it; an earlier version parsed --not-before only straight after the description, so the
#     sentinel became an include filter and its existence check never ran. The discriminator is the
#     MISSING-sentinel check with other options present: only a parser that actually reads
#     --not-before can produce the "does not exist" failure, whatever precedes it.
mk_missing_case() {
  local D="$WORK/order-$1"; mkdir -p "$D/build/test-results/testDebugUnitTest"
  printf '%s\n' '<?xml version="1.0"?><testsuite name="x" tests="1"><testcase name="ran"/></testsuite>' \
    > "$D/build/test-results/testDebugUnitTest/TEST-x.xml"
  local out
  out="$(bash "$SCRIPT" "$D" "the suite" "${@:2}" --not-before "$D/no-such-sentinel" 2>&1)"
  case "$out" in
    *"does not exist"*) return 0 ;;
    *) echo "wrong failure: $out" >&2; return 1 ;;
  esac
}
mk_missing_case exclude-first --exclude /nowhere
check_passes $? "--exclude before --not-before: the sentinel is still parsed and checked"
mk_missing_case filter-first /modules/services/repositories
check_passes $? "a path filter before --not-before: the sentinel is still parsed and checked"

# 14. AN UNRECOGNISED OPTION IS A LOUD FAILURE, not a path filter: BK 529's silent zero came from a
#     misplaced option that fell through to the filter loop and matched nothing. The step must name it.
D="$WORK/unknown-opt"; mkdir -p "$D/build/test-results/testDebugUnitTest"
printf '%s\n' '<?xml version="1.0"?><testsuite name="x" tests="1"><testcase name="ran"/></testsuite>' \
  > "$D/build/test-results/testDebugUnitTest/TEST-x.xml"
out="$(bash "$SCRIPT" "$D" "the suite" --nope 2>&1)"
check_fails $? "an unknown option passes"
case "$out" in
  *"--nope"*) ok ;;
  *) bad "the unknown option is not named in the failure: $out" ;;
esac

# 11. A FAILING TEST IS STILL RED. The warm-retry fix (see 12) forces test tasks to execute; that
#     must not turn a red suite green. A stub step whose test failed, with its report on disk, has to
#     exit non-zero.
SD4="$WORK/step-red"; mkdir -p "$SD4/cmds" "$SD4/modules/services/repositories/build/test-results/testDebugUnitTest"
cat > "$SD4/cmds/hosted-gradle.sh" <<'STUB'
#!/bin/bash
printf '%s\n' '<testsuite><testcase name="failed"><failure message="boom"/></testcase></testsuite>' \
  > modules/services/repositories/build/test-results/testDebugUnitTest/TEST-red.xml
exit 1
STUB
chmod +x "$SD4/cmds/hosted-gradle.sh"
STEP4="$WORK/step-red.sh"
sed "s|\.buildkite/commands/hosted-gradle.sh|$SD4/cmds/hosted-gradle.sh|;
     s|\.buildkite/commands/assert-tests-ran.sh|$SCRIPT|" \
  "$(dirname "$SCRIPT")/../commands/hosted-cloud-transport-tests.sh" > "$STEP4"
(cd "$SD4" && bash "$STEP4") > /dev/null 2>&1
check_fails $? "a failing suite stays red when its report is on disk"

# 12. THE WARM-RETRY INIT SCRIPT, against a real Gradle build. A retried job reuses the previous
#     checkout, so a test task's outputs are up to date -- or restored from the build cache, which
#     looks the same from outside: fresh XML, no test executed. The init script must make every test
#     task uncacheable and never up to date, so a second run in the same project executes it.
# The repo always ships gradlew; its absence here is a broken checkout, not a reason to skip.
if [ ! -x "$DIR/gradlew" ]; then
  bad "gradlew is missing or not executable, so the warm-retry control cannot run"
else
  GRADLEW="$DIR/gradlew"
  GDIR="$WORK/gradle"; mkdir -p "$GDIR/src/test/java"
  printf '%s\n' 'rootProject.name = "t"' > "$GDIR/settings.gradle.kts"
  cat > "$GDIR/build.gradle.kts" <<'EOF'
plugins { java }
repositories { mavenCentral() }
dependencies { testImplementation("junit:junit:4.13.2") }
EOF
  cat > "$GDIR/src/test/java/TrivialTest.java" <<'EOF'
public class TrivialTest {
    @org.junit.Test public void runs() { org.junit.Assert.assertTrue(true); }
}
EOF
  # --info so the outcome line (EXECUTED / UP-TO-DATE / FROM-CACHE) is in the log.
  # A failed Gradle run must fail this control, never SKIP: a broken JDK or a failed download
  # leaves no up-to-date line in the log either, and letting that reach SKIP would be the same
  # silent green this control exists to refuse.
  (cd "$GDIR" && "$GRADLEW" --no-daemon --build-cache --info test --console=plain) > "$GDIR/run1.log" 2>&1
  rc1=$?
  (cd "$GDIR" && "$GRADLEW" --no-daemon --build-cache --info test --console=plain) > "$GDIR/run2.log" 2>&1
  rc2=$?
  if [ "$rc1" -ne 0 ] || [ "$rc2" -ne 0 ]; then
    bad "a warm-up Gradle run failed (run1=$rc1 run2=$rc2); the control cannot judge a broken build"
  # Only the test task's reuse matters: compile tasks are allowed to be incremental.
  elif grep -q "^> Task :test\( FROM-CACHE\| UP-TO-DATE\)" "$GDIR/run2.log"; then
    # The warm retry reproduced: the second run reused its predecessor's work. Drop run 1's
    # report first -- otherwise a failed forced run leaves run 1's XML on disk and the
    # report check below passes on it.
    rm -rf "$GDIR/build/test-results"
    (cd "$GDIR" && "$GRADLEW" --no-daemon --build-cache --info test --console=plain \
      --init-script "$DIR/.buildkite/commands/hosted-tests-always-run-init.gradle") > "$GDIR/run3.log" 2>&1
    rc3=$?
    [ "$rc3" -eq 0 ] \
      && ok \
      || bad "the forced Gradle run exited $rc3"
    grep -q "^> Task :test\( FROM-CACHE\| UP-TO-DATE\)" "$GDIR/run3.log" \
      && bad "the init script left the warm test task reused instead of executed" \
      || ok
    test -f "$GDIR/build/test-results/test/TEST-TrivialTest.xml" \
      && ok \
      || bad "the forced run wrote no JUnit report"
  else
    # The condition did not reproduce here (cold cache, or a Gradle version that always reruns).
    # Say so rather than counting a pass the control did not earn.
    echo "SKIP: the warm-retry condition did not reproduce in this environment" >&2
  fi
fi

# 15. THE WIRING: every guarded step must call the guard with a sentinel. The release workflow's
#     comment promises all three steps are guarded; only this can keep the promise true.
for step in hosted-voice-tests.sh hosted-all-module-tests.sh hosted-cloud-transport-tests.sh; do
  # The call spans lines (continuation backslashes), so join them before matching.
  if awk '/\\$/{sub(/\\$/,"");printf "%s", $0; next}{print}' "$DIR/.buildkite/commands/$step" \
      | grep -q "assert-tests-ran.sh .*--not-before"; then
    ok
  else
    bad "$step calls the guard without --not-before (stale XML is admissible there)"
  fi
done

# 16. SKIPPED IS NOT RUN. A <testcase> whose only content is <skipped/> ran nothing; a suite
#     where every test is skipped must go red, not certify itself.
#
#     IN GRADLE'S OWN LAYOUT. Gradle writes a skipped case across three lines. The fixture here
#     used to be one line, so this control passed against a shape Gradle never writes: the
#     per-line sed matched the fixture and nothing else.
D="$WORK/skipped"; mkdir -p "$D/build/test-results/testDebugUnitTest"
SKIPPED_XML="$D/build/test-results/testDebugUnitTest/TEST-skip.xml"

# GRADLE'S OWN OUTPUT, not a hand-written copy. This is what
# `:modules:services:voice:testDebugUnitTest` wrote for a probe class with one @Ignore'd test and
# one real one -- the previous fixture here was hand-written and one line, which is a shape Gradle
# never writes, and that is why control 16 passed against code that could not work.
cat > "$SKIPPED_XML" <<'XML'
<?xml version="1.0" encoding="UTF-8"?>
<testsuite name="tmpignored.IgnoredProbeTest" tests="2" skipped="1" failures="0" errors="0" timestamp="2026-12-16T18:45:07.642Z" hostname="runner" time="0.003">
  <properties/>
  <testcase name="aRunTest" classname="tmpignored.IgnoredProbeTest" time="0.001"/>
  <testcase name="anIgnoredTest" classname="tmpignored.IgnoredProbeTest" time="0.0">
    <skipped/>
  </testcase>
  <system-out><![CDATA[]]></system-out>
  <system-err><![CDATA[]]></system-err>
</testsuite>
XML
# ONE RUN, ONE SKIPPED: the run counts and the skip does not, so this file contributes exactly 1.
bash "$SCRIPT" "$D" "the suite" > /dev/null 2>&1
check_passes $? "a suite of one run and one skipped test fails"

# EVERY TEST SKIPPED, SAME LAYOUT: the suite must go red rather than certify itself.
cat > "$SKIPPED_XML" <<'XML'
<?xml version="1.0" encoding="UTF-8"?>
<testsuite name="tmpignored.IgnoredProbeTest" tests="2" skipped="2" failures="0" errors="0" timestamp="2026-12-16T18:45:07.642Z" hostname="runner" time="0.003">
  <properties/>
  <testcase name="anIgnoredTest" classname="tmpignored.IgnoredProbeTest" time="0.0">
    <skipped/>
  </testcase>
  <testcase name="anotherIgnoredTest" classname="tmpignored.IgnoredProbeTest" time="0.0">
    <skipped/>
  </testcase>
  <system-out><![CDATA[]]></system-out>
  <system-err><![CDATA[]]></system-err>
</testsuite>
XML
bash "$SCRIPT" "$D" "the suite" > /dev/null 2>&1
check_fails $? "a fully skipped suite passes"

# THE RED CHECK FOR THE FIX, on the real-layout file. The old per-line strip must still count both
# skipped cases: if it counted zero too, control 16 would be discriminating on something other than
# the multi-line shape, and the fix would be untested.
old_count="$(sed 's|<testcase[^>]*>[[:space:]]*<skipped/>[[:space:]]*</testcase>||g' "$SKIPPED_XML" 2>/dev/null \
  | grep -o '<testcase[ >]' | wc -l | tr -d ' ')"
if [ "$old_count" = "2" ]; then
  ok
else
  bad "the per-line strip no longer miscounts Gradle's multi-line skip (counted $old_count, expected 2)"
fi

# A SKIP THAT CARRIES ATTRIBUTES is still a test that ran nothing: an assumption failure writes
# <skipped message="…" type="…"/>. Matched to its />, not as the bare literal, or this common case
# counts as evidence.
cat > "$SKIPPED_XML" <<'XML'
<?xml version="1.0" encoding="UTF-8"?>
<testsuite name="au.C" tests="2" skipped="2" failures="0" errors="0">
  <properties/>
  <testcase name="needsDevice" classname="au.C" time="0.0">
    <skipped message="org.junit.AssumptionViolatedException: no device" type="org.junit.AssumptionViolatedException"/>
  </testcase>
  <testcase name="needsNetwork" classname="au.C" time="0.0">
    <skipped message="org.junit.AssumptionViolatedException: offline" type="org.junit.AssumptionViolatedException"/>
  </testcase>
</testsuite>
XML
bash "$SCRIPT" "$D" "the suite" > /dev/null 2>&1
check_fails $? "a suite skipped entirely by assumptions passes"
# THE RED CHECK FOR THAT: the bare <skipped/> match must still count both, or the fixture is not
# exercising the attribute and the widening is untested.
bare_count="$(sed 's|<testcase[^>]*>[[:space:]]*<skipped/>[[:space:]]*</testcase>||g' "$SKIPPED_XML" 2>/dev/null \
  | grep -o '<testcase[ >]' | wc -l | tr -d ' ')"
if [ "$bare_count" = "2" ]; then
  ok
else
  bad "the bare-skip match no longer miscounts attributed skips (counted $bare_count, expected 2)"
fi

# ...and the shipped counter must read zero for the same file, so control 16 passes for the reason
# it claims rather than because the whole file failed to parse.
new_count="$(bash "$SCRIPT" --print-count "$SKIPPED_XML" 2>/dev/null)"
if [ "${new_count:-x}" = "0" ]; then
  ok
else
  bad "the joined strip did not remove the skipped cases (counted ${new_count:-nothing}, expected 0)"
fi

echo "$PASS passed, $FAIL failed"
[ "$FAIL" = 0 ]
