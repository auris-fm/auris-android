#!/bin/bash
# Run a Gradle command inside the pinned Android SDK container (see pipeline.hosted.yml).
#
# The image (ghcr.io/cirruslabs/android-sdk:36, pinned by digest) ships OpenJDK 21, the SDK
# (platform 36, build-tools, platform-tools, ACCEPTED licenses) and the tools our scripts call.
# Nothing is installed per job: the previous per-job commandline-tools install died on images
# without unzip, and downloading the SDK on every step cost minutes per job for nothing.
#
# The platforms and build-tools are still NOT pinned here: the image carries API 36, and when
# the build declares a higher level (compileSdkVersion in dependencies.gradle.kts), AGP
# installs it on first use because the image's licenses are accepted. Pinning them here would
# create a second copy of the SDK version to keep in sync.
#
# The Robolectric android-all jar is fetched by the shared seed script (see the pipeline's
# voice step), matching what the Actions job this pipeline replaced did.
set -euo pipefail

[ -n "${ANDROID_HOME:-}" ] || { echo "FAIL: ANDROID_HOME is not set (the pipeline must pass it per container; the docker plugin does not inherit the pipeline env block)" >&2; exit 1; }
[ -x "$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" ] || { echo "FAIL: no sdkmanager under ANDROID_HOME=$ANDROID_HOME — the pinned SDK image is wrong or was replaced" >&2; exit 1; }

exec ./gradlew --no-daemon --build-cache "$@"
