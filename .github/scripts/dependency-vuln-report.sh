#!/bin/bash
# Weekly dependency-vulnerability report over the repository's OPEN Dependabot alerts.
#
# Same shape as the Go server's govulncheck: it fails on news, not on a diff. Every open alert
# is reported as a per-severity count; the job FAILS only when an open CRITICAL alert is not
# in the baseline file `.github/dependabot-critical-baseline.txt`. A critical lands in that
# file deliberately -- by merging a commit that adds its alert number -- so "new critical"
# always means a human decided the previous run was answered.
#
# Inputs (both overridable for the controls):
#   DEPENDABOT_ALERTS_JSON        path to a JSON file shaped like the API page
#                                 `gh api repos/$REPO/dependabot/alerts?state=open&per_page=100&page=N`
#                                 (an array; pages past the end are `[]`). When unset the script
#                                 fetches the pages itself with `gh`. When page 1 is non-empty the
#                                 script keeps fetching `<path>.page2`, `<path>.page3`, ... until a
#                                 page is empty -- the same contract for the seam and the live fetch.
#   DEPENDABOT_CRITICAL_BASELINE  path to the baseline file (default: the repo's).
#
# The Dependabot alerts REST API needs `security-events: read` on the workflow's GITHUB_TOKEN;
# nothing else in the repository uses that permission.
set -u

REPO_DIR="$(cd "$(dirname "$0")/../.." && pwd)"
BASELINE="${DEPENDABOT_CRITICAL_BASELINE:-$REPO_DIR/.github/dependabot-critical-baseline.txt}"

die() { echo "FAIL: $*" >&2; exit 1; }

command -v jq >/dev/null 2>&1 || die "jq required"

# Collect every page into one array file.
PAGES="$(mktemp -d)"
trap 'rm -rf "$PAGES"' EXIT
ALL="$PAGES/all.json"; printf '[]\n' > "$ALL"

if [ -n "${DEPENDABOT_ALERTS_JSON:-}" ]; then
  SEAM="$DEPENDABOT_ALERTS_JSON"
  PAGE="$SEAM"
  N=1
  while [ -f "$PAGE" ]; do
    jq -s 'add' "$ALL" "$PAGE" > "$PAGES/next.json" || die "unparseable alerts page: $PAGE"
    mv "$PAGES/next.json" "$ALL"
    COUNT="$(jq 'length' "$PAGE")"
    [ "$COUNT" -gt 0 ] || break
    N=$((N+1))
    PAGE="$SEAM.page$N"
  done
else
  [ -n "${GITHUB_REPOSITORY:-}" ] || die "GITHUB_REPOSITORY is not set and no alerts file given"
  # gh --paginate emits one JSON document per page back-to-back; slurp them into one array.
  # (The API rejects explicit `page=` parameters from gh, so automatic pagination it is.)
  gh api --paginate "repos/$GITHUB_REPOSITORY/dependabot/alerts?state=open&per_page=100" \
    | jq -s 'add' > "$ALL" || die "gh api failed"
fi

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
