#!/bin/bash
# Control for upload-pipeline.sh, the merge-queue queue routing.
#
# The generated pipeline must give each of the five PR-test steps (the app-only step is now
# one all-module step, key all-module-tests) the right queue for
# the branch being built: on a PR (or main) branch the file passes through unchanged
# with the top-level auris-android default; on a gh-readonly-queue/* branch every step
# is overridden onto auris-android-merge. Labels and commands must be identical in
# both — the commit statuses the ruleset points at cannot differ per queue.

set -u
DIR="$(cd "$(dirname "$0")" && pwd)"
fails=0
check() { if [ "$2" = 0 ]; then echo "ok: $1"; else echo "FAIL: $1"; fails=$((fails+1)); fi }

KEYS="voice-tests androidtest-compile all-module-tests lint cloud-transport-tests"

PR_OUT="$(mktemp)" || exit 1
Q_OUT="$(mktemp)" || exit 1
trap 'rm -f "$PR_OUT" "$Q_OUT"' EXIT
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

# override on a queue branch: every step on the merge queue
[ "$(grep "queue: auris-android-merge" $Q_OUT | grep -vc "^[[:space:]]*#")" = 5 ]
check "queue branch: all five steps on auris-android-merge" $?
[ "$(grep -c "queue: auris-android$" $Q_OUT)" = 1 ]
check "queue branch: only the top-level default remains on auris-android" $?
for key in $KEYS; do
  [ "$(grep -c "key: $key\$" $Q_OUT)" = 1 ]; check "queue branch: $key appears exactly once" $?
  # the injected block lands between the step's label and its key line, so track
  # per-step: reset on each label, remember a merge override, check at the key
  awk -v key="$key" '
    /^[ ]*- label: /{seenmerge = 0}
    /auris-android-merge/{seenmerge = 1}
    $0 ~ "key: " key "$"{if (seenmerge) found = 1}
    END{exit found ? 0 : 1}
  ' $Q_OUT
  check "queue branch: $key's step carries the auris-android-merge override" $?
done

# labels and commands identical between the two generations
for f in label command; do
  diff <(grep "  - $f:\|^    $f:" $PR_OUT) <(grep "  - $f:\|^    $f:" $Q_OUT) >/dev/null
  check "labels+commands identical between PR and queue branches ($f)" $?
done

echo
if [ "$fails" = 0 ]; then echo "all merge-queue routing controls passed"; else echo "$fails control(s) failed"; exit 1; fi
