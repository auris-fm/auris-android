#!/bin/bash
# Control for the promise that every build of this pipeline runs the same way.
#
# The pipeline used to route `gh-readonly-queue/*` branches to a separate Mac mini agent through
# a wrapper script at upload time. That was safe while every step was plain Gradle and became
# wrong the moment each step named a Docker image and mounts that exist only on la-ci: a queue
# build elsewhere fails at the first `docker` call, and a queue that tests a different
# environment from the PR is not testing the PR. The routing is gone; this file now asserts that
# it cannot come back through the YAML, and that every step reaches the same runner in the same
# container.
#
# The last check is a MUTATION: it edits a copy of the real pipeline to give one step its own
# `agents: queue:` and requires the checks above to notice. Without it, these assertions could
# be passing because they no longer look at anything.

set -u
DIR="$(cd "$(dirname "$0")" && pwd)"
PIPE="$DIR/../pipeline.hosted.yml"
fails=0
check() { if [ "$2" = 0 ]; then echo "ok: $1"; else echo "FAIL: $1"; fails=$((fails+1)); fi }

WORK="$(mktemp -d)" || exit 1
trap 'rm -rf "$WORK"' EXIT
KEYS="voice-tests androidtest-compile all-module-tests lint cloud-transport-tests"

# THE CHECKS, as one program over a pipeline file: no step carries its own `agents:`, every step's
# plugins resolve to the same block, and the only queue is la-ci's. Resolved through YAML aliases,
# because the plugin block is an anchor and a literal grep would see one step out of five.
cat > "$WORK/check.rb" <<'RB'
require "yaml"
path = ARGV[0]
repo = ARGV[1] || File.expand_path("../..", File.dirname(path))
d = YAML.load_file(path, aliases: true)
steps = d["steps"] || []
abort "no steps" if steps.empty?

# 1. No step may override the queue. A per-step `agents:` is how the old routing worked, and it
#    is the only way one build of this file could reach a different runner.
own = steps.select { |s| s.is_a?(Hash) && s.key?("agents") }.map { |s| s["label"] }
abort "steps override the agent: #{own.join(', ')}" unless own.empty?

# 2. One queue for the whole pipeline, and it is la-ci's.
q = (d["agents"] || {})["queue"].to_s
abort "top-level queue is #{q.inspect}, expected linux-la" unless q == "linux-la"

# 3. Every step reaches it in the same container. Compared by value, so an anchor that drifted on
#    one step, or a step with no plugin at all, both show up.
blocks = steps.map { |s| (s["plugins"] || []).select { |p| p.is_a?(Hash) && p.keys.any? { |k| k.start_with?("docker#") } } }
missing = steps.each_with_index.reject { |_, i| blocks[i].size == 1 }.map { |s, _| s["label"] }
abort "steps without exactly one docker plugin: #{missing.join(', ')}" unless missing.empty?
first = blocks.first
drifted = steps.each_with_index.reject { |_, i| blocks[i] == first }.map { |s, _| s["label"] }
abort "steps with a different plugin block: #{drifted.join(', ')}" unless drifted.empty?
# The image is named by a tag DERIVED from its inputs — the first 12 hex of the sha256 of
# docker/android-sdk.Dockerfile, whose FROM is pinned by digest — so the same commit names the
# same tag on every host and every host builds that tag. Recomputed here: a Dockerfile edit
# without a re-tag, or a step pointing at some other tag, fails this control. Hashing the
# Dockerfile alone covers the image's inputs only while it has no COPY, ADD or ARG; if one is
# ever added, those inputs must go into the hash too.
require "digest"
dockerfile = File.expand_path("docker/android-sdk.Dockerfile", repo)
expected_image = "auris-android-sdk:" + Digest::SHA256.file(dockerfile).hexdigest[0, 12]
got_image = first.first.values.first["image"].to_s
abort "the shared plugin block image is #{got_image.inspect}, expected #{expected_image} (derived from docker/android-sdk.Dockerfile)" unless got_image == expected_image

# 4. The labels the merge-queue ruleset requires are still the labels (the commit statuses are
#    derived from them, so a rename silently un-gates the queue).
steps.each { |s| abort "step without a key: #{s['label']}" unless s["key"] }

