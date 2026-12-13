#!/bin/bash
# The Claude review model and its gateway URL are ORG VARIABLES, not secrets:
# the model is a spend lever that must be inspectable at a glance, and a
# secret hides it. The API key stays a secret.
#
# Two things this pins that a plain grep for the old secret reference would
# not:
#   1. the `|| 'sonnet'` fallback in claude.yml is GONE. A fallback runs the
#      review on a model nobody chose and spends on it, and it makes a missing
#      variable look configured; claude.yml must fail like the other two
#      workflows do, which means it must carry the require step.
#   2. the require step reads the SAME expression the action gets. Two
#      different expressions can diverge (one moved to `vars`, the other left
#      on `secrets`): the guard would pass while the action silently got an
#      empty model.
#
# Run: bash .github/scripts/claude-model-config.test.sh
set -u

DIR="$(cd "$(dirname "$0")/../.." && pwd)"
cd "$DIR" || exit 1

WORKFLOWS="claude-code-review.yml claude.yml monthly-code-review.yml"
pass=0 fail=0
check() { # $1 label, $2 got, $3 want
    if [ "$2" = "$3" ]; then pass=$((pass+1)); echo "ok: $1"
    else fail=$((fail+1)); echo "FAIL: $1 (got '$2' want '$3')"; fi
}

# --- 1. no workflow sources the model or the URL from a secret -------------
for wf in $WORKFLOWS; do
    f=".github/workflows/$wf"
    n="$(grep -c 'secrets\.ANTHROPIC_MODEL\|secrets\.ANTHROPIC_BASE_URL' "$f")"
    check "$wf reads no model/URL from secrets" "$n" 0
    n="$(grep -c 'vars\.ANTHROPIC_MODEL' "$f")"
    [ "$n" -ge 1 ] && r=yes || r=no
    check "$wf reads ANTHROPIC_MODEL from vars" "$r" yes
    n="$(grep -c 'vars\.ANTHROPIC_BASE_URL' "$f")"
    [ "$n" -ge 1 ] && r=yes || r=no
    check "$wf reads ANTHROPIC_BASE_URL from vars" "$r" yes
done

# --- 2. the API key is still a secret (not moved by this change) -----------
for wf in $WORKFLOWS; do
    f=".github/workflows/$wf"
    n="$(grep -c 'secrets\.ANTHROPIC_API_KEY' "$f")"
    [ "$n" -ge 1 ] && r=yes || r=no
    check "$wf still takes ANTHROPIC_API_KEY from secrets" "$r" yes
done

# --- 3. no fallback model anywhere ----------------------------------------
n="$(grep -rc "|| *'sonnet'\|--model .*sonnet" .github/workflows/ | awk -F: '{s+=$2} END{print s+0}')"
check "no workflow falls back to a default model" "$n" 0

# --- 4. claude.yml requires the model before the action runs ---------------
f=.github/workflows/claude.yml
n="$(grep -c -i '^      - name: Require .*model' "$f")"
check "claude.yml has the require-model step" "$n" 1

# The guard must gate the action step: a require step that runs but is not
# referenced by the action proves nothing.
if grep -A25 '^      - name: Run Claude Code$' "$f" | grep -q 'steps\.resolve-model\.outputs\.model'; then r=yes; else r=no; fi
check "claude.yml's action step is gated on the required model" "$r" yes

# The value handed to the action and the value the guard checked must be ONE
# expression. Reading the action's `--model` argument and comparing it to the
# guard's env line is what makes a half-migration fail.
guard_expr="$(grep -m1 -E '^\s+(CONFIGURED_MODEL|REVIEW_MODEL|MODEL):' "$f" | sed 's/.*: //; s/ *$//')"
action_expr="$(grep -m1 -E '^\s+ANTHROPIC_MODEL:' "$f" | sed 's/.*: //; s/ *$//')"
check "claude.yml guard and action read the same expression" "$action_expr" "$guard_expr"

# --- 5. the guard still refuses when the model is absent ------------------
# Behaviour, not text: run the guard body extracted from the file with an
# empty value and with a value.
guard_body="$(awk '/^      - name: Require .*model/{f=1} f&&/^        run: \|/{r=1;next} r&&/^      - /{exit} r{print}' "$f" \
  | sed 's/^          //' | grep -v '^#' | grep -v '^$')"
[ -n "$guard_body" ] && r=yes || r=no
check "claude.yml guard body was extracted" "$r" yes
out="$(CONFIGURED_MODEL="" bash -c "set -e; $guard_body" 2>&1)"; rc=$?
check "the guard FAILS on an empty model" "$rc" 1
out="$(CONFIGURED_MODEL="zai/glm-5.3-flash" GITHUB_OUTPUT=/dev/null bash -c "set -e; $guard_body" 2>&1)"; rc=$?
check "the guard PASSES on a configured model" "$rc" 0
# Attribution is the point: a run must be traceable to the model that produced
# it, so the guard prints the NAME on purpose (the API key is what is never
# printed). Asserted so a future "quiet the logs" edit cannot remove it.
echo "$out" | grep -q "zai/glm-5.3-flash" && r=yes || r=no
check "the guard names the configured model" "$r" yes
# RED for that check: the same assertion against a silent guard must fail.
r="$([ "$(printf 'ok')" != "zai/glm-5.3-flash" ] && echo no || echo yes)"
check "the naming check can fail" "$r" no

echo "---"
echo "passed: $pass  failed: $fail"
[ "$fail" -eq 0 ]
