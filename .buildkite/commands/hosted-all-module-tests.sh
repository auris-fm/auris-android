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
trap 'rm -f "$TESTS_RAN_SENTINEL"' EXIT
if [ "${HOSTED_COMPILE_TEST_SPLIT:-0}" = 1 ]; then
  # Small host: compile every module's unit-test sources first, stop the Kotlin daemon, then run
  # the tests. Gradle interleaves compile and test per module, so in one invocation the Kotlin
  # daemon stays resident through the test phase; on a host whose memory does not fit the daemon
  # next to the build JVM and a test executor, dropping it before the tests is the room. Task
  # names (no project paths) match every module that has the task; voice is excluded, as below.
  bash .buildkite/commands/hosted-gradle.sh compileDebugUnitTestKotlin compileDebugUnitTestJavaWithJavac \
    compileTestKotlin compileTestJava --continue \
    -x :modules:services:voice:compileDebugUnitTestKotlin \
    -x :modules:services:voice:compileDebugUnitTestJavaWithJavac 2>&1 | tee all-module-compile-output.log
  compile_rc=$?
  pkill -f KotlinCompileDaemon 2>/dev/null || true
  # Free the compile phase's build JVM before the test phase: the test run starts its own
  # (different -Dorg.gradle.jvmargs), and the old 2 GB JVM should not sit beside it. Inside
  # this job's container only: on a host `--stop` would kill other lanes' daemons.
  ./gradlew --stop > /dev/null 2>&1 || true
  # THE TEST PHASE'S BUILD JVM: a fresh single-use daemon (--no-daemon) with a smaller heap —
  # during tests the build JVM only orchestrates, the test executor forks do the work — and
  # G1PeriodicGCInterval so G1 hands unused heap back to the OS every 60 s. -Dorg.gradle.jvmargs
  # REPLACES the compile phase's list rather than adding to it, so every flag it carried is
  # kept and only the -Xmx value is replaced: GRADLE_DAEMON_JVMARGS is the host hook's value (or
  # hosted-gradle.sh's default when the host sets none, la-ci).
  test_daemon_jvmargs="$(printf '%s' "${GRADLE_DAEMON_JVMARGS:--Xmx4g -XX:MaxMetaspaceSize=1g -XX:+UseG1GC}" |
    sed -E 's/-Xmx[0-9]+[kKmMgG]?/-Xmx1536m/') -XX:G1PeriodicGCInterval=60000"
  # WITNESS: the test phase's build JVM reports its own flags while it runs — pid, command line
  # and VM.flags — so the log proves which heap the tests actually ran with, not only what was
  # passed on the command line. Started before the run; prints once, when the daemon appears.
  (
    for _ in $(seq 1 300); do
      pid="$(pgrep -f 'org.gradle.launcher.daemon.bootstrap.GradleDaemon' | head -n 1 || true)"
      if [ -n "$pid" ]; then
        {
          echo "--- witness: the test phase's build JVM (pid $pid)"
          tr '\0' ' ' < "/proc/$pid/cmdline" 2>/dev/null || ps -o args= -p "$pid" || true
          echo
          jcmd "$pid" VM.flags 2>/dev/null || echo "(jcmd VM.flags unavailable)"
        } | tee -a build-jvm-witness.txt
        break
      fi
      sleep 1
    done
  ) &
  witness_pid=$!
  # GRADLE_TEST_MAX_WORKERS, when the host sets it, lowers the worker count for the test phase
  # only (a small host fits one test executor at a time); empty, hosted-gradle.sh's default holds.
  GRADLE_DAEMON_JVMARGS="$test_daemon_jvmargs" GRADLE_MAX_WORKERS="${GRADLE_TEST_MAX_WORKERS:-}" \
    bash .buildkite/commands/hosted-gradle.sh testDebugUnitTest --continue \
    -x :modules:services:voice:testDebugUnitTest --info 2>&1 | tee all-module-test-output.log
  suite_rc=$?
  # The run is over: the daemon is gone, so a witness still polling has seen nothing to print.
  kill "$witness_pid" 2>/dev/null || true
  wait "$witness_pid" 2>/dev/null || true
  [ "$compile_rc" -eq 0 ] || suite_rc=$compile_rc
else
  bash .buildkite/commands/hosted-gradle.sh testDebugUnitTest --continue \
    -x :modules:services:voice:testDebugUnitTest --info 2>&1 | tee all-module-test-output.log
  suite_rc=$?
fi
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
