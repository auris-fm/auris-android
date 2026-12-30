#!/usr/bin/env bash
# Controls for the base-commit choice the security audit runs on.
#
# Each case builds a real throwaway repository of the shape the pull-request event produces
# and runs the real script, with a stand-in audit that records the base it was handed.
# Nothing here needs the scanners.
set -uo pipefail

DIR="$(cd "$(dirname "$0")/../.." && pwd)"
SCRIPT="$DIR/.github/scripts/security-audit-base.sh"
PASS=0; FAIL=0
ok()  { echo "ok: $1"; PASS=$((PASS + 1)); }
bad() { echo "FAIL: $1"; FAIL=$((FAIL + 1)); }
check_zero()    { if [ "$2" = 0 ]; then ok "$1"; else bad "$1 (exit $2)"; fi; }
check_nonzero() { if [ "$2" != 0 ]; then ok "$1"; else bad "$1 (unexpectedly succeeded)"; fi; }

[ -x "$SCRIPT" ] || { echo "FAIL: $SCRIPT missing or not executable"; exit 1; }
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

# A stand-in for the audit itself: records the base it was given, so the assertion is on what the
# script DID, not on what it printed. Installed beside a copy of the script under test.
install_probe() { # install_probe <sandbox>
  local s="$1"
  mkdir -p "$s/.github/scripts"
  cp "$SCRIPT" "$s/.github/scripts/security-audit-base.sh"
  cat > "$s/.github/scripts/security-audit.sh" <<'PROBE'
#!/usr/bin/env bash
printf '%s\n' "$2" > "$AUDIT_BASE_FILE"
printf '%s\n' "$1" > "$AUDIT_MODE_FILE"
exit 0
PROBE
  chmod +x "$s/.github/scripts/security-audit.sh"
}

# A pull-request repository: a base commit, a branch commit, and the no-ff merge of the two.
make_repo() { # make_repo <dir>
  local r="$1"
  mkdir -p "$r"
  (
    cd "$r"
    git init -q -b main
    git config user.email t@t; git config user.name t; git config commit.gpgsign false
    echo base > f; git add f; git commit -qm base
    git checkout -q -b topic
    echo topic > g; git add g; git commit -qm topic
    git checkout -q main
    echo main2 > h; git add h; git commit -qm main2
    git merge -q --no-ff topic -m "merge result"
  )
}

# THE PULL-REQUEST PATH: a merge result, base is HEAD^1.
S="$WORK/sandbox"; install_probe "$S"
R="$WORK/repo-merge"; make_repo "$R"
PARENT="$(cd "$R" && git rev-parse 'HEAD^1')"
( cd "$R" && AUDIT_BASE_FILE="$WORK/pr-base" AUDIT_MODE_FILE="$WORK/pr-mode" \
    bash "$S/.github/scripts/security-audit-base.sh" ) > "$WORK/pr.out" 2>&1
check_zero "a pull request's merge result still audits" $?
# The script hands the audit the EXPRESSION `HEAD^1`, which the audit resolves in the same
# checkout; assert on what that expression names, not on the literal string.
PR_RECORDED="$(cat "$WORK/pr-base" 2>/dev/null)"
PR_RESOLVED="$(cd "$R" && git rev-parse --verify --quiet "$PR_RECORDED" 2>/dev/null)"
[ -n "$PR_RESOLVED" ] && [ "$PR_RESOLVED" = "$PARENT" ] \
  && ok "the pull-request base still resolves to HEAD^1" \
  || bad "pull-request base changed: '$PR_RECORDED' -> '$PR_RESOLVED', expected '$PARENT'"

# A NON-MERGE COMMIT ON THE PULL-REQUEST PATH STILL FAILS CLOSED: without the second parent
# the range would silently narrow to the last commit.
R2="$WORK/repo-linear"; mkdir -p "$R2"; ( cd "$R2"
  git init -q -b main; git config user.email t@t; git config user.name t; git config commit.gpgsign false
  echo base > f; git add f; git commit -qm base
  echo queued > g; git add g; git commit -qm "queued change" )
( cd "$R2" && AUDIT_BASE_FILE="$WORK/nomerge-base" AUDIT_MODE_FILE="$WORK/nomerge-mode" \
    bash "$S/.github/scripts/security-audit-base.sh" ) > "$WORK/nomerge.out" 2>&1
check_nonzero "a linear commit with no named base fails closed" $?
grep -q "merge commit" "$WORK/nomerge.out" && ok "the failure names the checkout shape" || bad "unclear failure: $(tail -1 "$WORK/nomerge.out")"
[ ! -e "$WORK/nomerge-base" ] && ok "the audit never ran on the wrong range" || bad "the audit ran despite the bad shape"

# THE WORKFLOW ACTUALLY CALLS THIS SCRIPT on pull requests. A correct script nothing
# invokes is no fix, and a workflow that still names the queue base is stale.
ruby -ryaml - "$DIR/.github/workflows/security-audit.yml" <<'RUBY'
  wf = YAML.load_file(ARGV[0])
  on = wf["on"] || wf[true]
  abort "workflow does not run on pull_request" unless on.key?("pull_request")
  abort "workflow still listens to merge_group" if on.key?("merge_group")
  job = wf["jobs"]["pull-request"]
  step = job["steps"].find { |s| s["run"].to_s.include?("security-audit-base.sh") }
  abort "no step runs the base-choice script" unless step
  abort "the step still passes merge_group.base_sha" if step["env"].to_s.include?("merge_group.base_sha")
  body = job["steps"].map { |s| s["run"].to_s }.join("\n")
  abort "the workflow still demands a second parent inline" if body.include?("HEAD^2") && !body.include?("HEAD^1")
  puts "pull requests reach the script"
RUBY
check_zero "the workflow calls the script on pull requests" $?

echo "$PASS passed, $FAIL failed"
[ "$FAIL" = 0 ]
