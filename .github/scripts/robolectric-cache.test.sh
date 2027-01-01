#!/bin/bash
# Controls for the Robolectric android-all seed coverage:
# EVERY job that runs the voice suite -- Buildkite pipeline, which since PR 155 is the
# only runner -- seeds before the suite, so no copy of the suite runs unseeded and a
# Maven outage fails it.
#
# The PR-test pipeline runs in Docker on la-ci (.buildkite/pipeline.hosted.yml, queue
# linux-la). The agent's persistent gradle-home and ~/.m2 ARE the cross-run
# cache; what there is NO persistent store for is the android-all jar specifically --
# it is not in gradle-home, so the equivalent of "the cache is in place" is "the seed
# script runs before the suite, every time".
#
# The seed step's behaviour (including its jar-present step output) is controlled by
# robolectric-seed.test.sh;
# this file owns the COVERAGE. The Actions-era key/path controls are gone (PR 159 deleted
# the Actions voice runner); re-introducing one fails the guard near the top.
set -u
DIR="$(cd "$(dirname "$0")/../.." && pwd)"
# Every Actions workflow with a job that runs the voice suite, found from disk: naming one
# file here is how the release workflow's copy went uncached in the first place.
WFS="$(grep -rl ':modules:services:voice:testDebugUnitTest' "$DIR/.github/workflows" | sort)"
# And every Buildkite pipeline that does.
# The suite can live inline in the YAML or in a step script it calls (hosted-voice-tests.sh):
# a pipeline that only calls the script still carries the voice gate.
BK="$(grep -rlE ':modules:services:voice:testDebugUnitTest|hosted-voice-tests\.sh' "$DIR/.buildkite" --include='*.yml' --include='*.yaml' | sort)"
if [ -z "$BK" ]; then echo "FAIL: nothing runs the voice suite on Buildkite"; exit 1; fi
# Since PR 155 the PR checks run on Buildkite hosted; the release workflow must NOT
# re-run the voice suite on Actions -- that would be a duplicate of what the hosted
# pipeline already runs on the same commit (main push included).
if [ -n "$WFS" ]; then
  echo "FAIL: Actions workflows still run the voice suite; it moved to Buildkite hosted:"
  printf '  %s\n' $WFS
  exit 1
fi
PASS=0; FAIL=0
check() {
  if [ "$2" = "$3" ]; then PASS=$((PASS+1)); echo "ok: $1";
  else FAIL=$((FAIL+1)); echo "FAIL: $1 (exit $3 want $2)"; fi
}

command -v ruby >/dev/null 2>&1 || { echo "FAIL: ruby required"; exit 1; }

# ---- REPOSITORY-WIDE: the build must not redirect the Maven local repository ----

# The hosted seed installs jars into the default ~/.m2 location; a repo-level
# maven.repo.local redirect (here or in the voice module) would move Robolectric's
# repository and every coverage claim above would miss it.
if grep -rn "maven.repo.local" "$DIR/gradle.properties" "$DIR/modules/services/voice/build.gradle.kts" 2>/dev/null | grep -q .; then
  FAIL=$((FAIL+1)); echo "FAIL: the build redirects maven.repo.local"
else
  PASS=$((PASS+1)); echo "ok: the build does not redirect maven.repo.local"
fi

# ---- BUILDKITE PIPELINE: hosted equivalents of the same claims ----

