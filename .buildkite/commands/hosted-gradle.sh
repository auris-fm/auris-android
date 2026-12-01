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

# MEMORY BUDGET FOR THE QUEUE (see robolectric-cache.test.sh §6): gradle.properties is tuned
# for laptops — 10 GB Gradle heap, 4 GB Kotlin heap, 8 workers — which is 14 GB of asks on an
# 8 GB linux-medium container. The daemon then dies mid-build (build #12's lint step, 7m51s).
# Sized here so laptops keep gradle.properties. Direct Gradle arguments (not GRADLE_OPTS, whose
# nested-quote splitting by the wrapper is unproven): Gradle 4g + 1g metaspace, Kotlin daemon
# 1.5g + 512m metaspace, 2 workers. Test-JVM forks: no maxHeapSize/maxParallelForks in any
# build script, so defaults apply — 512m per fork, 1 fork per test task — bounded by 2 workers
# to ~1 GB. Worst case ≈ 4 + 1.5 + 1 + metaspace ≈ 7 GB, under the 8 GB cap.
# Mirror init script (CI-only): the shared hosted egress IPs draw 429s from Maven Central;
# Google's mirror serves the same artifacts. See hosted-mirror-init.gradle.
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

exec ./gradlew --no-daemon --build-cache --max-workers=2 \
  --init-script "$SCRIPT_DIR/hosted-mirror-init.gradle" \
  '-Dorg.gradle.jvmargs=-Xmx4g -XX:MaxMetaspaceSize=1g -XX:+UseG1GC' \
  '-Pkotlin.daemon.jvmargs=-Xmx1500m -XX:MaxMetaspaceSize=512m' "$@"
