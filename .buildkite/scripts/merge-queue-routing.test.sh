#!/bin/bash
# Control for upload-pipeline.sh, the merge-queue queue routing.
#
# The generated pipeline must give each of the five PR-test steps (the app-only step is now
# one all-module step, key all-module-tests) the right queue for
# the branch being built: on a PR (or main) branch the file passes through unchanged
# with the top-level linux-la default; on a gh-readonly-queue/* branch every step
# is overridden onto auris-android-merge. Labels and commands must be identical in
# both — the commit statuses the ruleset points at cannot differ per queue.

set -u
DIR="$(cd "$(dirname "$0")" && pwd)"
fails=0
check() { if [ "$2" = 0 ]; then echo "ok: $1"; else echo "FAIL: $1"; fails=$((fails+1)); fi }

KEYS="voice-tests androidtest-compile all-module-tests lint cloud-transport-tests"

WORK_upload="$(mktemp -d)" || exit 1
PR_OUT="$(mktemp)" || exit 1
Q_OUT="$(mktemp)" || exit 1
trap 'rm -rf "$PR_OUT" "$Q_OUT" "$WORK_upload"' EXIT
BUILDKITE_BRANCH="pull/197" bash "$DIR/../upload-pipeline.sh" > "$PR_OUT"
BUILDKITE_BRANCH="gh-readonly-queue/main/abcdef1" bash "$DIR/../upload-pipeline.sh" > "$Q_OUT"

# pass-through on a PR branch: byte-identical to the source file, so flipping the
# console step source changes nothing for PR builds
diff $PR_OUT "$DIR/../pipeline.hosted.yml" >/dev/null
check "PR branch: output is byte-identical to pipeline.hosted.yml" $?
grep -v '^[[:space:]]*#' $PR_OUT | grep -c "auris-android-merge" | grep -qx 0
check "PR branch: no merge-queue override outside comments" $?
for key in $KEYS; do
  [ "$(grep -c "key: $key\$" $PR_OUT)" = 1 ]; check "PR branch: $key appears exactly once" $?
done

# every step carries a timeout: an unbounded step holds an agent slot forever and queues
# everything behind it (BK 413's lint ran 5h, BK 448's voice tests 10h, both slots gone)
python3 - "$DIR/../pipeline.hosted.yml" <<'PY'
import sys, re
path = sys.argv[1]
lines = open(path).read().splitlines()
missing = []
in_step, label, has_timeout = False, None, False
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
    print("steps without timeout_in_minutes: " + ", ".join(missing))
    sys.exit(1)
sys.exit(0)
PY
check "every hosted step has a timeout_in_minutes" $?

# THE POINT OF THIS FILE NOW: a merge-queue build must get exactly what a PR build gets.
# It used to be routed to a different agent, which was safe while every step was plain Gradle
# and is not safe now that each step names a Docker image and mounts that exist only on la-ci.
# A queue build on another box would fail at the first `docker` call, and a queue that tests a
# different environment is not testing the PR.
diff $PR_OUT "$Q_OUT" >/dev/null
check "queue branch: output is byte-identical to the PR branch's pipeline" $?

[ "$(grep -c "queue: linux-la$" $Q_OUT)" = 1 ]
check "queue branch: the one queue is la-ci's, same as PR builds" $?
# The header comment names the queue it no longer uses, so only code is checked.
! awk '/^set -euo/{c=1} c' "$DIR/../upload-pipeline.sh" | grep -q "auris-android-merge"
check "no merge-queue override survives anywhere in the uploader" $?

# Each step must reach the same runner with the same container. This is what the old test could
# not see: it counted `queue:` lines, so steps carrying a la-ci-local image onto another agent
# passed it.
python3 - "$PR_OUT" "$Q_OUT" <<'PY2'
import sys, re
def steps(path):
    out, cur = [], None
    for line in open(path).read().splitlines():
        if re.match(r"^  - label: ", line):
            cur = {"label": line.split("label:", 1)[1].strip().strip('"')}
            out.append(cur)
        elif cur is not None:
            m = re.match(r"^    (?:image|plugins|queue):", line)
            if m:
                cur.setdefault("keys", []).append(line)
    return out
pr, q = steps(sys.argv[1]), steps(sys.argv[2])
if [s["label"] for s in pr] != [s["label"] for s in q]:
    print("step labels differ between PR and queue builds"); sys.exit(1)
bad = [a["label"] for a, b in zip(pr, q) if a.get("keys") != b.get("keys")]
if bad:
    print("steps with a different queue/image on the queue branch: " + ", ".join(bad)); sys.exit(1)
sys.exit(0)
PY2
check "queue branch: every step has the same queue and image as on a PR" $?

# MUTATION: if anything along the upload path reintroduces a per-branch override, the identity
# check above must go red. This proves it discriminates rather than comparing a file to itself.
# Written out rather than sed-edited, because the mutation has to keep resolving
# pipeline.hosted.yml from the real repo. Only what it emits for a queue branch changes.
MUT="$WORK_upload/mutated.sh"
{
  cat <<MUTSH
#!/bin/bash
set -euo pipefail
DIR="$DIR/.."
if [[ "\${BUILDKITE_BRANCH:-}" == gh-readonly-queue/* ]]; then
  printf '    agents:\\n      queue: auris-android-merge\\n'
fi
cat "\$DIR/pipeline.hosted.yml"
MUTSH
} > "$MUT"
if BUILDKITE_BRANCH="gh-readonly-queue/main/abcdef1" bash "$MUT" > "$Q_OUT.mut" 2>"$WORK_upload/mut.err" \
   && ! diff -q "$PR_OUT" "$Q_OUT.mut" >/dev/null; then
  check "mutation: a reintroduced per-branch override is visible" 0
else
  check "mutation: a reintroduced per-branch override is visible" 1
  sed -n 1,3p "$WORK_upload/mut.err" >&2
fi
rm -f "$MUT" "$Q_OUT.mut"

# labels and commands identical between the two generations
for f in label command; do
  diff <(grep "  - $f:\|^    $f:" $PR_OUT) <(grep "  - $f:\|^    $f:" $Q_OUT) >/dev/null
  check "labels+commands identical between PR and queue branches ($f)" $?
done

echo
if [ "$fails" = 0 ]; then echo "all merge-queue routing controls passed"; else echo "$fails control(s) failed"; exit 1; fi