# 4. THE SEED RUNS BEFORE THE SUITE IN EVERY BUILDKITE VOICE STEP, and the plain-JUnit step
#    carries no seed at all. Ephemeral hosted agents have no cross-run cache, so the seed
#    before the suite IS the cache claim there; a step that reorders (suite first) would
#    turn a Maven outage into a red suite instead of a red seed.
cat > /tmp/rc-bk.rb <<'BK'
  pipe = YAML.load_file(ARGV[0], aliases: true)
  steps = pipe.is_a?(Hash) && pipe["steps"] ? pipe["steps"] : pipe
  voices = []
  plains = []
  steps.each do |s|
    cmd = s.is_a?(Hash) ? s["command"].to_s : s.to_s
    label = s.is_a?(Hash) ? (s["label"] || "?").to_s : "?"
    if cmd.include?(":modules:services:voice:testDebugUnitTest") || cmd.include?("hosted-voice-tests.sh")
      voices << label
      # The seed runs before the suite — inline (task string in the command) or via the step
      # script, which must both seed and run the suite (checked in the script itself below).
      unless cmd.include?("hosted-voice-tests.sh")
        abort "#{label}: no robolectric-seed.sh before the suite" unless cmd.include?("robolectric-seed.sh") && cmd.index("robolectric-seed.sh") < cmd.index(":modules:services:voice:testDebugUnitTest")
        abort "#{label}: fetches android-all outside the seed script" if cmd.include?("repo1.maven.org")
      end
    elsif cmd.include?(":modules:services:repositories:testDebugUnitTest")
      plains << label
      abort "#{label}: plain-JUnit step must not seed or fetch android-all" if cmd.include?("robolectric-seed.sh") || cmd.include?("android-all") || cmd.include?("repo1.maven.org")
    end
  end
  abort "no Buildkite step runs the voice suite" if voices.empty?
  puts "Buildkite: #{voices.size} voice step(s) seed before running, #{plains.size} plain-JUnit step(s) carry no seed"

  # 4b. NO INLINE SHELL IN ANY STEP COMMAND. The docker plugin runs step commands with
  #     /bin/sh -e -c, which is dash on Debian/Ubuntu: bash-only syntax (pipefail, set -o,
  #     pipes) either dies at once or behaves differently. Every command is a single call
  #     of a script under .buildkite/commands/, which carries its own bash shebang.
  steps.each do |s|
    cmd = s.is_a?(Hash) ? s["command"].to_s : s.to_s
    label = s.is_a?(Hash) ? (s["label"] || "?").to_s : "?"
    abort "#{label}: inline shell (pipe/set -o/newline) — move it into a .buildkite/commands/*.sh" if cmd.match?(/pipefail|set -o|\||&&|;|\n/)
    abort "#{label}: command is not a single .buildkite/commands/*.sh call: #{cmd[0,60]}" unless cmd.match?(%r{\A\.buildkite/commands/[A-Za-z0-9._-]+\.sh( |\z)})
  end
  puts "Buildkite: every step command is a single .buildkite/commands/*.sh call"
BK
for pipe in $BK; do
  ruby -ryaml /tmp/rc-bk.rb "$pipe" > /tmp/rc-bk.out 2>&1
  rc=$?
  check "every Buildkite voice step seeds before the suite; plain-JUnit steps carry none ($(basename "$pipe"))" 0 $rc
  sed 's/^/    /' /tmp/rc-bk.out
done

# 4c. EVERY HOSTED STEP CARRIES A TIMEOUT, and the repo ships no buildkite hooks. Both were
#     controls of the removed merge-queue routing suite: an unbounded step holds an agent slot
#     forever and queues everything behind it (BK 413 lint ran 5h, BK 448 voice tests 10h), and
#     a repo hook under .buildkite/hooks/ makes a hook-disabled agent (the release agent, which
#     holds the signing keys) refuse the job before its first line runs.
python3 - "$DIR/.buildkite/pipeline.hosted.yml" <<'PY'
import sys, re
lines = open(sys.argv[1]).read().splitlines()
missing, in_step, label, has_timeout = [], False, None, False
def close():
    if in_step and label and not has_timeout:
        missing.append(label)
for line in lines:
    if re.match(r"^  - label: ", line):
        close()
        in_step, label, has_timeout = True, line.split("label:", 1)[1].strip().strip('"'), False
    elif in_step and re.match(r"^    timeout_in_minutes: [0-9]+$", line):
        has_timeout = True
