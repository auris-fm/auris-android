#!/usr/bin/env bash
# Control for the CONFLICTED-SYNC path: when the merge is left with unresolved
# conflicts (the 30 Nov failure: an empty Pi response, 26 seconds, no PR), the
# finalize step must PUSH the conflicted tree and OPEN A PR LISTING the
# conflicts, so a human has something to resolve. The workflow still exits 1 --
# a conflicted sync is not a finished sync -- but never silently.
#
# RED on the old finalize: it refused to push the branch when conflicts were
# unresolved, so no PR could exist at all.
set -eu
DIR="$(cd "$(dirname "$0")/../.." && pwd)"
PASS=0; FAIL=0
check() {
  if [ "$2" = "$3" ]; then PASS=$((PASS+1)); echo "ok: $1";
  else FAIL=$((FAIL+1)); echo "FAIL: $1 (got '$3' want '$2')"; fi
}

WORK="$(mktemp -d)"
trap : EXIT  # keep fixture for debugging

REAL_GIT="$(command -v git)"

# --- fixture: origin (bare), a repo, a conflicting upstream branch ---------
git init -q --bare "$WORK/origin.git"
export GIT_AUTHOR_NAME=control GIT_AUTHOR_EMAIL=control@example.com
export GIT_COMMITTER_NAME="$GIT_AUTHOR_NAME" GIT_COMMITTER_EMAIL="$GIT_AUTHOR_EMAIL"
git clone -q "$WORK/origin.git" "$WORK/repo"
cd "$WORK/repo" || exit 1
printf 'base line\n' > base.txt
printf 'auris only\n' > auris.txt
mkdir -p .github/workflows
printf 'name: Upstream release sync\n' > .github/workflows/upstream-sync.yml
git add . && git -c commit.gpgsign=false commit -qm "base"
git branch -M main && git push -q origin main

# upstream branch changes base.txt one way
git checkout -qb upstream-rel
printf 'upstream line\n' > base.txt
printf 'upstream new file\n' > upstream.txt
mkdir -p .github/workflows
printf 'name: brand-new upstream step\n' > .github/workflows/brand-new-step.yml
git add . && git -c commit.gpgsign=false commit -qm "upstream release 8.26.3"

# a worktree on the sync branch, like prepare leaves behind -- the merge
# runs IN THE WORKTREE and stays unresolved (the empty-Pi-response state)
git worktree add -q -b sync/upstream-8.26.3 "$WORK/wt" main
cd "$WORK/wt" || exit 1
printf 'auris line\n' > base.txt
mkdir -p .github/workflows
printf '# auris touched a workflow\n' >> .github/workflows/upstream-sync.yml
git add . && git -c commit.gpgsign=false commit -qm "auris change"
git merge upstream-rel >/dev/null 2>&1 || true
CONFLICTED="$(git diff --name-only --diff-filter=U | head -1)"
check "fixture actually has an unmerged path" "base.txt" "$CONFLICTED"

# --- gh stub: records calls, answers the PR endpoints ----------------------
mkdir -p "$WORK/bin"
cat > "$WORK/bin/gh" <<STUB
#!/bin/bash
printf '%s\n' "\$*" >> "$WORK/gh-calls.log"
case "\$*" in
  *"pulls?state=open"*) echo "" ;;
  *"--method POST"*) cat > "$WORK/pr-payload.json"; echo '{"number": 7}' ;;
  *) echo '{}' ;;
esac
STUB
chmod +x "$WORK/bin/gh"

# git stub: redirect the credential-embedded github.com push URL to the local
# bare origin so the control NEVER talks to the real remote.
cat > "$WORK/bin/git" <<GSTUB
#!/bin/bash
args=()
for a in "\$@"; do
  case "\$a" in https://x-access-token:*) args+=("$WORK/origin.git") ;; *) args+=("\$a") ;; esac
done
if printf "%s\n" "\$@" | grep -qx push && [ -f "$WORK/reject-next-push" ]; then
  rm -f "$WORK/reject-next-push"  # reject only the first push, like the real scope error
  echo "remote: GH013: pushes that touch .github/workflows/ need the workflow scope (workflows permission)" >&2
  exit 1
fi
exec "$REAL_GIT" "\${args[@]}"
GSTUB
chmod +x "$WORK/bin/git"

