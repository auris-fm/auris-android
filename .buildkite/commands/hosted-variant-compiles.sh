#!/bin/bash
# The androidTest + release source-set compile step (pipeline.hosted.yml's
# "androidTest compiles" label, a required merge-queue status). One script so the step's
# command stays a single .buildkite/commands/*.sh call (robolectric-cache.test.sh asserts
# that shape for every Buildkite step).
#
# The release half is hosted-release-compiles.sh; see that script for why it exists,
# its limits, and the app-module exclusion.
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

"$SCRIPT_DIR/hosted-gradle.sh" :app:compileDebugAndroidTestKotlin
"$SCRIPT_DIR/hosted-release-compiles.sh"