close()
sys.exit("steps without timeout_in_minutes: " + ", ".join(missing) if missing else 0)
PY
rc=$?
if [ "$rc" = 0 ]; then PASS=$((PASS+1)); echo "ok: every hosted step has a timeout_in_minutes"; else FAIL=$((FAIL+1)); echo "FAIL: every hosted step has a timeout_in_minutes"; fi
REPO_HOOKS=$(ls "$DIR/.buildkite/hooks" 2>/dev/null || true)
if [ -z "$REPO_HOOKS" ]; then
  PASS=$((PASS+1)); echo "ok: the repo ships no buildkite hooks"
else
  FAIL=$((FAIL+1)); echo "FAIL: the repo ships buildkite hooks: $REPO_HOOKS"
fi

# 5. NO BUILDKITE STEP REDIRECTS MAVEN.LOCAL, and the gradle setup helper does not fetch
#    anything: the SDK comes from the environment (the hook's ANDROID_HOME; historically
#    the pinned hosted image), not a per-job download. A per-job SDK download once made
#    every step die before Gradle ran — the toolchain must be whole where the job runs.
if grep -rn "maven.repo.local" $BK "$DIR/.buildkite/commands/hosted-gradle.sh" 2>/dev/null | grep -q .; then
  FAIL=$((FAIL+1)); echo "FAIL: the Buildkite pipeline redirects maven.repo.local"
else
  PASS=$((PASS+1)); echo "ok: the Buildkite pipeline does not redirect maven.repo.local"
fi
if grep -E "curl|wget" "$DIR/.buildkite/commands/hosted-gradle.sh" | grep -q .; then
  FAIL=$((FAIL+1)); echo "FAIL: hosted-gradle.sh downloads anything (the image carries the SDK)"
else
  PASS=$((PASS+1)); echo "ok: hosted-gradle.sh downloads nothing"
fi
# The derived image is built on each host that runs the job and never pushed, so it has no
# registry digest. Its tag is derived from its inputs: the first 12 hex of the sha256 of
# docker/android-sdk.Dockerfile (the FROM is digest-pinned), so the same commit names the
# same tag on every host and a stale image cannot match. The PR-test pipeline must name
# exactly that tag; any other pipeline must still pin a sha256.
DERIVED_TAG="auris-android-sdk:$(shasum -a 256 "$DIR/docker/android-sdk.Dockerfile" | cut -c1-12)"
for pipe in $BK; do
  # The pipelines run container images where they run containers at all; every image must
  # be pinned by sha256 — a repo digest for pushed images — never a floating tag, except
  # pipeline.hosted.yml's derived local build, which must carry exactly $DERIVED_TAG.
  if grep -E 'image:' "$pipe" | grep -q .; then
    if grep -E 'image:.*"sha256:[0-9a-f]{64}"|image:.*@sha256:[0-9a-f]{64}' "$pipe" | grep -q . \
      || { [ "$(basename "$pipe")" = pipeline.hosted.yml ] && grep -qE "image: \"$DERIVED_TAG\"" "$pipe"; }; then
      PASS=$((PASS+1)); echo "ok: $(basename "$pipe") pins its image (sha256, or the derived local tag)"
    else
      FAIL=$((FAIL+1)); echo "FAIL: $(basename "$pipe") uses a floating image tag"
    fi
    # RESOLVED, not literal: the plugin block is a YAML anchor on the first step, so only one
    # `image:` line exists in the file while all five steps run that image. Grepping lines would
    # pass an unpinned image hidden behind an alias.
    if ruby -ryaml -e '
         d = YAML.load_file(ARGV[0], aliases: true)
         imgs = (d["steps"] || []).flat_map { |s| (s["plugins"] || []).flat_map { |p| p.is_a?(Hash) ? p.values.map { |v| v.is_a?(Hash) ? v["image"] : nil } : [] } }.compact
         ok_pin = ->(i) { i.match?(/\Asha256:[0-9a-f]{64}\z/) || i.match?(/@sha256:[0-9a-f]{64}\z/) }
         ok_derived = ARGV[1] == "pipeline.hosted.yml" ? ->(i) { i == ARGV[2] } : ->(_) { false }
         bad = imgs.reject { |i| ok_pin.(i) || ok_derived.(i) }
         abort(bad.join(",")) unless bad.empty?
       ' "$pipe" "$(basename "$pipe")" "$DERIVED_TAG" >/dev/null 2>&1; then
      PASS=$((PASS+1)); echo "ok: $(basename "$pipe") has no unpinned image (resolved through aliases)"
    else
      FAIL=$((FAIL+1)); echo "FAIL: $(basename "$pipe") has an unpinned image"
    fi
  else
    PASS=$((PASS+1)); echo "ok: $(basename "$pipe") declares no container image (native execution)"
  fi
