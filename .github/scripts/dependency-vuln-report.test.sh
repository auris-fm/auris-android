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
#   7. Alerts beyond the first page (per_page pagination) are counted too.
#   8. The workflow runs on a weekly schedule and reads security events only.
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
# exactly the JSON shape `gh api repos/OWNER/REPO/dependabot/alerts?state=open&per_page=100&page=N`
# returns (an array; empty when a page is past the end).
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

# 7. Pagination: the script must keep reading pages past an empty... actually past a FULL page.
# The seam is a directory of page files: DEPENDABOT_ALERTS_JSON points at page 1; page N is the
# same path with ".pageN" appended. Page 1 full (the seam returns 100 entries when it looks full)
# is hard to fake compactly, so the seam contract is: the script re-reads "$path.page2" when page
# 1 is non-empty, until a page is empty or an array shorter than the page size.
printf '[%s]\n' "$(json_alert 21 critical)" > "$WORK/page1.json"
printf '[%s]\n' "$(json_alert 22 critical)" > "$WORK/page1.json.page2"
printf '[]\n' > "$WORK/page1.json.page3"
OUT7="$(DEPENDABOT_ALERTS_JSON="$WORK/page1.json" DEPENDABOT_CRITICAL_BASELINE="$WORK/does-not-exist.txt" \
  bash "$SCRIPT" 2>&1)"
check_nonzero "7. criticals across pages fail" "$?"
echo "$OUT7" | grep -q "21" && echo "$OUT7" | grep -q "22" && ok "7a. both pages counted" || bad "7a. page 2 alert missed"

# 8. The workflow wiring: weekly schedule, security-events read, uses the script, fails on new criticals.
[ -f "$WF" ] && ok "8. workflow exists" || bad "8. workflow missing"
grep -q "cron:" "$WF" && ok "8a. scheduled" || bad "8a. no cron schedule"
grep -q "security-events: read" "$WF" && ok "8b. security-events read" || bad "8b. missing security-events: read"
grep -q "dependency-vuln-report.sh" "$WF" && ok "8c. runs the script" || bad "8c. script not wired"
[ -f "$BASE" ] && ok "8d. baseline file exists" || bad "8d. baseline file missing"

echo
echo "passed: $PASS failed: $FAIL"
[ "$FAIL" = 0 ]
