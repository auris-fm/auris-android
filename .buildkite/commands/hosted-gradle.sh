#!/bin/bash
# Run a Gradle command for the PR-test pipeline (see pipeline.hosted.yml for the queue).
#
# The environment comes from the agent (hosted: the pinned android-sdk image's env; mini:
# the environment hook's ANDROID_HOME/JAVA_HOME/GRADLE_USER_HOME/proxy). Nothing is
# installed per job: a per-job commandline-tools install died on images without unzip,
# and downloading the SDK on every step cost minutes per job for nothing.
#
# The platforms and build-tools are NOT pinned here: the environment carries the API the
# build declares (compileSdk 37 is installed on the mini), and AGP installs a higher level
# on first use where licenses are accepted. Pinning here would create a second copy of the
# SDK version to keep in sync.
#
# The Robolectric android-all jar is fetched by the shared seed script (see the pipeline's
# voice step), matching what the Actions job this pipeline replaced did.
set -euo pipefail

[ -n "${ANDROID_HOME:-}" ] || {
  echo "FAIL: ANDROID_HOME is not set (the agent environment hook must set it;" >&2
  echo "FAIL: on the mini it is /opt/homebrew/share/android-commandlinetools)" >&2
  exit 1
}
[ -x "$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" ] || {
  echo "FAIL: no sdkmanager under ANDROID_HOME=$ANDROID_HOME —" >&2
  echo "FAIL: the SDK install is incomplete or was replaced" >&2
  exit 1
}

# MEMORY BUDGET FOR THE QUEUE (see robolectric-cache.test.sh §6): gradle.properties is tuned
# for laptops — 10 GB Gradle heap, 4 GB Kotlin heap, 8 workers — which is 14 GB of asks on
# the 8 GB CI queues (linux-la, or the hosted linux-medium container):
# asking for more gets the daemon OOM-killed mid-build (build #12's lint step, 7m51s).
# Sized here so laptops keep gradle.properties. Direct Gradle arguments (not GRADLE_OPTS, whose
# nested-quote splitting by the wrapper is unproven): Gradle 4g + 1g metaspace, Kotlin daemon
# 1.5g + 512m metaspace, 2 workers. Test-JVM forks: no maxHeapSize/maxParallelForks in any
# build script, so defaults apply — 512m per fork, 1 fork per test task — bounded by 2 workers
# to ~1 GB. Worst case ≈ 4 + 1.5 + 1 + metaspace ≈ 7 GB, under the 8 GB cap.
# Mirror init script (CI-only): the shared hosted egress IPs draw 429s from Maven Central;
# Google's mirror serves the same artifacts. See hosted-mirror-init.gradle.
# The second init script forces test tasks to execute: a reused checkout plus --build-cache can
# otherwise satisfy a step with the previous run's JUnit XML, which is the evidence the steps judge.
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

# Daemon and Kotlin-daemon sizing is overridable per agent: command-line -D beats every
# gradle.properties, and la-ci's 8 GB budget ("≈ 7 GB" worst case above) does not fit a
# smaller VM. Overrides come from the step's plugin environment; unset means the la-ci
# defaults below, so la-ci's behaviour is byte-identical. EXTRA_GRADLE_PROPS also
# overrides: space-separated extra -P/-D flags, deliberately unquoted so the shell
# splits them into separate arguments.
GRADLE_DAEMON_JVMARGS="${GRADLE_DAEMON_JVMARGS:--Xmx4g -XX:MaxMetaspaceSize=1g -XX:+UseG1GC}"
KOTLIN_DAEMON_JVMARGS="${KOTLIN_DAEMON_JVMARGS:--Xmx1500m -XX:MaxMetaspaceSize=512m}"
EXTRA_GRADLE_PROPS="${EXTRA_GRADLE_PROPS:-}"
# Worker count overridable per invocation: the canary's test phase runs with 1 (two
# parallel test executors were the 840 trough), the compile phase keeps 2. Default 2
# keeps la-ci byte-identical.
GRADLE_MAX_WORKERS="${GRADLE_MAX_WORKERS:-2}"
exec ./gradlew --no-daemon --build-cache --max-workers="$GRADLE_MAX_WORKERS" \
  --init-script "$SCRIPT_DIR/hosted-mirror-init.gradle" \
  --init-script "$SCRIPT_DIR/hosted-tests-always-run-init.gradle" \
  "-Dorg.gradle.jvmargs=$GRADLE_DAEMON_JVMARGS" \
  "-Pkotlin.daemon.jvmargs=$KOTLIN_DAEMON_JVMARGS" $EXTRA_GRADLE_PROPS "$@"