done

# 5b. THE PIPELINE NAMES ITS MACHINE DEPENDENCIES, AND RUNS WHERE IT SAYS. On la-ci the
#     environment comes from the container image, not the repo or an agent hook; the
#     pipeline header must say what the image is (digest-pinned — a floating tag moves the
#     CI environment under us), that ANDROID_HOME is passed per container (the docker
#     plugin does not inherit the pipeline env block; hosted-gradle.sh's set -u would
#     abort without it), and where the persistent caches mount. Every step must declare
#     the docker plugin: a step left native would run on whatever the bare agent has.
HG="$DIR/.buildkite/commands/hosted-gradle.sh"
# The first is prose (comment-anchored); the rest are the YAML itself, so their presence
# is checked literally — a comment that merely mentions them is not what runs.
# The derived image is built on each host that runs the job and never pushed; the header
# must say so, and name the tag the steps use.
for need in "$DERIVED_TAG" 'never pushed'; do
  if grep -qE "^#[[:space:]]+.*$need" "$DIR/.buildkite/pipeline.hosted.yml"; then
    PASS=$((PASS+1)); echo "ok: the pipeline header names $need"
  else
    FAIL=$((FAIL+1)); echo "FAIL: the pipeline header does not name $need"
  fi
done
for need in 'ANDROID_HOME=/opt/android-sdk-linux' '$${GRADLE_CACHE_HOST_PATH:-/home/buildkite/.gradle-cache-$${BUILDKITE_AGENT_NAME}}:/gradle-home' 'expand-volume-vars: true' '$${M2_CACHE_HOST_PATH:-/home/buildkite/.m2-cache}:/m2'; do
  if grep -qF "$need" "$DIR/.buildkite/pipeline.hosted.yml"; then
    PASS=$((PASS+1)); echo "ok: the pipeline header names $need"
  else
    FAIL=$((FAIL+1)); echo "FAIL: the pipeline header does not name $need"
  fi
done
# Counted from RESOLVED YAML: with the plugin block as an anchor, only one step carries a literal
# `- docker#` line while every step actually runs in the container.
read -r steps_total steps_docker <<< "$(ruby -ryaml -e '
  d = YAML.load_file(ARGV[0], aliases: true)
  steps = (d["steps"] || [])
  docker = steps.count { |s| (s["plugins"] || []).any? { |p| p.is_a?(Hash) && p.keys.any? { |k| k.start_with?("docker#") } } }
  puts "#{steps.size} #{docker}"
' "$DIR/.buildkite/pipeline.hosted.yml")"
if [ "${steps_total:-0}" -gt 0 ] && [ "$steps_total" = "$steps_docker" ]; then
  PASS=$((PASS+1)); echo "ok: every step ($steps_total) declares the docker plugin"
else
  FAIL=$((FAIL+1)); echo "FAIL: ${steps_docker:-0} of ${steps_total:-0} steps declare the docker plugin (a native step runs on the bare agent)"
