#!/bin/bash
# Weekly dependency-vulnerability report over the repository's OPEN Dependabot alerts.
#
# Same shape as the Go server's govulncheck: it fails on news, not on a diff. Every open alert
# is reported as a per-severity count; the job FAILS only when an open CRITICAL alert is not
# in the baseline file `.github/dependabot-critical-baseline.txt`. A critical lands in that
# file deliberately -- by merging a commit that adds its alert number -- so "new critical"
# always means a human decided the previous run was answered.
#
# Inputs (the alerts feed is overridable for the controls):
#   DEPENDABOT_ALERTS_JSON        path to a JSON file shaped like the API document
#                                 `gh api --paginate repos/$REPO/dependabot/alerts?state=open&per_page=100`
#                                 (one JSON array; `[]` when there are no open alerts). When unset
#                                 the script fetches it live with `gh`.
#   DEPENDABOT_CRITICAL_BASELINE  path to the baseline file (default: the repo's).
#
# The Dependabot alerts REST API needs `vulnerability-alerts: read` on the workflow's
# GITHUB_TOKEN (security-events covers CODE SCANNING alerts only); nothing else in the
# repository uses that permission.
set -eu
set -o pipefail

REPO_DIR="$(cd "$(dirname "$0")/../.." && pwd)"
BASELINE="${DEPENDABOT_CRITICAL_BASELINE:-$REPO_DIR/.github/dependabot-critical-baseline.txt}"

die() { echo "FAIL: $*" >&2; exit 1; }

command -v jq >/dev/null 2>&1 || die "jq required"

# Collect the alerts into one array file.
PAGES="$(mktemp -d)"
trap 'rm -rf "$PAGES"' EXIT
ALL="$PAGES/all.json"

if [ -n "${DEPENDABOT_ALERTS_JSON:-}" ]; then
  cp "$DEPENDABOT_ALERTS_JSON" "$ALL"
else
  [ -n "${GITHUB_REPOSITORY:-}" ] || die "GITHUB_REPOSITORY is not set and no alerts file given"
  # gh --paginate emits one JSON document per page back-to-back; slurp them into one array.
  # (The API rejects explicit `page=` parameters from gh, so automatic pagination it is.)
  # Two failure modes must both fail the script: a failing `gh` (pipefail makes its exit
  # status survive the pipeline into jq), and a payload that is not a JSON array -- jq -s 'add'
  # turns empty input into `null` and exits 0, which would read as "no alerts" and stay green.
  gh api --paginate "repos/$GITHUB_REPOSITORY/dependabot/alerts?state=open&per_page=100" \
    | jq -s 'add' > "$ALL" || die "gh api failed"
fi
jq -e 'type == "array"' "$ALL" > /dev/null || die "alerts payload is not a JSON array"

# Per-severity counts, one line each.
jq -r 'group_by(.security_advisory.severity)[] | "\(.[0].security_advisory.severity): \(length)"' "$ALL" | sort

# Fail only on criticals the baseline does not already hold.
CRITICALS="$(mktemp)"
jq -r '.[] | select(.security_advisory.severity == "critical") | "\(.number)"' "$ALL" > "$CRITICALS"
[ -s "$CRITICALS" ] || exit 0

if [ ! -f "$BASELINE" ]; then
  echo "FAIL: critical alerts present but no baseline file at $BASELINE; every critical counts as new:" >&2
  sed 's/^/  alert /' "$CRITICALS" >&2
  exit 1
fi

NEW=0
while read -r NUM; do
  [ -n "$NUM" ] || continue
  if ! grep -qx "$NUM" "$BASELINE"; then
    echo "FAIL: new critical alert #$NUM is not in $BASELINE" >&2
    NEW=$((NEW+1))
  fi
done < "$CRITICALS"
[ "$NEW" = 0 ] || exit 1
echo "all critical alerts are baselined"
exit 0
