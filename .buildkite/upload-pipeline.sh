#!/bin/bash
# Upload-time queue routing for the PR-test pipeline.
#
# Buildkite's upload-from-source step points at this script (console setting), which
# emits pipeline.hosted.yml on stdout for `buildkite-agent pipeline upload`. On a
# `gh-readonly-queue/*` merge-queue branch it injects an `agents: queue:
# auris-android-merge` override into every step, so a queued PR runs on the dedicated
# agent and never waits behind a long PR build on the single main-queue slot (GitHub
# drops queue entries that go quiet). Labels, keys and commands are untouched, so the
# commit statuses the merge-queue ruleset points at are identical on both queues.
# Steps without their own agents inherit the file's top-level default; the injected
# block overrides it. Only a stdlib python3 is used, no PyYAML.

set -euo pipefail
command -v python3 >/dev/null || { echo "python3 required for upload-pipeline.sh" >&2; exit 1; }
DIR="$(cd "$(dirname "$0")" && pwd)"
BRANCH="${BUILDKITE_BRANCH:-}"

exec python3 - "$BRANCH" "$DIR/pipeline.hosted.yml" <<'PY'
import re, sys

branch, path = sys.argv[1], sys.argv[2]
merge = re.match(r"^gh-readonly-queue/", branch) is not None

with open(path) as f:
    for line in f:
        sys.stdout.write(line)
        if merge and re.match(r"^  - label: ", line):
            sys.stdout.write("    agents:\n      queue: auris-android-merge\n")
PY