# --- run finalize on the conflicted state ---------------------------------
export RUNNER_TEMP="$WORK/runner"
mkdir -p "$RUNNER_TEMP/upstream-sync"
cat > "$RUNNER_TEMP/upstream-sync/state.env" <<STATE
WORKTREE_ROOT=$WORK/wt
SYNC_TAG=upstream/8.26.3
SYNC_COMMIT=0000000000000000000000000000000000000000
SYNC_BRANCH=sync/upstream-8.26.3
BASE_BRANCH=main
UPSTREAM_REPO=upstream/pocketcasts
STATE
# audit.env the way audit.sh leaves it on an unresolved tree
printf 'has_unresolved_conflicts=true\ngithub_changed=false\nworkflow_changed=false\n' \
  > "$RUNNER_TEMP/upstream-sync/audit.env"
printf 'base.txt\n' > "$RUNNER_TEMP/upstream-sync/unmerged_files.txt"
: > "$RUNNER_TEMP/upstream-sync/conflict_marker_files.txt"
: > "$RUNNER_TEMP/upstream-sync/github_changed_files.txt"
: > "$RUNNER_TEMP/upstream-sync/workflow_changed_files.txt"

# origin remote on the finalize CWD (repo root in CI; the fixture repo here)
git remote set-url origin "$WORK/origin.git"
RC=0
: > "$WORK/gh-output.txt"
OUT="$(cd "$WORK/repo" && env -u GH_TOKEN \
  GH_TOKEN=control-token \
  GITHUB_REPOSITORY=auris/auris-android \
  GITHUB_REPOSITORY_OWNER=auris \
  GITHUB_SERVER_URL=https://github.com \
  GITHUB_OUTPUT="$WORK/gh-output.txt" \
  PATH="$WORK/bin:$PATH" \
  bash "$DIR/.github/scripts/upstream-sync-finalize.sh" 2>&1)" || RC=$?
# finalize writes its outputs to $GITHUB_OUTPUT when the runner provides one
# (it does on CI); fold the file back in so the checks see them either way.
OUT="$OUT$(cat "$WORK/gh-output.txt")"
printf '%s\n' "$OUT" >"$WORK/finalize.log"
[ "$RC" = 1 ] || { echo "--- finalize output:"; head -15 "$WORK/finalize.log"; }

# 1. THE PR MUST EXIST: the conflicted tree is pushed and create was called.
check "finalize reports the sync incomplete (exit 1)" 1 "$RC"
check "the conflicted branch IS pushed" yes \
  "$(git -C "$WORK/repo" ls-remote --heads origin sync/upstream-8.26.3 | grep -q . && echo yes || echo no)"
check "a conflicted commit was created" yes \
  "$(git -C "$WORK/repo" fetch -q origin sync/upstream-8.26.3 2>/dev/null; git -C "$WORK/repo" log origin/sync/upstream-8.26.3 --format=%s -1 | grep -qi "conflict" && echo yes || echo no)"
check "a PR create call was made" yes \
  "$([ -f "$WORK/gh-calls.log" ] && grep -q -- "--method POST" "$WORK/gh-calls.log" && echo yes || echo no)"

# 2. THE PR BODY LISTS THE CONFLICTS.
if [ -f "$RUNNER_TEMP/upstream-sync/pr-body.md" ]; then
  BODY="$(cat "$RUNNER_TEMP/upstream-sync/pr-body.md")"
else
  BODY=""
fi
check "the PR body names the unresolved file" yes \
  "$(case "$BODY" in *base.txt*) echo yes ;; *) echo no ;; esac)"
check "the PR body says conflicts are unresolved" yes \
  "$(case "$BODY" in *"ready to merge"*) echo yes ;; *) echo no ;; esac)"
check "the PR body still shows push succeeded" yes \
  "$(case "$BODY" in *"✅ yes"*"Push to origin"*|*"Push to origin"*"✅ yes"*) echo yes ;; *) echo no ;; esac)"

# 3. THE WORKFLOW'S OUTPUT still marks it incomplete so 'Sync incomplete' fires.
check "finalize's output flags unresolved conflicts" yes \
  "$(case "$OUT" in *"has_unresolved_conflicts=true"*) echo yes ;; *) echo no ;; esac)"

# 4. THE CONFLICTED PR MUST BE IMPOSSIBLE TO MERGE BY ACCIDENT (review round 1):
#    draft on create, "(conflicts)" in the title.
check "the PR create payload asks for a draft" yes \
  "$(grep -q '"draft": true' "$WORK/pr-payload.json" && echo yes || echo no)"
