#!/usr/bin/env bash
# The all-module unit-test step (see pipeline.hosted.yml): one Gradle invocation of
# testDebugUnitTest across every module that has the task, --continue so one red module
# still reports the rest. Replaces the :app-only step: a broken test file in any module
# sat on main with the pipeline green as long as no dedicated step compiled it.
#
# Robolectric seeding: suites resolve different android-all jars depending on their pins — the
# targetSdk default for unpinned suites, sdk= robolectric.properties pins across the tree, and
# literal @Config(sdk = [N]) pins (Build.VERSION_CODES.S counts as 31). Each resolves a different
# android-all-instrumented jar at run time, and Robolectric fetches a missing one from Maven
# directly — the rate-limited egress this step exists to avoid. So the SDK set is DERIVED from the
# tree, never hardcoded: every robolectric.properties pin, every @Config literal, plus the
# targetSdkVersion default. A new pin moves the requirement with it.
#
# Voice is excluded (-x): the dedicated voice:testDebugUnitTest step still owns that
# suite, and running it here too would double its wall time for nothing.
set -euo pipefail

# Same mirror as the voice step: Maven Central direct egress is the rate-limited endpoint.
export ROBOLECTRIC_MAVEN_REPO="https://maven-central.storage-download.googleapis.com/maven2"

SDKS="$(bash .buildkite/commands/derive-test-sdk-list.sh .)"
[ -n "$SDKS" ] || { echo "FAIL: derived an empty SDK set" >&2; exit 1; }
echo "--- seeding android-all for SDKs: $(echo "$SDKS" | tr '\n' ' ')"
for sdk in $SDKS; do
  ROBOLECTRIC_SDK="$sdk" bash .github/scripts/robolectric-seed.sh
done

# Preserve the suite's failure status, but keep the full output as an artifact first:
# the report upload only has meaning alongside the log that explains it.
set +e
# Marks the start of this step's Gradle run: only test reports newer than this count as
# evidence (a persistent checkout keeps the last run's XML).
TESTS_RAN_SENTINEL="$(mktemp)"
# Stale crash logs from earlier runs would muddle the witness read: start clean,
# like vm-mem.log below.
rm -f /gradle-home/hs_err_pid*.log 2>/dev/null || true
# VM memory samples WHILE the tests run: a container's `free` reads the VM's
# /proc/meminfo, so this is the VM total, sampled from inside (no colima in here).
# Started BEFORE the Gradle run and written to /gradle-home (the bind mount), so the
# log covers the whole run and survives the container dying; the after-tests witness
# step uploads it.
# Every 30 s (every 3rd tick) also list the java processes with RSS, so we can
# see WHICH process grows — the hypothesis under test is outside-heap build-up
# (Robolectric classloaders/metaspace) in one long-lived worker.
SAMPLER_TICK=0
while :; do
  date +%T; free -m | sed -n 2p
  if [ $((SAMPLER_TICK % 3)) -eq 0 ]; then
    ps -eo pid,rss,args | grep '[j]ava' | cut -c1-160 || true
    # The Kotlin daemon (strategy=daemon) is a separate JVM; name it explicitly so
    # the RSS lines can be attributed even if its args hide behind the 160-char cut.
    ps -eo pid,rss,args | grep '[K]otlinCompileDaemon' | cut -c1-160 || true
  fi
  # Every 5 min: NMT summary of the build JVM — the NativeMemoryTracking flag on
  # the daemon records data nobody reads unless something prints it. The build
  # pid is the single-use Gradle daemon this --no-daemon gradlew run creates.
  if [ $((SAMPLER_TICK % 30)) -eq 0 ]; then
    JCMD="$(command -v jcmd || true)"
    [ -z "$JCMD" ] && [ -n "${JAVA_HOME:-}" ] && JCMD="$JAVA_HOME/bin/jcmd"
    if [ -n "$JCMD" ]; then
      BUILD_PID="$(pgrep -f GradleDaemon | head -1)"
      [ -n "$BUILD_PID" ] && { echo "--- NMT summary (pid $BUILD_PID)"; "$JCMD" "$BUILD_PID" VM.native_memory summary 2>&1 | grep -E '^(Total|-)' || true; }
    fi
  fi
  SAMPLER_TICK=$((SAMPLER_TICK + 1))
  sleep 10
done > /gradle-home/vm-mem.log &
VM_SAMPLER_PID=$!
trap 'kill $VM_SAMPLER_PID 2>/dev/null; rm -f "$TESTS_RAN_SENTINEL"' EXIT
bash .buildkite/commands/hosted-gradle.sh testDebugUnitTest --continue \
  -x :modules:services:voice:testDebugUnitTest --info 2>&1 | tee all-module-test-output.log
suite_rc=$?
set -e

echo "--- android-all files present under the local Maven repository ---"
find "$HOME/.m2/repository/org/robolectric" -name 'android-all*.jar' 2>/dev/null || true
echo "--- resolver lines from the test log ---"
grep -iE "android-all|robolectric.*\.m2" all-module-test-output.log | head -20 || true

# Green is not evidence: a task can execute and run nothing. The JUnit XML is. Voice is excluded
# from this step, so it is excluded from the count too; the voice step asserts its own.
bash .buildkite/commands/assert-tests-ran.sh . "the all-module unit tests" --exclude /modules/services/voice \
  --not-before "$TESTS_RAN_SENTINEL" \
  || suite_rc=1

exit "$suite_rc"
