#!/usr/bin/env bash
# The hosted voice-suite step (see pipeline.hosted.yml). The docker plugin runs step
# commands with /bin/sh -e -c, which is dash on Debian/Ubuntu — no pipefail, so the
# seed-and-suite sequence lives here, under bash, instead of inline in the YAML.
set -euo pipefail

bash .github/scripts/robolectric-seed.sh
bash .buildkite/commands/hosted-gradle.sh :modules:services:voice:testDebugUnitTest --info 2>&1 | tee voice-test-output.log
echo "--- android-all files present under the local Maven repository ---"
find "$HOME/.m2/repository/org/robolectric" -name 'android-all*.jar' 2>/dev/null || true
echo "--- resolver lines from the test log ---"
grep -iE "android-all|robolectric.*\.m2" voice-test-output.log | head -20 || true
