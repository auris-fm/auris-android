#!/usr/bin/env bash
# Fails a test step that went green having run no tests.
#
# A Gradle "BUILD SUCCESSFUL" says the task ran, not that any test executed inside it: an
# up-to-date task, a filter that matches nothing, or a module whose tests vanished from the
# source set all finish happily with zero results. The pipeline then reports green for a step
# that proved nothing -- which is how the app-unit-tests step passed on commits it never
# executed (builds 446 and 450).
#
# So the evidence is the JUnit XML Gradle writes, not the task outcome: every completed test
# becomes a <testcase> element under build/test-results/**. We count them for the modules the
# step was meant to cover and fail if there are none.
#
#   assert-tests-ran.sh <report-root> <description> [--not-before <sentinel>] [--exclude <path>]... [<path-filter>]...
#
# <report-root> is searched for **/TEST-*.xml (the repo root for a whole-tree step, a module
# directory for a single-module step). Each optional gradle-path-filter is a substring the XML
# path must contain (e.g. ":modules:services:voice" written as "/modules/services/voice"), so a
# step that covers one module is not satisfied by some other module's results.
#
# A missing report directory is zero tests, never a pass: silence is the failure this catches.
set -euo pipefail

count_cases() {
  local file="$1" n
  # A <testcase> whose only content is <skipped/> ran nothing; it must not count as evidence,
  # or a fully skipped suite certifies itself. Strip those (and only those -- a testcase that
  # carries a failure beside the skip still counts), then count what remains.
  #
  # THE FILE IS JOINED FIRST. sed works a line at a time, and Gradle writes a skipped case across
  # three lines (<testcase>, then <skipped/>, then </testcase>), so a per-line sed matches nothing
  # and a fully skipped suite still certifies itself. Joining also keeps the strip and the count
  # on the same joined text. Only newlines go -- tag-adjacent whitespace is handled by the class.
  n="$(tr '\n' ' ' < "$file" 2>/dev/null \
      | sed 's|<testcase[^>]*>[[:space:]]*<skipped/>[[:space:]]*</testcase>||g' 2>/dev/null \
      | grep -o '<testcase[ >]' | wc -l | tr -d ' ')" || n=0
  echo "${n:-0}"
}

# --print-count reports how many test cases one results file contributes, and exits. It exists so
# the test suite can assert on the counter the pipeline actually runs, rather than a copy of it
# that can drift. It reads one file and judges nothing.
if [ "${1:-}" = "--print-count" ]; then
  count_cases "${2:?--print-count needs a file}"
  exit 0
fi
ROOT="${1:?report root required}"
DESC="${2:?description required}"
shift 2

# REPORTS FROM AN EARLIER RUN ARE NOT EVIDENCE FOR THIS ONE. Gradle rewrites a test's XML only when
# that test task runs again; an up-to-date or skipped task leaves the previous run's file exactly
# where it was. On a machine with a persistent checkout that file can be from another commit, which
# is the same false green this guard exists to stop, one step removed.
#
# So the caller passes a sentinel written before its Gradle invocation (--not-before <file>), and
# only result files newer than it count. A sentinel rather than the script's own start time,
# because the steps run Gradle through a wrapper: the honest question is "written after this step
# began", and only the caller knows when that was.
# A step that covers everything BUT one module needs the complement of a filter, so an excluded
# path wins over any include -- otherwise "all modules except voice" would be satisfied by voice.
# Options are parsed in one loop, in any order: an earlier version read --not-before only straight
# after the description, so a step that wrote "--exclude X --not-before S" turned the sentinel into
# an include filter (BK 529's all-module step: green Gradle, zero tests counted), and a step that
# wrote "<path> --not-before S" it silently dropped the sentinel, leaving stale XML admissible
# exactly where the sentinel exists to refuse it. An unrecognised --* argument is a loud failure,
# not a path filter: BK 529's silent zero was a misplaced option that no one was told about.
includes=()
excludes=()
NOT_BEFORE=()
while [ "$#" -gt 0 ]; do
  case "$1" in
    --exclude) excludes+=("${2:?--exclude needs a path}"); shift 2 ;;
    --not-before) NOT_BEFORE=(-newer "${2:?--not-before needs a file}"); shift 2 ;;
    --*) echo "FAIL: unknown option $1" >&2; exit 1 ;;
    *) includes+=("$1"); shift ;;
  esac
done
if [ "${#NOT_BEFORE[@]}" -gt 0 ] && [ ! -e "${NOT_BEFORE[1]}" ]; then
  echo "FAIL: --not-before sentinel ${NOT_BEFORE[1]} does not exist, so $DESC cannot be judged" >&2
  exit 1
fi

matches_filters() {
  local xml="$1" f
  for f in ${excludes[@]+"${excludes[@]}"}; do
    case "$xml" in *"$f"*) return 1 ;; esac
  done
  if [ "${#includes[@]}" -gt 0 ]; then
    for f in "${includes[@]}"; do
      case "$xml" in *"$f"*) return 0 ;; esac
    done
    return 1
  fi
  return 0
}

if [ ! -d "$ROOT" ]; then
  echo "FAIL: no build output at $ROOT, so $DESC cannot have run" >&2
  exit 1
fi

# Count testcase open tags. grep counts matching LINES, and an XML file can hold several
# <testcase> elements on one line (and <testcase .../> self-closing ones), so count occurrences,
# not lines: -o prints each match on its own line.


total=0
files=0
while IFS= read -r xml; do
  [ -n "$xml" ] || continue
  matches_filters "$xml" || continue
  files=$((files + 1))
  total=$((total + $(count_cases "$xml")))
done < <(find "$ROOT" -type f -name 'TEST-*.xml' ${NOT_BEFORE[@]+"${NOT_BEFORE[@]}"} 2>/dev/null | sort)

if [ "$total" -eq 0 ]; then
  # Both streams: the message is the failure report, so it must survive a `2>/dev/null` in a
  # caller or a log capture that only keeps stdout.
  echo "FAIL: $DESC ran 0 tests (${files} result file(s) under $ROOT)"
  echo "FAIL: $DESC ran 0 tests (${files} result file(s) under $ROOT)" >&2
  if [ "${#includes[@]}" -gt 0 ]; then
    echo "      expected results for: ${includes[*]}"
    echo "      expected results for: ${includes[*]}" >&2
  fi
  echo "      a green step with no tests proves nothing; check the task was not skipped or filtered away"
  echo "      a green step with no tests proves nothing; check the task was not skipped or filtered away" >&2
  exit 1
fi

echo "--- $DESC: $total test case(s) in $files result file(s)"
