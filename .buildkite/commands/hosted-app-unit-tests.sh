#!/usr/bin/env bash
# The :app unit-test step (see pipeline.hosted.yml). Kept in a script under bash for the
# same reason as hosted-voice-tests.sh: inline step commands must survive whatever shell
# the runner hands them (the hosted docker plugin runs /bin/sh dash — no pipefail).
#
# Why this step exists: `:app`'s unit-test sourceset was compiled by NO hosted pipeline
# step, so a broken test file (EchoReferenceObservationTest against the current
# VoiceSegmenterResult.SpeechStarted signature) sat on main for weeks with CI green.
# This step compiles AND runs every :app unit test, so a stale test fails the PR build
# the commit that broke it lands in.
set -euo pipefail

# The seed fetches its jars from Maven Central directly; on the shared hosted
# egress that is the rate-limited endpoint (#19-#21), so point it at the same
# Google mirror the init script gives Gradle. Laptops keep the script default.
export ROBOLECTRIC_MAVEN_REPO="https://maven-central.storage-download.googleapis.com/maven2"
bash .github/scripts/robolectric-seed.sh

exec bash .buildkite/commands/hosted-gradle.sh :app:testDebugUnitTest --info