fi
# As the agent's user, not root: the checkout outlives the job on a persistent agent, and
# root-owned build outputs make the next checkout's `git clean` exit 128 (BK 535).
docker_blocks="$(grep -c '^      - docker#' "$DIR/.buildkite/pipeline.hosted.yml")"
uid_lines="$(grep -c '^          propagate-uid-gid: true' "$DIR/.buildkite/pipeline.hosted.yml")"
if [ "$docker_blocks" -gt 0 ] && [ "$docker_blocks" = "$uid_lines" ]; then
  PASS=$((PASS+1)); echo "ok: every container runs as the agent's user (propagate-uid-gid)"
else
  FAIL=$((FAIL+1)); echo "FAIL: $uid_lines of $docker_blocks containers propagate uid/gid (root-owned outputs break git clean)"
fi
# And with a real uid comes no home directory: caches must mount at user-neutral paths with
# GRADLE_USER_HOME pointed at them, or Gradle looks for locks under / and Robolectric's seed
# writes somewhere nothing persists (BK 536: AccessDeniedException on /.gradle).
if grep -qE ':/root/\.' "$DIR/.buildkite/pipeline.hosted.yml"; then
  FAIL=$((FAIL+1)); echo "FAIL: a volume mounts under /root, which the uid-mapped container user neither uses nor owns"
else
  PASS=$((PASS+1)); echo "ok: no container mounts under /root"
fi
gradle_home_lines="$(grep -c '"GRADLE_USER_HOME=/gradle-home"' "$DIR/.buildkite/pipeline.hosted.yml")"
if [ "$docker_blocks" -gt 0 ] && [ "$docker_blocks" = "$gradle_home_lines" ]; then
  PASS=$((PASS+1)); echo "ok: every container sets GRADLE_USER_HOME to the mounted store"
else
  FAIL=$((FAIL+1)); echo "FAIL: $gradle_home_lines of $docker_blocks containers set GRADLE_USER_HOME (a home-less container defaults to /)"
fi
# The image must be the derived local tag (built on each host, never pushed) and never the
# base image: the derived image carries the SDK parts a non-root container user cannot
# install (BK 537).
if grep -qE "image: \"$DERIVED_TAG\"" "$DIR/.buildkite/pipeline.hosted.yml"; then
  PASS=$((PASS+1)); echo "ok: the image is the derived local tag"
else
  FAIL=$((FAIL+1)); echo "FAIL: the image is not the derived local tag"
fi
if grep -qE 'image: "ghcr.io/cirruslabs' "$DIR/.buildkite/pipeline.hosted.yml"; then
  FAIL=$((FAIL+1)); echo "FAIL: a step uses the base image directly (the derived image carries the SDK parts a non-root user cannot install)"
else
  PASS=$((PASS+1)); echo "ok: no step uses the base image directly"
fi
if [ -f "$DIR/docker/android-sdk.Dockerfile" ] && grep -qE '^FROM ghcr.io/cirruslabs/android-sdk:36@sha256:[0-9a-f]{64}' "$DIR/docker/android-sdk.Dockerfile"; then
  PASS=$((PASS+1)); echo "ok: the Dockerfile derives from the digest-pinned base"
else
  FAIL=$((FAIL+1)); echo "FAIL: docker/android-sdk.Dockerfile is missing or its FROM is not digest-pinned"
fi
# 5c. THE HOSTED MIRROR INIT SCRIPT IS PASSED. Hosted egress IPs get 429s from Maven Central
#     (nativeruntime-dist-compat in builds #19-#21); hosted-gradle.sh must pass the init script
#     that redirects repo.maven.apache.org to Google's mirror, for projects and plugin
#     resolution, and the init script must actually perform the redirect.
[ -f "$DIR/.buildkite/commands/hosted-mirror-init.gradle" ] \
  && grep -q "repo.maven.apache.org" "$DIR/.buildkite/commands/hosted-mirror-init.gradle" \
  && grep -q "maven-central.storage-download.googleapis.com" "$DIR/.buildkite/commands/hosted-mirror-init.gradle"
