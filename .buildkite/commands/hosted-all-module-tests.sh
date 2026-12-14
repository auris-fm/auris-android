#!/usr/bin/env bash
# The all-module unit-test step (see pipeline.hosted.yml): one Gradle invocation of
# testDebugUnitTest across every module that has the task, --continue so one red module
# still reports the rest. Replaces the :app-only step: a broken test file in any module
# sat on main with the pipeline green as long as no dedicated step compiled it.
#
# Robolectric seeding: suites in most modules (repositories, player, settings, ...) use
# Robolectric without a robolectric.properties, so they resolve the module's targetSdk
# default at run time; the voice suite pins sdk=35. Each resolves a different
# android-all-instrumented jar, so both are seeded here before the run. Both coordinates
# are derived inside the seed script, never hardcoded: the default-SDK one is read from
# dependencies.gradle.kts's targetSdkVersion, the voice one from its robolectric.properties
# pin, so a bump moves the requirement with it.
#
# Voice is excluded (-x): the dedicated voice:testDebugUnitTest step still owns that
# suite, and running it here too would double its wall time for nothing.
set -euo pipefail

# Same mirror as the voice step: Maven Central direct egress is the rate-limited endpoint.
export ROBOLECTRIC_MAVEN_REPO="https://maven-central.storage-download.googleapis.com/maven2"

# The module default Robolectric resolves when a suite has no robolectric.properties.
DEFAULT_SDK="$(sed -n 's/^[[:space:]]*set("targetSdkVersion", \([0-9][0-9]*\))$/\1/p' dependencies.gradle.kts | head -1)"
[ -n "$DEFAULT_SDK" ] || { echo "FAIL: no set(\"targetSdkVersion\", N) in dependencies.gradle.kts" >&2; exit 1; }

ROBOLECTRIC_SDK="$DEFAULT_SDK" bash .github/scripts/robolectric-seed.sh
bash .github/scripts/robolectric-seed.sh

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
