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
# The controls must never modify the checkout's tracked gradle.properties: the
# caps step appends at runtime on a throwaway CI checkout, but a control that
# wrote here would push an appended block into the next commit. Hash before,
# assert after (and the no-default-path guard below keeps a stray bare call
# from writing anything at all).
TRACKED_GRADLE_HASH_BEFORE="$(git -C "$DIR" hash-object gradle.properties)"
cd "$WORK"

CAPS="$DIR/.buildkite/commands/auris-release-jvm-caps.sh"
[ -s "$CAPS" ] || { echo "FAIL: missing $CAPS"; exit 1; }

# The caps are arithmetic; drive the REAL function, not a copy of the formula.
# shellcheck source=/dev/null
. "$CAPS"

# 1. THE MINI'S OWN BUDGET: the release stays on an 8 GiB mini, and the defaults
#    must fit it EXACTLY, counting every cap the script sets (3 heap + 1
#    metaspace + 0.5 code cache + 1.5 Kotlin heap + 0.5 Kotlin metaspace +
#    2x0.25 workers + 1 headroom = 8.0 GiB). Units are GiB END TO END:
#    hw.memsize bytes / 1073741824 is GiB, and gradle -XmxNg is GiB too, so
#    the refusal check is need <= have with no conversion on either side.
# The RAM override is EXPLICIT even for the mini case: this control also runs
# on Linux CI, where hw.memsize does not exist and the unset path must refuse.
check "the shipped budget fits an 8 GiB mini" 0 \
  "$(AURIS_RELEASE_AGENT_RAM_GB=8 auris_append_release_jvm_caps caps-mini.properties >/dev/null 2>&1; echo $?)"
check "the daemon heap is the measured 3 GiB" "org.gradle.jvmargs=-Xmx3g" "$(grep -o '^org.gradle.jvmargs=-Xmx[0-9]*[mg]' caps-mini.properties)"
check "the kotlin daemon cap is written whole (JVM rejects 1.5g)" "kotlin.daemon.jvmargs=-Xmx1536m" "$(grep -o '^kotlin.daemon.jvmargs=-Xmx[0-9]*[mg]' caps-mini.properties)"
check "the worker cap is written" "org.gradle.workers.max=2" "$(grep '^org.gradle.workers.max=' caps-mini.properties)"

# 1a. THE DEFAULT TOTAL IS PINNED AT EXACTLY 8.00 GiB: a dropped term (code
#     cache or Kotlin metaspace) would still let an 8 GiB agent pass, so assert
#     the SUM itself, not just acceptance.
check "the shipped budget sums to exactly 8.00 GiB" "8.00" "$(auris_release_jvm_caps_need_gb)"
check "the code-cache flag comes from the budget variable" \
  "-XX:ReservedCodeCacheSize=512m" "$(grep -o '\-XX:ReservedCodeCacheSize=[^ ]*' caps-mini.properties)"
check "the kotlin metaspace flag comes from the budget variable" \
  "-XX:MaxMetaspaceSize=512m" "$(grep -o '^kotlin.daemon.jvmargs=.*' caps-mini.properties | grep -o '\-XX:MaxMetaspaceSize=[^ ]*')"

# EVERY written size flag must be whole: the JVM rejects fractional values
# ("Invalid maximum heap size: -Xmx1.5g"), so a gib_to_flag regression would
# break the Kotlin daemon at start -- the exact pressure this lane avoids.
# The pattern covers -Xmx too (no '=' there), or a fractional HEAP override
# would slip through while the metaspace flags stayed clean.
fractional_size_flags() { # file -> any written size flag that is not whole
    grep -oE -- '(-Xmx|MaxMetaspaceSize=|ReservedCodeCacheSize=)[^ ]*' "$1" \
        | LC_ALL=C grep -vE -- '^(-Xmx|MaxMetaspaceSize=|ReservedCodeCacheSize=)[0-9]+[mg]$' | tr '\n' ' '
}
check "every size flag is whole m or g" "" "$(fractional_size_flags caps-mini.properties)"

# RED for the widened pattern: the pre-fix code wrote the Gradle heap raw
# ("-Xmx${...}g"), which under a 2.5 override produced -Xmx2.5g -- the exact
# case the old '=' patterns could not see. Simulate that line and require the
# check to catch it.
printf 'org.gradle.jvmargs=-Xmx2.5g\n' > caps-broken-heap.properties
check "the widened check flags -Xmx2.5g" yes \
  "$([ -n "$(fractional_size_flags caps-broken-heap.properties)" ] && echo yes || echo no)"
check "the default total exceeds a 7 GiB agent" 1 \
  "$(AURIS_RELEASE_AGENT_RAM_GB=7 auris_append_release_jvm_caps caps-7.properties >/dev/null 2>&1; echo $?)"

