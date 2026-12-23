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
# The image is a TAG, not a host-local sha256 id: every host on the queue builds the same tag.
abort "the shared plugin block carries no image" unless first.first.values.first["image"].to_s == "auris-android-sdk:37-ndk27"

# 4. The labels the merge-queue ruleset requires are still the labels (the commit statuses are
#    derived from them, so a rename silently un-gates the queue).
steps.each { |s| abort "step without a key: #{s['label']}" unless s["key"] }
RB
ruby "$WORK/check.rb" "$PIPE"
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
if ruby "$WORK/check.rb" "$MUT" >"$WORK/mut.out" 2>&1; then
  check "mutation: a step with its own agents: queue: is rejected" 1
else
  grep -q "steps override the agent" "$WORK/mut.out"
  check "mutation: a step with its own agents: queue: is rejected (for the right reason)" $?
fi

echo
if [ "$fails" = 0 ]; then echo "all merge-queue routing controls passed"; else echo "$fails control(s) failed"; fi
[ "$fails" = 0 ]