# 5. Every command step carries the same priority VARIABLE (the raw upload file interpolates
#    it at upload time). The jump-ahead is a whole-pipeline property: a hardcoded per-step
#    priority would reorder PR steps against each other, and a dropped variable silently
#    reverts to 0. Both spellings Buildkite accepts are covered — a `commands:` step skips
#    a `command`-only check. `wait`/`block` steps carry no command and no priority — excluded.
expected_priority = "${PIPELINE_STEP_PRIORITY:-0}"
bad_priority = steps.select { |s| (s.key?("command") || s.key?("commands")) && s["priority"] != expected_priority }.map { |s| s["label"] }
abort "command steps without priority: #{bad_priority.join(', ')}" unless bad_priority.empty?
RB
ruby "$WORK/check.rb" "$PIPE" "$DIR/../.."
check "the real pipeline: one queue, no per-step agent, one identical container" $?

for key in $KEYS; do
  [ "$(grep -c "key: $key\$" "$PIPE")" = 1 ]
  check "$key appears exactly once" $?
done

# every step carries a timeout: an unbounded step holds an agent slot forever and queues
# everything behind it (BK 413's lint ran 5h, BK 448's voice tests 10h, both slots gone)
python3 - "$PIPE" <<'PY'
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
if missing:
    print("steps without timeout_in_minutes: " + ", ".join(missing)); sys.exit(1)
PY
check "every hosted step has a timeout_in_minutes" $?

# No upload wrapper: the Buildkite upload step is a console setting, and if it still named a
# script that no longer exists the first build of every branch would fail at upload.
[ ! -e "$DIR/../upload-pipeline.sh" ]
check "the routing wrapper is gone (the upload step points at this file directly)" $?
# The header names the override it removed, so only code lines are searched -- and awk, because a
# `grep -v` pass leaves inline `#` comments in place.
! awk '!/^[[:space:]]*#/' "$PIPE" | grep -q "auris-android-merge"
check "no merge-queue override survives anywhere in the pipeline" $?

# MUTATION. Give one step its own `agents: queue:` -- exactly the shape the old routing produced --
# and require check 1 to fail on it. If this passes, the checks above are not looking at the file.
MUT="$WORK/mutated.yml"
python3 - "$PIPE" "$MUT" <<'PY'
import sys, re
src, dst = sys.argv[1], sys.argv[2]
out, done = [], False
for line in open(src).read().splitlines():
    out.append(line)
    if not done and re.match(r"^  - label: ", line):
        out.append("    agents:\n      queue: auris-android-merge")
        done = True
open(dst, "w").write("\n".join(out) + "\n")
PY
if ruby "$WORK/check.rb" "$MUT" "$DIR/../.." >"$WORK/mut.out" 2>&1; then
  check "mutation: a step with its own agents: queue: is rejected" 1
else
  grep -q "steps override the agent" "$WORK/mut.out"
  check "mutation: a step with its own agents: queue: is rejected (for the right reason)" $?
fi

# MUTATION 2. Hardcode one step's priority to 100 -- exactly the shape a per-step priority
# regression produces -- and require check 5 to fail on it.
MUT2="$WORK/mutated2.yml"
python3 - "$PIPE" "$MUT2" <<'PY'
import sys
src, dst = sys.argv[1], sys.argv[2]
done = False
out = []
for line in open(src).read().splitlines():
    if not done and "priority: ${PIPELINE_STEP_PRIORITY:-0}" in line:
        out.append(line.replace("${PIPELINE_STEP_PRIORITY:-0}", "100"))
        done = True
    else:
        out.append(line)
open(dst, "w").write("\n".join(out) + "\n")
PY
if ruby "$WORK/check.rb" "$MUT2" "$DIR/../.." >"$WORK/mut2.out" 2>&1; then
  check "mutation: a hardcoded per-step priority is rejected" 1
else
  grep -q "command steps without priority" "$WORK/mut2.out"
  check "mutation: a hardcoded per-step priority is rejected (for the right reason)" $?
fi