rc_mirror_file=$?
check "the mirror init script exists and redirects Maven Central" 0 $rc_mirror_file
grep -Eo -- '--init-script [^ ]+' "$HG" | grep -q "hosted-mirror-init.gradle"
rc_mirror_pass=$?
check "hosted-gradle.sh passes the mirror init script" 0 $rc_mirror_pass
# The GitHub pr-checks job must pass the same script, or the 429 redirect silently
# covers only the hosted path.
grep -q -- '--init-script=.buildkite/commands/hosted-mirror-init.gradle' "$DIR/.github/workflows/pr-checks.yml"
rc_mirror_pr=$?
check "pr-checks passes the mirror init script" 0 $rc_mirror_pr

# 5d. THE BUILD JVM PRINTS ITS OWN HEAP ARGUMENTS. `--info` does not print the daemon's JVM
#     arguments, so the log had no line proving the -Xmx4g override was live. The init script
#     logs the running JVM's input arguments once, at configuration start, on every build.
grep -q "ManagementFactory.runtimeMXBean.inputArguments" "$DIR/.buildkite/commands/hosted-mirror-init.gradle" \
  && grep -q "inputArguments" "$DIR/.buildkite/commands/hosted-mirror-init.gradle"
rc_jvm_log=$?
check "the init script logs the build JVM's input arguments" 0 $rc_jvm_log

# 5e. THE SEED USES THE MIRROR ON HOSTED. A cold cache's seed fetches its jars
#     straight from Maven Central -- the same rate-limited endpoint builds #19-#21
#     died on. The hosted voice step (which runs the seed) must point it at the
#     mirror; laptops keep the default.
grep -q "ROBOLECTRIC_MAVEN_REPO" "$DIR/.buildkite/commands/hosted-voice-tests.sh" \
  && grep -q "maven-central.storage-download.googleapis.com" "$DIR/.buildkite/commands/hosted-voice-tests.sh"
rc_seed_mirror=$?
check "the hosted voice step points the seed at the mirror" 0 $rc_seed_mirror

# 6. THE MEMORY BUDGET FITS THE QUEUE. gradle.properties is tuned for laptops (10 GB
#    Gradle heap, 4 GB Kotlin heap, 8 workers). The CI queues have hard caps (linux-la =
#    8 GB RAM, the hosted containers 4-16 GB by size): asking for more gets the daemon OOM-killed mid-build (build
#    #12's lint step died at 7m51s exactly this way). hosted-gradle.sh must override the
#    heaps and the worker count so the total stays under the queue's memory; laptops keep
#    their gradle.properties untouched. An unknown queue name must fail the control.
PIPE="$DIR/.buildkite/pipeline.hosted.yml"
QUEUE_GB=0
case "$(grep -A 6 '^agents:' "$PIPE" | grep queue)" in
  *linux-la*) QUEUE_GB=8 ;;  # la-ci: 8 GB RAM, one job at a time
  *linux-small*) QUEUE_GB=4 ;;
  *linux-medium*) QUEUE_GB=8 ;;
  *linux-large*) QUEUE_GB=16 ;;
