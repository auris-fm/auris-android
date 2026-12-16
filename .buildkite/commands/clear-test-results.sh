#!/usr/bin/env bash
# Delete JUnit reports left by an earlier run, so a step's evidence can only be its own.
#
# The guard (`assert-tests-ran.sh`) refuses reports older than the step's start sentinel, which
# is enough on a fresh checkout. It is not enough on a warm one: retrying the same commit on the
# same agent leaves every test task up to date, Gradle executes nothing, and the previous run's
# XML is the newest thing on disk — a guard reading it would certify a run that did not happen.
# Removing the reports first makes "no tests ran" mean exactly that.
#
# Usage: clear-test-results.sh <dir> [<dir>...]
set -euo pipefail

[ "$#" -gt 0 ] || { echo "FAIL: clear-test-results needs at least one directory" >&2; exit 1; }

cleared=0
for dir in "$@"; do
  # Delete the result FILES and keep the directories: Gradle writes into them without creating
  # parents, so removing the tree would turn "wrote nothing" into "could not write".
  while IFS= read -r results; do
    find "$results" -type f -delete 2>/dev/null || true
    cleared=$((cleared + 1))
  done < <(find "$dir" -type d -path '*/build/test-results/*' 2>/dev/null | sort -r || true)
done
echo "--- cleared $cleared test-result director(ies) before this run"