# PRIORITY MAPPING: the branch-to-priority rule lives in `shared-pipeline-vars`, which the
# upload step sources — no YAML check reads it, so an edit that drops `gh-readonly-queue/*`
# from the `case` would stay green while queue builds quietly lose their jump-ahead. Source
# the real file in a subshell and assert all four cases.
VARS="$DIR/../shared-pipeline-vars"
# prio_for <vars-file> <branch>: source the file in a subshell and print the mapped priority.
# An empty branch argument leaves BUILDKITE_BRANCH unset, the upload step's real default.
prio_for() {
  local vars_file="$1" branch="$2"
  (
    if [ -n "$branch" ]; then BUILDKITE_BRANCH="$branch"; else unset BUILDKITE_BRANCH; fi
    . "$vars_file" >/dev/null 2>&1
    echo "${PIPELINE_STEP_PRIORITY:-0}"
  )
}
[ "$(prio_for "$VARS" main)" = 100 ] && \
  [ "$(prio_for "$VARS" gh-readonly-queue/main/pr-1-abc)" = 100 ] && \
  [ "$(prio_for "$VARS" feature/x)" = 0 ] && \
  [ "$(prio_for "$VARS" "")" = 0 ]
check "the branch-to-priority mapping covers main, the queue branches, feature branches and unset" $?

# MUTATION: dropping the queue branch from the `case` must be caught by the mapping check --
# the same function, run on the mutated file.
sed 's#gh-readonly-queue/\*|main) export PIPELINE_STEP_PRIORITY=100#main) export PIPELINE_STEP_PRIORITY=100#' "$VARS" > "$WORK/mutated-vars"
if [ "$(prio_for "$WORK/mutated-vars" gh-readonly-queue/main/pr-1-abc)" = 0 ]; then
  check "mutation: a vars file without the queue branch is caught" 0
else
  check "mutation: a vars file without the queue branch is caught" 1
fi

# HOOK: every containerised step depends on the host-side image build, and nothing else
# checks it. The repo pre-command hook must exist, be executable, be gated on the hosted
# pipeline's slug, and call the image-build script.
# The hook assertions run in bash (abort is check.rb's, not available here), so they
# report through `check`, and a mutation proves they can fail: a copy of the hook with
# the slug gate removed must fail the same assertions.
hook_ok() {
  [ -f "$1" ] && [ -x "$1" ] \
    && grep -q 'auris-android-hosted' "$1" \
    && grep -q 'BUILDKITE_PLUGINS:-}' "$1" \
    && grep -q 'build-sdk-image.sh' "$1"
}
if hook_ok "$DIR/../hooks/pre-command"; then
  check "the repo pre-command hook builds the image for the hosted pipeline" 0
else
  check "the repo pre-command hook builds the image for the hosted pipeline" 1
fi
# chmod: the mutation must be rejected for the slug, not for a missing execute bit
# (a fresh file has none).
sed 's/auris-android-hosted/not-this-pipeline/' "$DIR/../hooks/pre-command" > "$WORK/mutated-hook"
chmod +x "$WORK/mutated-hook"
if hook_ok "$WORK/mutated-hook"; then
  check "mutation: a hook gated on another slug is caught" 1
else
  check "mutation: a hook gated on another slug is caught" 0
fi
# MUTATION: the hook without its docker-plugin gate (the upload step's shape) must fail,
# because the upload job has no docker plugin and must never build.
# the guard line deleted: the hook must refuse to build without a docker plugin present
sed '/BUILDKITE_PLUGINS:-}/d' "$DIR/../hooks/pre-command" > "$WORK/mutated-hook-noplugin"
chmod +x "$WORK/mutated-hook-noplugin"
if hook_ok "$WORK/mutated-hook-noplugin"; then
  check "mutation: a hook without the docker-plugin gate is caught" 1
else
  check "mutation: a hook without the docker-plugin gate is caught" 0
fi

# MUTATION 2: point the shared image at a tag that is not derived from the Dockerfile -- the
# shape a stale hand-written tag takes -- and require the image check to fail on it. If it
# passes, the derived-tag check is not looking at the Dockerfile.
MUT2="$WORK/mutated-tag.yml"
sed 's/^          image: .*/          image: "auris-android-sdk:stale-tag"/' "$PIPE" > "$MUT2"
if ruby "$WORK/check.rb" "$MUT2" "$DIR/../.." >"$WORK/mut2.out" 2>&1; then
  check "mutation: a hand-written image tag is rejected" 1
else
  grep -q "shared plugin block image" "$WORK/mut2.out"
  check "mutation: a hand-written image tag is rejected (for the right reason)" $?
fi

echo
if [ "$fails" = 0 ]; then echo "all merge-queue routing controls passed"; else echo "$fails control(s) failed"; fi
[ "$fails" = 0 ]
