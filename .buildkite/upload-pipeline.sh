#!/bin/bash
# Upload-time source for the hosted Android pipeline.
#
# Buildkite's upload-from-source step points at this script (console setting), which emits
# pipeline.hosted.yml on stdout for `buildkite-agent pipeline upload`.
#
# IT NO LONGER ROUTES ANYTHING. It used to inject `agents: queue: auris-android-merge` on
# `gh-readonly-queue/*` branches, sending merge-queue builds to the Mac mini. Every step now
# carries a Docker plugin whose image and mounts exist only on the linux-la box, so a queue build
# there would fail on the first `docker` call -- and a merge queue that tests a different
# environment from the PR is not testing the PR. Merge-queue builds run on la-ci like everything
# else, and this script's only remaining job is to be the seam where routing would go.
#
# Kept as a script rather than pointed straight at the YAML because the console setting is the
# only place routing can be reintroduced, and a passthrough with a test is cheaper than an
# unwritten rule that nobody checks.

set -euo pipefail
DIR="$(cd "$(dirname "$0")" && pwd)"
cat "$DIR/pipeline.hosted.yml"