esac
[ "$QUEUE_GB" -gt 0 ] && PASS=$((PASS+1)) || { FAIL=$((FAIL+1)); echo "FAIL: cannot read the hosted queue from pipeline.hosted.yml"; }
HG="$DIR/.buildkite/commands/hosted-gradle.sh"
# The defaults are the ${VAR:-<default>} fallbacks: a host with its own environment hook
# overrides them, and la-ci (nothing set) gets exactly these values.
GRAD_XMX="$(grep -Eo 'GRADLE_DAEMON_JVMARGS:--Xmx[0-9]+g' "$HG" | head -1 | grep -Eo '[0-9]+g' | tr -dc '0-9')"
KOTLIN_XMX="$(grep -Eo 'KOTLIN_DAEMON_JVMARGS:--Xmx[0-9]+m' "$HG" | head -1 | grep -Eo '[0-9]+m' | tr -dc '0-9')"
WORKERS="$(grep -Eo 'GRADLE_MAX_WORKERS:-[0-9]+' "$HG" | head -1 | grep -Eo '[0-9]+')"
# Test-JVM forks count toward the cap too. No build script sets maxHeapSize/maxParallelForks,
# so the Gradle defaults apply: 512m per fork, 1 fork per test task — bounded by the worker
# count. If someone later raises them in a build script, this control must see it.
# The one exception is the split host's init script (passed with --init-script from that
# host's environment hook, never loaded on la-ci): it is exempt by path, and its own
# figures must fit the split host's budget — so raising them there is caught too.
TEST_XMX_MB=512; FORKS=1
JVM_INIT="$DIR/.buildkite/commands/hosted-test-jvm-init.gradle"
for pat in maxParallelForks maxHeapSize; do
  hits="$(grep -rn "$pat" "$DIR" --include='*.gradle.kts' --include='*.kts' --include='*.gradle' 2>/dev/null \
    | grep -v '/build/' | grep -v "^$JVM_INIT:" || true)"
  if [ -n "$hits" ]; then
    FAIL=$((FAIL+1)); echo "FAIL: a build script sets $pat — re-account the fork budget in this control:"
    echo "$hits" | sed 's/^/  /'
  fi