check "the PR title carries the (conflicts) marker" yes \
  "$(grep -q '(conflicts)' "$WORK/pr-payload.json" && echo yes || echo no)"

# 5. WORKFLOW-SCOPE REJECTION: first push fails for .github/workflows/, the
#    conflicted branch must defer the workflow files and retry (the clean
#    path has this; the conflicted path must not fall into 'no PR').
# scenario 5 must not inherit scenario 1's state: fresh remote branch and
# empty call records, or two of its checks pass even without the retry.
git -C "$WORK/repo" push -q origin --delete sync/upstream-8.26.3
rm -f "$WORK/first-push-done" "$WORK/gh-calls.log" "$WORK/pr-payload.json"
: > "$WORK/gh-calls.log"; : > "$WORK/gh-output.txt"
: > "$WORK/reject-next-push"
OUT="$(cd "$WORK/repo" && env -u GH_TOKEN \
  GH_TOKEN=control-token \
  GITHUB_REPOSITORY=auris/auris-android \
  GITHUB_REPOSITORY_OWNER=auris \
  GITHUB_SERVER_URL=https://github.com \
  GITHUB_OUTPUT="$WORK/gh-output.txt" \
  PATH="$WORK/bin:$PATH" \
  bash "$DIR/.github/scripts/upstream-sync-finalize.sh" 2>&1)" || true
OUT="$OUT$(cat "$WORK/gh-output.txt")"
printf '%s\n' "$OUT" >"$WORK/finalize2.log"
[ "$(case "$OUT" in *"workflows_deferred=true"*) echo yes ;; *) echo no ;; esac)" = yes ] || { echo "--- finalize (retry scenario) log:"; cat "$WORK/finalize2.log"; }
check "after workflow-scope rejection, the branch is still pushed" yes \
  "$(git -C "$WORK/repo" ls-remote --heads origin sync/upstream-8.26.3 | grep -q . && echo yes || echo no)"
check "workflow files were deferred" yes \
  "$(case "$OUT" in *"workflows_deferred=true"*) echo yes ;; *) echo no ;; esac)"
check "a PR was still opened after the deferral retry" yes \
  "$(grep -q -- "--method POST" "$WORK/gh-calls.log" && echo yes || echo no)"
check "the pushed branch carries no workflow files (incl. upstream-added ones)" yes \
  "$(git -C "$WORK/repo" fetch -q origin && [ -z "$(git -C "$WORK/repo" diff --name-only origin/main origin/sync/upstream-8.26.3 -- .github/workflows/)" ] && echo yes || echo no)"

# 6. THE WORKFLOW ITSELF: 'Sync incomplete' and the artifact uploads must run
#    even when finalize exits 1 (otherwise the error and the evidence vanish).
WF="$DIR/.github/workflows/upstream-sync.yml"
check "the Sync incomplete step carries always()" yes \
  "$(LC_ALL=C grep -B1 -A1 "Sync incomplete" "$WF" | LC_ALL=C grep -q "always()" && echo yes || echo no)"
check "the workflow-patch artifact upload carries always()" yes \
  "$(LC_ALL=C grep -A3 "Upload deferred workflow patch" "$WF" | LC_ALL=C grep -q "always()" && echo yes || echo no)"
check "the Pi-session artifact upload carries always()" yes \
  "$(LC_ALL=C grep -A3 "Upload Pi session JSONL" "$WF" | LC_ALL=C grep -q "always()" && echo yes || echo no)"
check "the Push failed step carries always()" yes \
  "$(LC_ALL=C grep -A1 "Push failed" "$WF" | LC_ALL=C grep -q "always()" && echo yes || echo no)"
check "Push failed does not fire when finalize never ran" yes \
  "$(LC_ALL=C grep -A1 "Push failed" "$WF" | LC_ALL=C grep -q "finalize.outcome != 'skipped'" && echo yes || echo no)"
check "the Workflow files deferred step carries always()" yes \
  "$(LC_ALL=C grep -A1 "Workflow files deferred" "$WF" | LC_ALL=C grep -q "always()" && echo yes || echo no)"

if [ "$FAIL" -gt 0 ]; then echo "--- finalize log:"; cat "$WORK/finalize.log"; fi
echo "---"
echo "passed: $PASS  failed: $FAIL"
[ "$FAIL" -eq 0 ]
