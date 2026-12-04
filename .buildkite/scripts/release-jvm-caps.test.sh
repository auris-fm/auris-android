#!/bin/bash
# Controls for the release lane's JVM caps.
#
# The failure this guards (build 126): :app:signReleaseBundle died with
# java.lang.OutOfMemoryError inside bundletool's FinalizeBundleTask on a 3 GB
# Gradle heap, because bundletool finalizes the AAB inside the daemon JVM and
# nothing checked that the chosen heap actually fits the agent.
#
# RED means "the lane would OOM again": a budget that oversubscribes the agent
# must FAIL here, in seconds, instead of ten minutes into signing. So each
# control below is a case that must be REJECTED, plus the accepted one.
set -u
DIR="$(cd "$(dirname "$0")/../.." && pwd)"
PASS=0; FAIL=0
check() {
  if [ "$2" = "$3" ]; then PASS=$((PASS+1)); echo "ok: $1";
  else FAIL=$((FAIL+1)); echo "FAIL: $1 (got '$3' want '$2')"; fi
}

WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT
cd "$WORK"

CAPS="$DIR/.buildkite/commands/auris-release-jvm-caps.sh"
[ -s "$CAPS" ] || { echo "FAIL: missing $CAPS"; exit 1; }

# The caps are arithmetic; drive the REAL function, not a copy of the formula.
# shellcheck source=/dev/null
. "$CAPS"

# 1. A budget that fits is accepted and written in the shape Gradle needs.
#    5 GB heap + 1 metaspace + 2 Kotlin + 3x0.25 workers + 2 headroom = 10.75 GB,
#    so budget it against a 12 GB agent.
AURIS_RELEASE_AGENT_RAM_GB=12 auris_append_release_jvm_caps
RET=$?
AURIS_RELEASE_AGENT_RAM_GB=12 auris_append_release_jvm_caps caps-ok.properties >/dev/null 2>&1
check "a fitting budget is accepted" 0 "$RET"
check "the daemon heap is written" "org.gradle.jvmargs=-Xmx5g" "$(grep -o '^org.gradle.jvmargs=-Xmx[0-9]*g' caps-ok.properties)"
check "the kotlin daemon cap is written" "kotlin.daemon.jvmargs=-Xmx2g" "$(grep -o '^kotlin.daemon.jvmargs=-Xmx[0-9]*g' caps-ok.properties)"
check "the worker cap is written" "org.gradle.workers.max=3" "$(grep '^org.gradle.workers.max=' caps-ok.properties)"

# 2. THE BUILD-126 SHAPE under an 8 GB agent: three daemon-sized terms and four
#    workers do not fit once headroom is counted, so the check must REJECT it.
check "an oversized budget is rejected on an 8 GB agent" 1 \
  "$(AURIS_RELEASE_AGENT_RAM_GB=8 AURIS_RELEASE_GRADLE_HEAP_GB=4 AURIS_RELEASE_GRADLE_METASPACE_GB=1 \
      AURIS_RELEASE_KOTLIN_HEAP_GB=2 AURIS_RELEASE_WORKERS=4 \
      auris_append_release_jvm_caps >/dev/null 2>&1; echo $?)"

# 3. A rejected budget must not have written a properties file at all: a
#    half-appended file would be a silently smaller heap.
[ -f caps-bad.properties ] && rm -f caps-bad.properties
AURIS_RELEASE_AGENT_RAM_GB=8 AURIS_RELEASE_GRADLE_HEAP_GB=4 AURIS_RELEASE_GRADLE_METASPACE_GB=1 \
  AURIS_RELEASE_KOTLIN_HEAP_GB=2 AURIS_RELEASE_WORKERS=4 \
  auris_append_release_jvm_caps caps-bad.properties >/dev/null 2>&1
check "a rejected budget writes no caps" "no" "$([ -f caps-bad.properties ] && echo yes || echo no)"

# 4. The failure says WHICH numbers did not fit (a bare "won't fit" is unusable).
OUT="$(AURIS_RELEASE_AGENT_RAM_GB=8 AURIS_RELEASE_GRADLE_HEAP_GB=4 AURIS_RELEASE_GRADLE_METASPACE_GB=1 \
  AURIS_RELEASE_KOTLIN_HEAP_GB=2 AURIS_RELEASE_WORKERS=4 \
  auris_append_release_jvm_caps 2>&1)"
case "$OUT" in
  *"need"*"GB but the agent has"*) check "the rejection names both numbers" yes yes ;;
  *) check "the rejection names both numbers" yes "no ($OUT)" ;;
esac

# 5. The release step must actually CALL the caps helper: a helper nobody calls
#    is the drift this suite exists to catch.
STEP="$DIR/.buildkite/commands/auris-release-aab.sh"
check "the release step applies the caps" yes "$(grep -q 'auris_append_release_jvm_caps' "$STEP" && echo yes || echo no)"
check "the release step no longer hard-codes -Xmx3g" no "$(grep -q '\-Xmx3g' "$STEP" && echo yes || echo no)"

echo "---"
echo "passed: $PASS  failed: $FAIL"
[ "$FAIL" -eq 0 ]
