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

# MAIN SKIP: every keyed test step skips main builds. Every commit on main passed the merge
# queue, which ran these same five steps on that exact commit, so a main run would only repeat
# the queue's work. The rule holds for an admin bypass push too, and that gap is accepted.
# Release and the legacy pipeline are untouched. A step added without the condition would put
# main runs back in the queue.
# One checker, given the condition line it requires: the draft-skip PR will ask for its own
# line (or the combined one) without a second copy of this script.
cat > "$WORK/step_condition.py" <<'PY'
import sys, re
# Split at every step start (`  - `), whatever key it begins with, so a step added without a
# label, key or command cannot slip past; every step must carry the required `if:` line.
path, want, what = sys.argv[1], sys.argv[2], sys.argv[3]
lines = open(path).read().splitlines()
missing, label, ok = [], None, False
def close():
    if label is not None and not ok:
        missing.append(label)
for line in lines:
    m = re.match(r"^  - (.*)$", line)
    if m:
        close()
        label, ok = (m.group(1).strip() or "?"), False
    elif label is not None and line == want:
        ok = True
close()
if missing:
    print("steps without the %s: %s" % (what, ", ".join(missing))); sys.exit(1)
PY
MAIN_COND="    if: \"build.branch != 'main' || build.pull_request.id != null\""
MUT_MAIN="$WORK/mutated-main.yml"
python3 - "$PIPE" "$MUT_MAIN" "$MAIN_COND" <<'PY'
import sys
src, dst, cond = sys.argv[1], sys.argv[2], sys.argv[3]
out, done = [], False
for line in open(src).read().splitlines():
    if not done and line == cond:
        done = True
        continue
    out.append(line)
if not done:
    print("no main skip to remove"); sys.exit(1)
open(dst, "w").write("\n".join(out) + "\n")
PY
python3 "$WORK/step_condition.py" "$PIPE" "$MAIN_COND" "main skip"
check "every step skips main builds" $?
python3 "$WORK/step_condition.py" "$MUT_MAIN" "$MAIN_COND" "main skip" > "$WORK/mut-main.out" 2>&1
[ $? -eq 1 ] && grep -q "^steps without the main skip: " "$WORK/mut-main.out"
check "mutation: a step without the main skip is caught (for the right reason)" $?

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

# HOOK: the repo ships NO `.buildkite/hooks/*` at all. An agent with local hooks disabled
# (the release agent, which holds the signing keys) refuses to RUN a job whose checkout
# contains a repo hook -- the file's existence alone fails the build before any line of it
# executes. The SDK image build therefore lives in the hosted hosts' agent-level pre-command
# hooks, not in the repo. This control pins the repo state that keeps every hook-disabled
# agent buildable.
repo_hooks_in() {
  local d="$1"
  shopt -s nullglob
  local h=("$d"/*)
  shopt -u nullglob
  printf '%s\n' "${h[@]##*/}"
}
if [ -z "$(repo_hooks_in "$DIR/../hooks")" ]; then
  check "the repo ships no buildkite hooks" 0
else
  echo "repo hooks present (local-hooks-disabled agents refuse these): $(repo_hooks_in "$DIR/../hooks" | tr '\n' ' ')"
  check "the repo ships no buildkite hooks" 1
fi
# MUTATION: a repo hook sneaking back in must be caught. A copy of the hosted image-build
# hook placed in hooks/ is exactly the regression shape; the SAME scan runs on it, so a
# bug in the scan itself cannot let the mutation pass.
cat > "$WORK/mutated-hook" <<'HOOK'
#!/bin/bash
if [ "${BUILDKITE_PIPELINE_SLUG:-}" = "auris-android-hosted" ] \
   && [[ "${BUILDKITE_PLUGINS:-}" == *docker* ]]; then
  bash "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/../commands/build-sdk-image.sh"
fi
HOOK
mkdir -p "$WORK/fake-repo/.buildkite/hooks"
cp "$WORK/mutated-hook" "$WORK/fake-repo/.buildkite/hooks/pre-command"
if [ -z "$(repo_hooks_in "$WORK/fake-repo/.buildkite/hooks")" ]; then
  check "mutation: a repo hook sneaking back in is caught" 1
else
  check "mutation: a repo hook sneaking back in is caught" 0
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
