#!/usr/bin/env bash
# Run the security audit over the pull request the step is for.
#
# The workflow runs this only on pull requests, which check out the MERGE RESULT: its first
# parent is the base branch tip, so diffing against `HEAD^1` covers the whole pull request.
# The second parent must exist: on any other commit `HEAD^1` is merely the previous commit,
# and the audit would cover only the last commit of the pull request while reporting
# success. A base that cannot be resolved stops the run rather than letting a scan of the
# wrong range read as clean.
set -Eeuo pipefail

DIR="$(cd "$(dirname "$0")" && pwd)"

# A pull request: the merge result, whose first parent is the base tip.
git rev-parse --verify --quiet 'HEAD^2' > /dev/null \
  || { echo "::error::Expected the pull request's merge commit to be checked out."; exit 2; }
exec "$DIR/security-audit.sh" pr 'HEAD^1'
