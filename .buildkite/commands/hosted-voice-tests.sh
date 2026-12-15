#!/usr/bin/env bash
# The voice-suite step (see pipeline.hosted.yml). The seed-and-suite sequence lives here,
# under bash, instead of inline in the YAML: inline step commands must survive whatever
# shell the runner hands them (the hosted docker plugin used /bin/sh dash — no pipefail).
set -euo pipefail

# The seed fetches its jars from Maven Central directly; on the shared hosted
# egress that is the rate-limited endpoint (#19-#21), so point it at the same
# Google mirror the init script gives Gradle. Laptops keep the script default.
export ROBOLECTRIC_MAVEN_REPO="https://maven-central.storage-download.googleapis.com/maven2"
bash .github/scripts/robolectric-seed.sh

# Preserve the suite's failure status, but print the resolver evidence FIRST:
# under set -e the failing pipeline would exit the script before the grep/find
# blocks, and a red build without its evidence teaches nothing (#19 vs #21 took
# round-trips to tell apart for exactly this reason).
set +e
bash .buildkite/commands/hosted-gradle.sh :modules:services:voice:testDebugUnitTest --info 2>&1 | tee voice-test-output.log
suite_rc=$?
set -e

echo "--- android-all files present under the local Maven repository ---"
find "$HOME/.m2/repository/org/robolectric" -name 'android-all*.jar' 2>/dev/null || true
echo "--- resolver lines from the test log ---"
grep -iE "android-all|robolectric.*\.m2" voice-test-output.log | head -20 || true

exit "$suite_rc"
