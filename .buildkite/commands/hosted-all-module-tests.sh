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

# ROBOLECTRIC MUST LOOK WHERE THE SEED WROTE. The container runs as the agent's uid with no home,
# so HOME=/tmp/home, and the seed puts the jars at $ROBOLECTRIC_M2_DIR (/m2/repository, the mounted
# cache). Robolectric does not read that variable: it resolves $HOME/.m2/repository. Two different
# directories, so the seeded jars were never found, and the resolver silently fell back to a Maven
# fetch that linux-la's egress blocks -- BK 577, where every Robolectric class failed at classMethod
# while the compile step passed.
#
# Link rather than set a property: robolectric.offline=true reads only the flat dependency.dir, not
# a Maven-layout store, so it would fail every class a different way. This keeps the seed's layout.
if [ -n "${ROBOLECTRIC_M2_DIR:-}" ]; then
  mkdir -p "$(dirname "$HOME/.m2")"
  [ -e "$HOME/.m2" ] || ln -s "$(dirname "$ROBOLECTRIC_M2_DIR")" "$HOME/.m2"
fi

SDKS="$(bash .buildkite/commands/derive-test-sdk-list.sh .)"
[ -n "$SDKS" ] || { echo "FAIL: derived an empty SDK set" >&2; exit 1; }
echo "--- seeding android-all for SDKs: $(echo "$SDKS" | tr '\n' ' ')"
for sdk in $SDKS; do
  ROBOLECTRIC_SDK="$sdk" bash .github/scripts/robolectric-seed.sh
done

echo "--- robolectric resolution ---"
echo "user.home=$HOME"
echo "seed cache=${ROBOLECTRIC_M2_DIR:-$HOME/.m2/repository}"
ls -1 "$HOME/.m2/repository/org/robolectric" 2>/dev/null | head -10 || echo "(no robolectric dir under \$HOME/.m2)"

# Preserve the suite's failure status, but keep the full output as an artifact first:
# the report upload only has meaning alongside the log that explains it.
set +e
# Marks the start of this step's Gradle run: only test reports newer than this count as
# evidence (a persistent checkout keeps the last run's XML).
TESTS_RAN_SENTINEL="$(mktemp)"
trap 'rm -f "$TESTS_RAN_SENTINEL"' EXIT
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
