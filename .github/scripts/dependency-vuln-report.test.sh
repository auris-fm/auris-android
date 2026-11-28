#!/bin/bash
# Controls for the weekly dependency-vulnerability report. Each drives the REAL script with a
# fake alerts feed on disk, so no test depends on the Dependabot API being reachable.
#
# The claims:
#   1. Open critical alerts whose numbers are in the baseline file do NOT fail the report.
#   2. An open critical alert NOT in the baseline fails the report (exit nonzero) and names it.
#   3. High-severity alerts never fail the report; they are reported as counts.
#   4. Zero alerts is a clean pass.
#   5. A missing baseline file with critical alerts present fails closed (every critical is new).
#   6. The script prints one counts line per severity it saw.
#   7. A failing `gh` fetch fails the report (a failed read must never masquerade as "no alerts").
#   8. A fetched payload that is not a JSON array fails the report.
#   9. The workflow runs on a weekly schedule and holds vulnerability-alerts: read.
set -u
DIR="$(cd "$(dirname "$0")/../.." && pwd)"
SCRIPT="$DIR/.github/scripts/dependency-vuln-report.sh"
WF="$DIR/.github/workflows/dependency-vuln-report.yml"
BASE="$DIR/.github/dependabot-critical-baseline.txt"
PASS=0; FAIL=0
ok()   { PASS=$((PASS+1)); echo "ok: $1"; }
bad()  { FAIL=$((FAIL+1)); echo "FAIL: $1"; }
check_zero()    { if [ "$2" = 0 ];    then ok "$1"; else bad "$1 (exit $2)"; fi; }
check_nonzero() { if [ "$2" != 0 ];   then ok "$1"; else bad "$1 (unexpectedly succeeded)"; fi; }

[ -x "$SCRIPT" ] || { echo "FAIL: $SCRIPT missing or not executable"; exit 1; }

WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

# The seam: the script reads its alerts from the file named by DEPENDABOT_ALERTS_JSON when set,
# exactly the document `gh api --paginate repos/OWNER/REPO/dependabot/alerts?state=open&per_page=100`
# emits (one JSON array; the API returns `[]` when there are no open alerts).
json_alert() { # number severity
  printf '{"number": %s, "security_advisory": {"severity": "%s", "ghsa_id": "GHSA-test-0000"}, "dependency": {"manifest_path": "gradle/libs.versions.toml", "package": {"name": "com.example:thing"}}}' "$1" "$2"
}

# 1. Known criticals are baselined and pass.
printf '5\n# comment lines are allowed\n7\n' > "$WORK/baseline-known.txt"
printf '[%s, %s]\n' "$(json_alert 5 critical)" "$(json_alert 9 high)" > "$WORK/known.json"
DEPENDABOT_ALERTS_JSON="$WORK/known.json" DEPENDABOT_CRITICAL_BASELINE="$WORK/baseline-known.txt" \
  bash "$SCRIPT" > "$WORK/out1.txt" 2>&1
check_zero "1. baselined critical + high passes" "$?"
grep -q "critical" "$WORK/out1.txt" && ok "1a. counts line printed" || bad "1a. no counts line"

# 2. A new critical fails and is named.
printf '[%s]\n' "$(json_alert 12 critical)" > "$WORK/newcritical.json"
OUT="$(DEPENDABOT_ALERTS_JSON="$WORK/newcritical.json" DEPENDABOT_CRITICAL_BASELINE="$WORK/baseline-known.txt" \
  bash "$SCRIPT" 2>&1)"
check_nonzero "2. new critical fails" "$?"
echo "$OUT" | grep -q "12" && ok "2a. new critical named in output" || bad "2a. alert number not named"

# 3. High-only never fails.
printf '[%s, %s]\n' "$(json_alert 3 high)" "$(json_alert 4 medium)" > "$WORK/highonly.json"
DEPENDABOT_ALERTS_JSON="$WORK/highonly.json" DEPENDABOT_CRITICAL_BASELINE="$WORK/baseline-known.txt" \
  bash "$SCRIPT" > /dev/null 2>&1
check_zero "3. high/medium only passes" "$?"