done
# The exempt init script runs only on the split host (a smaller Docker VM than la-ci), so
# its budget is measured against the split host's container memory, not the queue above:
# the mini's Colima VM is 6.5 GB, from its launcher cmdline (ci-mon): colima start
# --vm-type vz --vz-rosetta --arch aarch64 --cpu 4 --memory 6.5 --disk 60,
# COLIMA_HOME=/Volumes/ORICO/bklinuxla/.colima. If that --memory is ever lowered, this
# check must be updated with it. Per fork the init script caps both the heap and the
# metaspace ("the cap is not only the heap"); the test phase runs a fresh daemon at
# -Xmx1536m keeping the 1 GB metaspace cap from GRADLE_DAEMON_JVMARGS, at the test
# workers default read from the script. Overhead covers what no cap states: thread
# stacks, code cache, Robolectric's mmapped android-all jars, the container's OS.
SPLIT_HOST_MB=6656
SPLIT_HOST_OVERHEAD_MB=1024
if [ -f "$JVM_INIT" ]; then
  ALL_TESTS="$DIR/.buildkite/commands/hosted-all-module-tests.sh"
  INIT_XMX_MB="$(grep -Eo 'maxHeapSize *= *"[0-9]+[gG]"' "$JVM_INIT" | head -1 | grep -Eo '[0-9]+')"
  [ -n "$INIT_XMX_MB" ] && INIT_XMX_MB=$((INIT_XMX_MB * 1024))
  INIT_META_MB="$(grep -Eo 'MaxMetaspaceSize=[0-9]+[mM]' "$JVM_INIT" | head -1 | grep -Eo '[0-9]+')"
  INIT_FORKS="$(grep -Eo 'maxParallelForks *= *[0-9]+' "$JVM_INIT" | head -1 | grep -Eo '[0-9]+$')"
  TEST_WORKERS="$(grep -Eo 'GRADLE_TEST_MAX_WORKERS:-[0-9]+' "$ALL_TESTS" | head -1 | grep -Eo '[0-9]+$')"
  TEST_DAEMON_MB="$(grep -Eo -- '-Xmx[0-9]+m' "$ALL_TESTS" | head -1 | grep -Eo '[0-9]+')"
  DAEMON_META_MB="$(grep -Eo 'MaxMetaspaceSize=[0-9]+[mMgG]' "$ALL_TESTS" | head -1 | grep -Eo '[0-9]+[mMgG]')"
  case "$DAEMON_META_MB" in
    *[gG]) DAEMON_META_MB=$(( ${DAEMON_META_MB%[gG]} * 1024 )) ;;
    *[mM]) DAEMON_META_MB=${DAEMON_META_MB%[mM]} ;;
    *) DAEMON_META_MB="" ;;
  esac
  if [ -n "$INIT_XMX_MB" ] && [ -n "$INIT_META_MB" ] && [ -n "$INIT_FORKS" ] && [ -n "$TEST_WORKERS" ] \
     && [ -n "$TEST_DAEMON_MB" ] && [ -n "$DAEMON_META_MB" ]; then
    INIT_MB=$(( (INIT_XMX_MB + INIT_META_MB) * INIT_FORKS * TEST_WORKERS + TEST_DAEMON_MB + DAEMON_META_MB + SPLIT_HOST_OVERHEAD_MB ))
    if [ "$INIT_MB" -lt "$SPLIT_HOST_MB" ]; then
      PASS=$((PASS+1)); echo "ok: split init script's fork budget ((${INIT_XMX_MB} + ${INIT_META_MB}) MB x $INIT_FORKS x $TEST_WORKERS workers + ${TEST_DAEMON_MB} MB daemon heap + ${DAEMON_META_MB} MB daemon metaspace + ${SPLIT_HOST_OVERHEAD_MB} MB overhead = ${INIT_MB} MB) fits the ${SPLIT_HOST_MB} MB split-host VM"
    else
      FAIL=$((FAIL+1)); echo "FAIL: split init script's fork budget ((${INIT_XMX_MB} + ${INIT_META_MB}) MB x $INIT_FORKS x $TEST_WORKERS workers + ${TEST_DAEMON_MB} MB daemon heap + ${DAEMON_META_MB} MB daemon metaspace + ${SPLIT_HOST_OVERHEAD_MB} MB overhead = ${INIT_MB} MB) does not fit the ${SPLIT_HOST_MB} MB split-host VM"
    fi
  else
    FAIL=$((FAIL+1)); echo "FAIL: cannot read the split init script's fork budget (xmx=$INIT_XMX_MB meta=$INIT_META_MB forks=$INIT_FORKS workers=$TEST_WORKERS daemon=$TEST_DAEMON_MB daemon_meta=$DAEMON_META_MB)"
  fi
fi
if [ -n "$GRAD_XMX" ] && [ -n "$KOTLIN_XMX" ] && [ -n "$WORKERS" ]; then
  PASS=$((PASS+1)); echo "ok: hosted-gradle.sh overrides heaps and workers (gradle ${GRAD_XMX}g, kotlin $((KOTLIN_XMX/1000))g, $WORKERS workers)"
else
  FAIL=$((FAIL+1)); echo "FAIL: hosted-gradle.sh does not size the heaps/workers for the queue (gradle=$GRAD_XMX kotlin=$KOTLIN_XMX workers=$WORKERS)"
fi
if [ -n "$GRAD_XMX" ] && [ -n "$KOTLIN_XMX" ]; then
  TOTAL_GB=$((GRAD_XMX + KOTLIN_XMX / 1000 + WORKERS * TEST_XMX_MB / 1000 * FORKS + 1)) # +1: metaspace and overhead
  if [ "$TOTAL_GB" -lt "$QUEUE_GB" ]; then
    PASS=$((PASS+1)); echo "ok: hosted heaps ($TOTAL_GB GB incl. test forks and overhead) fit the ${QUEUE_GB} GB queue"
  else
    FAIL=$((FAIL+1)); echo "FAIL: hosted heaps ($TOTAL_GB GB incl. overhead) do not fit the ${QUEUE_GB} GB queue"
  fi
fi

echo "$PASS passed, $FAIL failed"
[ "$FAIL" = 0 ]