# 1a1. NO SILENT DEFAULT TARGET and append failures propagate: a bare call
#      refuses (that is how an appended block once landed in the tracked
#      file), and an unwritable target fails instead of pretending success.
# RAM is stated explicitly so the only possible failure is the missing path:
# without the override, unknown RAM on Linux also exits 1 and this check would
# pass with the guard removed. Assert the guard's OWN message too.
BARE_OUT="$(AURIS_RELEASE_AGENT_RAM_GB=8 auris_append_release_jvm_caps 2>&1)"
check "a bare call refuses (no guessed checkout path)" 1 "$(echo "$BARE_OUT" >/dev/null; AURIS_RELEASE_AGENT_RAM_GB=8 auris_append_release_jvm_caps >/dev/null 2>&1; echo $?)"
check "the bare call says WHY (explicit path required)" yes \
  "$(case "$BARE_OUT" in *"needs an explicit properties path"*) echo yes ;; *) echo no ;; esac)"
mkdir -p ro-dir && chmod 555 ro-dir
check "an unwritable target fails" 1 \
  "$(AURIS_RELEASE_AGENT_RAM_GB=8 auris_append_release_jvm_caps ro-dir/caps.properties >/dev/null 2>&1; echo $?)"
chmod 755 ro-dir

# 1a2. UNKNOWN RAM is a failure, never a budget of zero: without sysctl and
#     without the override the function must refuse, not guess.
check "unknown RAM is refused" 1 \
  "$(unset AURIS_RELEASE_AGENT_RAM_GB; PATH=/nonexistent auris_append_release_jvm_caps caps-unknown.properties >/dev/null 2>&1; echo $?)"
check "a refused budget writes no caps (unknown RAM)" no \
  "$([ -f caps-unknown.properties ] && grep -q 'org.gradle.jvmargs' caps-unknown.properties && echo yes || echo no)"

# 1b. A larger agent also accepts it. And the unit ends line up: a 7 GiB
#     override (what a 7.9 GiB machine rounds DOWN to) must be REFUSED -- the
#     refusal check is strict on the GiB integer, never a rounded-up guess.
check "a fitting budget is accepted on a bigger agent" 0 \
  "$(AURIS_RELEASE_AGENT_RAM_GB=12 auris_append_release_jvm_caps caps-ok.properties >/dev/null 2>&1; echo $?)"

# 2. An HONESTLY OVERSIZED budget on the 8 GiB mini must be REJECTED: counting
#    every cap, raising the daemon heap to 5 GiB tips the sum to 9.0 GiB -- more
#    than the machine has, whatever ci-mon's co-tenants are doing. And the
#    round-down direction is pinned: a 7 GiB agent refuses the SHIPPED budget
#    (8.0 GiB need > 7 GiB have) instead of being silently rounded up to fit.
check "a budget over the mini's RAM is rejected" 1 \
  "$(AURIS_RELEASE_AGENT_RAM_GB=8 AURIS_RELEASE_GRADLE_HEAP_GB=5 \
      auris_append_release_jvm_caps caps-reject.properties >/dev/null 2>&1; echo $?)"
check "a 7 GiB agent refuses the shipped budget (no round-up)" 1 \
  "$(AURIS_RELEASE_AGENT_RAM_GB=7 auris_append_release_jvm_caps caps-7.properties >/dev/null 2>&1; echo $?)"

# 3. A rejected budget must not have written a properties file at all: a
#    half-appended file would be a silently smaller heap.
[ -f caps-bad.properties ] && rm -f caps-bad.properties
AURIS_RELEASE_AGENT_RAM_GB=8 AURIS_RELEASE_GRADLE_HEAP_GB=5 \
  auris_append_release_jvm_caps caps-bad.properties >/dev/null 2>&1
check "a rejected budget writes no caps" "no" "$([ -f caps-bad.properties ] && echo yes || echo no)"

# 4. The failure says WHICH numbers did not fit (a bare "won't fit" is unusable).
OUT="$(AURIS_RELEASE_AGENT_RAM_GB=8 AURIS_RELEASE_GRADLE_HEAP_GB=5 \
  auris_append_release_jvm_caps caps-reject.properties 2>&1)"
case "$OUT" in
  *"need"*"GiB but the agent has"*) check "the rejection names both numbers" yes yes ;;
  *) check "the rejection names both numbers" yes "no ($OUT)" ;;
esac

# 5. The release step must actually CALL the caps helper: a helper nobody calls
#    is the drift this suite exists to catch.
STEP="$DIR/.buildkite/commands/auris-release-aab.sh"
check "the release step applies the caps" yes "$(grep -q 'auris_append_release_jvm_caps' "$STEP" && echo yes || echo no)"
check "the release step no longer hard-codes -Xmx3g" no "$(grep -q '\-Xmx3g' "$STEP" && echo yes || echo no)"

# The checkout's tracked gradle.properties must be exactly as it was.
check "the tracked gradle.properties is untouched" yes \
  "$([ "$(git -C "$DIR" hash-object gradle.properties)" = "$TRACKED_GRADLE_HASH_BEFORE" ] && echo yes || echo no)"

echo "---"
echo "passed: $PASS  failed: $FAIL"
[ "$FAIL" -eq 0 ]
