#!/bin/bash
# The androidTest + release source-set compile step (pipeline.hosted.yml's
# "androidTest compiles" label, a required merge-queue status). One script so the step's
# command stays a single .buildkite/commands/*.sh call (robolectric-cache.test.sh asserts
# that shape for every Buildkite step).
#
# The release half exists because Android CI never compiled the release variant: PR 221
# left a dangling `@Binds @IntoSet` in the analytics release source set and main's
# release build went red with every PR check green. See hosted-release-compiles.sh for
# the discovery and the app-module exclusion.
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

"$SCRIPT_DIR/hosted-gradle.sh" :app:compileDebugAndroidTestKotlin
"$SCRIPT_DIR/hosted-release-compiles.sh"
