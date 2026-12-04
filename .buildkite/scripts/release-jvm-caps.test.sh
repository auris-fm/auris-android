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

# 1. THE MINI'S OWN BUDGET: the release stays on an 8 GB mini, and the defaults
#    must fit it EXACTLY, counting every cap the script sets (3 heap + 1
#    metaspace + 0.5 code cache + 1.5 Kotlin heap + 0.5 Kotlin metaspace +
#    2x0.25 workers + 1 headroom = 8.0 GB). Nothing to override: the lane as
#    shipped runs there.
check "the shipped budget fits an 8 GB mini" 0 "$(auris_append_release_jvm_caps caps-mini.properties >/dev/null 2>&1; echo $?)"
check "the daemon heap is the measured 3 GB" "org.gradle.jvmargs=-Xmx3g" "$(grep -o '^org.gradle.jvmargs=-Xmx[0-9]*g' caps-mini.properties)"
check "the kotlin daemon cap is written" "kotlin.daemon.jvmargs=-Xmx1.5g" "$(grep -o '^kotlin.daemon.jvmargs=-Xmx[0-9.]*g' caps-mini.properties)"
check "the worker cap is written" "org.gradle.workers.max=2" "$(grep '^org.gradle.workers.max=' caps-mini.properties)"

# 1a. UNKNOWN RAM is a failure, never a budget of zero: without sysctl and
#     without the override the function must refuse, not guess.
check "unknown RAM is refused" 1 \
  "$(unset AURIS_RELEASE_AGENT_RAM_GB; PATH=/nonexistent auris_append_release_jvm_caps caps-unknown.properties >/dev/null 2>&1; echo $?)"
check "a refused budget writes no caps (unknown RAM)" no \
  "$([ -f caps-unknown.properties ] && grep -q 'org.gradle.jvmargs' caps-unknown.properties && echo yes || echo no)"

# 1b. A larger agent also accepts it.
check "a fitting budget is accepted on a bigger agent" 0 \
  "$(AURIS_RELEASE_AGENT_RAM_GB=12 auris_append_release_jvm_caps caps-ok.properties >/dev/null 2>&1; echo $?)"

# 2. An HONESTLY OVERSIZED budget on the 8 GB mini must be REJECTED: counting
#    every cap, raising the daemon heap to 5 GB tips the sum to 9.0 GB -- more
#    than the machine has, whatever ci-mon's co-tenants are doing.
check "a budget over the mini's RAM is rejected" 1 \
  "$(AURIS_RELEASE_AGENT_RAM_GB=8 AURIS_RELEASE_GRADLE_HEAP_GB=5 \
      auris_append_release_jvm_caps >/dev/null 2>&1; echo $?)"

# 3. A rejected budget must not have written a properties file at all: a
#    half-appended file would be a silently smaller heap.
[ -f caps-bad.properties ] && rm -f caps-bad.properties
AURIS_RELEASE_AGENT_RAM_GB=8 AURIS_RELEASE_GRADLE_HEAP_GB=5 \
  auris_append_release_jvm_caps caps-bad.properties >/dev/null 2>&1
check "a rejected budget writes no caps" "no" "$([ -f caps-bad.properties ] && echo yes || echo no)"

# 4. The failure says WHICH numbers did not fit (a bare "won't fit" is unusable).
OUT="$(AURIS_RELEASE_AGENT_RAM_GB=8 AURIS_RELEASE_GRADLE_HEAP_GB=5 \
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
