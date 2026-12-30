#!/bin/bash
# A review that produces no summary must NOT be able to record a completed review.
#
# Run 49972159710 is the case this pins: the model's summary write was denied, the
# post step warned and exited 0, the job went green, and the head recorded a
# completed `Claude review` whose only output was absence. That is a silent round
# indistinguishable from a clean one. The property, not the mechanism: the
# missing-summary branch must fail the job AND comment on the PR, and no warning
# path may remain there.
#
# Run: bash .github/scripts/claude-review-summary.test.sh
set -u

DIR="$(cd "$(dirname "$0")/../.." && pwd)"
cd "$DIR" || exit 1

WF=".github/workflows/claude-code-review.yml"
pass=0 fail=0
check() { # $1 label, $2 got, $3 want
    if [ "$2" = "$3" ]; then pass=$((pass+1)); echo "ok: $1"
    else fail=$((fail+1)); echo "FAIL: $1 (got '$2' want '$3')"; fi
}

# Extract the post step's run block: from its name marker to the next "- name:".
block="$(awk '/name: Post the review summary/{f=1;next} f&&/^      - name:/{exit} f' "$WF")"
[ -n "$block" ]; check "post step block found" "$?" 0

# The missing-summary branch exists...
echo "$block" | grep -q 'if \[ ! -s "$body" \]'
check "missing-summary branch exists" "$?" 0

# ...and FAILS, with the error visible in the checks list, not a warning.
echo "$block" | grep -q '::warning::the review produced no summary'
check "no silent warning on a missing summary" "$?" 1
echo "$block" | grep -q '::error::the review produced no summary'
check "missing summary raises a job error" "$?" 0

# The branch itself: from the missing-summary if to its fi. The exit and the comment
# must be INSIDE the branch -- a failure after the fi would not stop the record step
# for this case, and a comment after it would never be reached.
branch="$(echo "$block" | sed -n '/if \[ ! -s "$body" \]/,/^[[:space:]]*fi$/p')"

echo "$branch" | grep -q 'exit 1'
check "missing-summary branch exits 1" "$?" 0

# The failure reaches the PR, not just the log: the same did-not-complete comment
# the other failure paths give, before the exit.
echo "$branch" | grep -q 'gh pr comment'
check "missing-summary branch comments on the PR" "$?" 0

# And the comment names the consequence a reader must act on: no status recorded.
echo "$block" | grep -q "no \\\\\`Claude review\\\\\` status"
check "comment says no status was recorded" "$?" 0

echo
echo "$pass passed, $fail failed"
[ "$fail" -eq 0 ]
