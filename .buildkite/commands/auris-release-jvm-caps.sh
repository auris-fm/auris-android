#!/bin/bash
# The release lane's JVM caps, as a function so a control can drive the real
# computation instead of grepping the release step for numbers.
#
# WHY THIS EXISTS: on build 126 the release died with
#   java.lang.OutOfMemoryError: Java heap space
# inside bundletool's FinalizeBundleTask during :app:signReleaseBundle, with the
# lane capped at -Xmx3g. bundletool runs INSIDE the Gradle daemon JVM (the AAB
# is finalized in-process by com.android.tools.build:bundletool), so only the
# daemon's heap matters.
#
# WHAT IS MEASURED, NOT GUESSED: a full :app:bundleRelease on this machine under
# the lane's own 3 GB caps COMPLETES (5m25s, :app:signReleaseBundle included),
# so 3 GB of daemon heap is ENOUGH for this bundle. Build 126's OOM was
# headroom, not a broken task: the same build on the shared mini, with the
# Kotlin daemon (1.5 GB), four workers and whatever else the agent was running,
# had no room left for a GC already near its ceiling. The lane cannot control
# its co-tenants, so it does the two things it can: it runs alone-capable
# (--no-daemon: one single-use daemon, no resident one) and it BUDGETS the whole
# release against the agent's actual RAM, refusing in seconds when the terms do
# not fit:
#   daemon heap + metaspace + Kotlin daemon + workers + reserved headroom
# The defaults below are sized for the 8 GB mini the release stays on, at the
# measured 3 GB heap: 3 + 1 + 1.5 + 2x0.25 + 2 headroom = exactly 8 GB. Any
# change that pushes the sum past the agent fails HERE, not ten minutes into
# signing.
#
# Contract: pure arithmetic over sizes, no network, no Gradle. Prints every
# number it uses, so a failure names the term that did not fit.

# Headroom kept free on the agent (GB) for the OS, caches and whatever else the
# mini runs concurrently. build 126 was the evidence that 0 is not enough
# headroom on a shared agent.
AURIS_RELEASE_AGENT_FREE_GB="${AURIS_RELEASE_AGENT_FREE_GB:-2}"

# Sizes in GB, sized for the 8 GB mini at the MEASURED 3 GB heap (see above):
#   3 heap + 1 metaspace + 1.5 Kotlin + 2x0.25 workers + 2 headroom = 8.0 GB.
# Daemon heap is the FinalizeBundleTask ceiling; the JVM also needs metaspace +
# reserved code cache on top of -Xmx, which count against RAM too. Two workers,
# not four: build 126 ran four, and the workers are the term the budget can
# give back cheapest.
AURIS_RELEASE_GRADLE_HEAP_GB="${AURIS_RELEASE_GRADLE_HEAP_GB:-3}"
AURIS_RELEASE_GRADLE_METASPACE_GB="${AURIS_RELEASE_GRADLE_METASPACE_GB:-1}"
AURIS_RELEASE_KOTLIN_HEAP_GB="${AURIS_RELEASE_KOTLIN_HEAP_GB:-1.5}"
AURIS_RELEASE_WORKERS="${AURIS_RELEASE_WORKERS:-2}"

# Per-worker allowance on top of the daemons (GB): a worker is a separate JVM or
# a slice of the daemon; a 250 MB slice keeps the sum exact rather than
# hand-waved.
AURIS_RELEASE_PER_WORKER_GB="0.25"

auris_release_agent_ram_gb() {
    # An explicit override lets a control budget against a smaller agent than
    # the one running the control, and lets the CI lane state the agent it
    # measured instead of trusting an unset variable to mean "this machine".
    if [ -n "${AURIS_RELEASE_AGENT_RAM_GB:-}" ]; then
        echo "$AURIS_RELEASE_AGENT_RAM_GB"
        return
    fi
    local bytes
    bytes="$(sysctl -n hw.memsize 2>/dev/null || echo 0)"
    if [ "${bytes:-0}" -le 0 ]; then
        echo 0
        return
    fi
    # Integer GB, rounded UP so a 7.5 GB agent is budgeted as 8.
    echo $(( (bytes + 1073741823) / 1073741824 ))
}

# Echo the total RAM the caps would need; return 1 when they exceed the agent.
auris_release_jvm_caps_need_gb() {
    awk -v h="$AURIS_RELEASE_GRADLE_HEAP_GB" -v m="$AURIS_RELEASE_GRADLE_METASPACE_GB" \
        -v k="$AURIS_RELEASE_KOTLIN_HEAP_GB" -v w="$AURIS_RELEASE_WORKERS" \
        -v p="$AURIS_RELEASE_PER_WORKER_GB" -v f="$AURIS_RELEASE_AGENT_FREE_GB" '
        BEGIN { need = h + m + k + (w * p) + f; printf "%.2f\n", need }'
}

# Append the caps to a properties file and print what was chosen and why.
auris_append_release_jvm_caps() {
    local props_file="${1:-gradle.properties}"
    local agent_gb need_gb
    agent_gb="$(auris_release_agent_ram_gb)"
    need_gb="$(auris_release_jvm_caps_need_gb)"

    echo "--- release JVM caps (GB): daemon heap ${AURIS_RELEASE_GRADLE_HEAP_GB}, metaspace ${AURIS_RELEASE_GRADLE_METASPACE_GB}, kotlin ${AURIS_RELEASE_KOTLIN_HEAP_GB}, workers ${AURIS_RELEASE_WORKERS} x ${AURIS_RELEASE_PER_WORKER_GB}, agent headroom ${AURIS_RELEASE_AGENT_FREE_GB} => ${need_gb} GB"
    echo "--- agent RAM: ${agent_gb} GB"

    if awk -v need="$need_gb" -v have="$agent_gb" 'BEGIN { exit !(need > have) }'; then
        echo "--- FAIL: the release caps need ${need_gb} GB but the agent has ${agent_gb} GB; the signing step would be the first thing to OOM" >&2
        return 1
    fi

    printf '\norg.gradle.jvmargs=-Xmx%sg -XX:MaxMetaspaceSize=%sg -XX:+UseG1GC -XX:MaxGCPauseMillis=200 -XX:ReservedCodeCacheSize=512m\nkotlin.daemon.jvmargs=-Xmx%sg -XX:MaxMetaspaceSize=512m\norg.gradle.workers.max=%s\n' \
        "$AURIS_RELEASE_GRADLE_HEAP_GB" "$AURIS_RELEASE_GRADLE_METASPACE_GB" \
        "$AURIS_RELEASE_KOTLIN_HEAP_GB" "$AURIS_RELEASE_WORKERS" >> "$props_file"
    return 0
}
