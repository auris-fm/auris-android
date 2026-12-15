#!/usr/bin/env bash
# The :app unit-test step (see pipeline.hosted.yml). Kept in a script under bash for the
# same reason as hosted-voice-tests.sh: inline step commands must survive whatever shell
# the runner hands them (the mini runner's login shell is not guaranteed to be bash).
set -euo pipefail

# Preserve the suite's failure status, but keep the full output as an artifact first:
# the report upload only has meaning alongside the log that explains it.
set +e
bash .buildkite/commands/hosted-gradle.sh :app:testDebugUnitTest --info 2>&1 | tee app-test-output.log
suite_rc=$?
set -e

exit "$suite_rc"