# 4. Zero alerts is a clean pass.
printf '[]\n' > "$WORK/none.json"
DEPENDABOT_ALERTS_JSON="$WORK/none.json" DEPENDABOT_CRITICAL_BASELINE="$WORK/baseline-known.txt" \
  bash "$SCRIPT" > /dev/null 2>&1
check_zero "4. zero alerts passes" "$?"

# 5. Missing baseline + criticals fails closed.
printf '[%s]\n' "$(json_alert 5 critical)" > "$WORK/crit5.json"
DEPENDABOT_ALERTS_JSON="$WORK/crit5.json" DEPENDABOT_CRITICAL_BASELINE="$WORK/does-not-exist.txt" \
  bash "$SCRIPT" > /dev/null 2>&1
check_nonzero "5. missing baseline fails closed on criticals" "$?"
DEPENDABOT_ALERTS_JSON="$WORK/none.json" DEPENDABOT_CRITICAL_BASELINE="$WORK/does-not-exist.txt" \
  bash "$SCRIPT" > /dev/null 2>&1
check_zero "5a. missing baseline passes when no criticals" "$?"

# 6. One counts line per severity seen.
OUT6="$(DEPENDABOT_ALERTS_JSON="$WORK/known.json" DEPENDABOT_CRITICAL_BASELINE="$WORK/baseline-known.txt" \
  bash "$SCRIPT" 2>&1)"
echo "$OUT6" | grep -qE "critical: 1" && ok "6a. critical count" || bad "6a. critical count missing"
echo "$OUT6" | grep -qE "high: 1" && ok "6b. high count" || bad "6b. high count missing"

# 7. A failing `gh` fetch fails the report. The fake gh always exits 1; the script must not
# turn that into "no alerts" and pass. (jq -s 'add' on empty input prints null and exits 0,
# which is exactly the trap this control pins.)
mkdir -p "$WORK/fakebin"
printf '#!/bin/bash\nexit 1\n' > "$WORK/fakebin/gh"
chmod +x "$WORK/fakebin/gh"
DEPENDABOT_ALERTS_JSON="" DEPENDABOT_CRITICAL_BASELINE="$WORK/baseline-known.txt" \
  GITHUB_REPOSITORY="auris-fm/auris-android" PATH="$WORK/fakebin:$PATH" \
  bash "$SCRIPT" > /dev/null 2>&1
check_nonzero "7. failing gh fetch fails the report" "$?"

# 8. A fetched payload that is not a JSON array fails the report.
printf 'null\n' > "$WORK/notarray.json"
DEPENDABOT_ALERTS_JSON="$WORK/notarray.json" DEPENDABOT_CRITICAL_BASELINE="$WORK/baseline-known.txt" \
  bash "$SCRIPT" > /dev/null 2>&1
check_nonzero "8. non-array payload fails the report" "$?"

# 9. The workflow wiring: weekly schedule, vulnerability-alerts read, uses the script.
[ -f "$WF" ] && ok "9. workflow exists" || bad "9. workflow missing"
grep -q "cron:" "$WF" && ok "9a. scheduled" || bad "9a. no cron schedule"
grep -q "vulnerability-alerts: read" "$WF" && ok "9b. vulnerability-alerts read" || bad "9b. missing vulnerability-alerts: read"
grep -q "dependency-vuln-report.sh" "$WF" && ok "9c. runs the script" || bad "9c. script not wired"
[ -f "$BASE" ] && ok "9d. baseline file exists" || bad "9d. baseline file missing"

# The merge-queue rule: a schedule-only report never runs in the queue, so it must be in
# NOT_REQUIRED in the queue trigger control (it would otherwise be demanded a merge_group).
grep -q "dependency-vuln-report.yml" "$DIR/.github/scripts/merge-queue.test.sh" \
  && ok "9e. listed in NOT_REQUIRED" || bad "9e. missing from NOT_REQUIRED"

# The controls run in CI like every other script control.
grep -q "dependency-vuln-report.test.sh" "$DIR/.github/workflows/release-script-controls.yml" \
  && ok "9f. wired into release-script-controls" || bad "9f. not wired into release-script-controls"

echo
echo "passed: $PASS failed: $FAIL"
[ "$FAIL" = 0 ]
