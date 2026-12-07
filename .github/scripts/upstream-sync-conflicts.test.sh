#!/usr/bin/env bash
# Control for the CONFLICTED-SYNC path: when the merge is left with unresolved
# conflicts (the 30 Nov failure: an empty Pi response, 26 seconds, no PR), the
# finalize step must PUSH the conflicted tree and OPEN A PR LISTING the
# conflicts, so a human has something to resolve. The workflow still exits 1 --
# a conflicted sync is not a finished sync -- but never silently.
#
# RED on the old finalize: it refused to push the branch when conflicts were
# unresolved, so no PR could exist at all.
set -u
DIR="$(cd "$(dirname "$0")/../.." && pwd)"
PASS=0; FAIL=0
check() {
  if [ "$2" = "$3" ]; then PASS=$((PASS+1)); echo "ok: $1";
  else FAIL=$((FAIL+1)); echo "FAIL: $1 (got '$3' want '$2')"; fi
}

WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

# --- fixture: origin (bare), a repo, a conflicting upstream branch ---------
git init -q --bare "$WORK/origin.git"
export GIT_AUTHOR_NAME=control GIT_AUTHOR_EMAIL=control@example.com
export GIT_COMMITTER_NAME="$GIT_AUTHOR_NAME" GIT_COMMITTER_EMAIL="$GIT_AUTHOR_EMAIL"
git clone -q "$WORK/origin.git" "$WORK/repo"
cd "$WORK/repo" || exit 1
printf 'base line\n' > base.txt
printf 'auris only\n' > auris.txt
git add . && git -c commit.gpgsign=false commit -qm "base"
git branch -M main && git push -q origin main

# upstream branch changes base.txt one way
git checkout -qb upstream-rel
printf 'upstream line\n' > base.txt
printf 'upstream new file\n' > upstream.txt
git add . && git -c commit.gpgsign=false commit -qm "upstream release 8.26.3"

# a worktree on the sync branch, like prepare leaves behind -- the merge
# runs IN THE WORKTREE and stays unresolved (the empty-Pi-response state)
git worktree add -q -b sync/upstream-8.26.3 "$WORK/wt" main
cd "$WORK/wt" || exit 1
printf 'auris line\n' > base.txt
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
  *"--method POST"*) cat >/dev/null; echo '{"number": 7}' ;;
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
exec /usr/bin/git "\${args[@]}"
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
OUT="$(cd "$WORK/repo" && env -u GH_TOKEN \
  GH_TOKEN=control-token \
  GITHUB_REPOSITORY=auris/auris-android \
  GITHUB_REPOSITORY_OWNER=auris \
  GITHUB_SERVER_URL=https://github.com \
  PATH="$WORK/bin:$PATH" \
  bash "$DIR/.github/scripts/upstream-sync-finalize.sh" 2>&1)"
RC=$?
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

if [ "$FAIL" -gt 0 ]; then echo "--- finalize log:"; cat "$WORK/finalize.log"; fi
echo "---"
echo "passed: $PASS  failed: $FAIL"
[ "$FAIL" -eq 0 ]
