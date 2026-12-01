#!/bin/bash
# Run a Gradle command on Buildkite hosted Linux, where no Android SDK is preinstalled.
#
# Hosted linux-small agents are bare: the docker image (eclipse-temurin:21, see
# pipeline.hosted.yml) ships a JDK but no Android SDK, and hosted agents are ephemeral, so
# nothing installed on a previous run survives. The commandline-tools download therefore
# runs per job; it costs a couple of minutes per step and buys a hermetic setup.
#
# The platforms and build-tools are NOT pinned here: once commandline-tools is present and
# all licenses are accepted, the Android Gradle plugin installs exactly the platform,
# build-tools and platform-tools level the build declares (compileSdkVersion in
# dependencies.gradle.kts). Pinning them separately would create a second copy of the
# SDK version to keep in sync — the drift bug this replaces in the Actions job, which
# relied on ubuntu-latest's preinstalled SDK.
#
# The Robolectric android-all jar is fetched by the shared seed script (see the pipeline's
# voice step), matching what the Actions job this pipeline replaced did.
set -euo pipefail

if [ ! -x "$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" ]; then
  echo "Installing Android commandline-tools..."
  mkdir -p "$ANDROID_HOME/cmdline-tools"
  curl -fsSL -o /tmp/tools.zip "https://dl.google.com/android/repository/commandlinetools-linux-13114758_latest.zip"
  unzip -q /tmp/tools.zip -d "$ANDROID_HOME/cmdline-tools"
  mv "$ANDROID_HOME/cmdline-tools/cmdline-tools" "$ANDROID_HOME/cmdline-tools/latest"
fi

# A license prompt on a CI step would hang the job to its timeout; --licenses answers all.
yes | "$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" --licenses > /dev/null

exec ./gradlew --no-daemon --build-cache "$@"
