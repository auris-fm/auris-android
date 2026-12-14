#!/usr/bin/env bash
# The all-module unit-test step (see pipeline.hosted.yml): one Gradle invocation of
# testDebugUnitTest across every module that has the task, --continue so one red module
# still reports the rest. Replaces the :app-only step: a broken test file in any module
# sat on main with the pipeline green as long as no dedicated step compiled it.
#
# Robolectric seeding: suites in most modules (repositories, player, settings, ...) use
# Robolectric without a robolectric.properties, so they resolve the module's targetSdk
# default (36) at run time; the voice suite pins sdk=35. Each resolves a different
# android-all-instrumented jar, so both are seeded here before the run. The coordinate is
# derived inside the seed script, never hardcoded, so a pin bump moves the requirement.
set -euo pipefail

# Same mirror as the voice step: Maven Central direct egress is the rate-limited endpoint.
export ROBOLECTRIC_MAVEN_REPO="https://maven-central.storage-download.googleapis.com/maven2"

# Suites without a robolectric.properties default to the targetSdk (36); the voice pin is 35.
for sdk in 36 35; do
  ROBOLECTRIC_SDK="$sdk" bash .github/scripts/robolectric-seed.sh
done

# Preserve the suite's failure status, but keep the full output as an artifact first:
# the report upload only has meaning alongside the log that explains it.
set +e
bash .buildkite/commands/hosted-gradle.sh testDebugUnitTest --continue --info 2>&1 | tee all-module-test-output.log
suite_rc=$?
set -e

echo "--- android-all files present under the local Maven repository ---"
find "$HOME/.m2/repository/org/robolectric" -name 'android-all*.jar' 2>/dev/null || true
echo "--- resolver lines from the test log ---"
grep -iE "android-all|robolectric.*\.m2" all-module-test-output.log | head -20 || true

exit "$suite_rc"
