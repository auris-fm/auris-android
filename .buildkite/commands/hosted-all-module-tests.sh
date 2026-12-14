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

SDKS="$( {
  sed -n 's/^[[:space:]]*set("targetSdkVersion", \([0-9][0-9]*\))$/\1/p' dependencies.gradle.kts | head -1
  grep -rh '^sdk=[0-9]' --include='robolectric.properties' . 2>/dev/null | sed 's/^sdk=//' || true
  grep -rhoE 'sdk *= *(\[[0-9, ]+\]|Build\.VERSION_CODES\.S\b)' --include='*.kt' app modules 2>/dev/null \
    | { grep -oE '[0-9]+' || true; grep -oE 'VERSION_CODES\.S\b' | sed 's/.*/31/' || true; }
} | sort -un )"
[ -n "$SDKS" ] || { echo "FAIL: derived an empty SDK set" >&2; exit 1; }
echo "--- seeding android-all for SDKs: $(echo "$SDKS" | tr '\n' ' ')"
for sdk in $SDKS; do
  ROBOLECTRIC_SDK="$sdk" bash .github/scripts/robolectric-seed.sh
done

# Preserve the suite's failure status, but keep the full output as an artifact first:
# the report upload only has meaning alongside the log that explains it.
set +e
bash .buildkite/commands/hosted-gradle.sh testDebugUnitTest --continue \
  -x :modules:services:voice:testDebugUnitTest --info 2>&1 | tee all-module-test-output.log
suite_rc=$?
set -e

echo "--- android-all files present under the local Maven repository ---"
find "$HOME/.m2/repository/org/robolectric" -name 'android-all*.jar' 2>/dev/null || true
echo "--- resolver lines from the test log ---"
grep -iE "android-all|robolectric.*\.m2" all-module-test-output.log | head -20 || true

exit "$suite_rc"
