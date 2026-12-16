#!/usr/bin/env bash
# The voice-suite step (see pipeline.hosted.yml). The seed-and-suite sequence lives here,
# under bash, instead of inline in the YAML: inline step commands must survive whatever
# shell the runner hands them (the hosted docker plugin used /bin/sh dash — no pipefail).
set -euo pipefail

# The seed fetches its jars from Maven Central directly; on the shared hosted
# egress that is the rate-limited endpoint (#19-#21), so point it at the same
# Google mirror the init script gives Gradle. Laptops keep the script default.
# ROBOLECTRIC MUST LOOK WHERE THE SEED WROTE. The container runs as the agent's uid with no home,
# so HOME=/tmp/home, and the seed puts the jars at $ROBOLECTRIC_M2_DIR (/m2/repository, the mounted
# cache). Robolectric does not read that variable: it resolves $HOME/.m2/repository. Two different
# directories, so the seeded jars were never found, and the resolver silently fell back to a Maven
# fetch that linux-la's egress blocks -- BK 577, where every Robolectric class failed at classMethod
# while the compile step passed.
#
# Link rather than set a property: robolectric.offline=true reads only the flat dependency.dir, not
# a Maven-layout store, so it would fail every class a different way. This keeps the seed's layout.
if [ -n "${ROBOLECTRIC_M2_DIR:-}" ]; then
  mkdir -p "$(dirname "$HOME/.m2")"
  [ -e "$HOME/.m2" ] || ln -s "$(dirname "$ROBOLECTRIC_M2_DIR")" "$HOME/.m2"
fi
export ROBOLECTRIC_MAVEN_REPO="https://maven-central.storage-download.googleapis.com/maven2"
bash .github/scripts/robolectric-seed.sh

echo "--- robolectric resolution ---"
echo "user.home=$HOME"
echo "seed cache=${ROBOLECTRIC_M2_DIR:-$HOME/.m2/repository}"
ls -1 "$HOME/.m2/repository/org/robolectric" 2>/dev/null | head -10 || echo "(no robolectric dir under \$HOME/.m2)"

# Preserve the suite's failure status, but print the resolver evidence FIRST:
# under set -e the failing pipeline would exit the script before the grep/find
# blocks, and a red build without its evidence teaches nothing (#19 vs #21 took
# round-trips to tell apart for exactly this reason).
set +e
# Marks the start of this step's Gradle run: only test reports newer than this count as
# evidence (a persistent checkout keeps the last run's XML).
TESTS_RAN_SENTINEL="$(mktemp)"
trap 'rm -f "$TESTS_RAN_SENTINEL"' EXIT
bash .buildkite/commands/hosted-gradle.sh :modules:services:voice:testDebugUnitTest --info 2>&1 | tee voice-test-output.log
suite_rc=$?
set -e

echo "--- android-all files present under the local Maven repository ---"
find "$HOME/.m2/repository/org/robolectric" -name 'android-all*.jar' 2>/dev/null || true
echo "--- resolver lines from the test log ---"
grep -iE "android-all|robolectric.*\.m2" voice-test-output.log | head -20 || true

# The evidence is the JUnit XML, not BUILD SUCCESSFUL: this step exists to run the voice suite, and
# a green run that executed none of it is the failure mode it must not have.
bash .buildkite/commands/assert-tests-ran.sh . "the voice unit tests" /modules/services/voice \
  --not-before "$TESTS_RAN_SENTINEL" \
  || suite_rc=1

exit "$suite_rc"
