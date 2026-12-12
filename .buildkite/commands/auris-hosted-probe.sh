#!/bin/bash -eu
# Hosted image inventory for the R2-move PR. Sourced provisioning is the
# SAME auris-hosted-tools.sh the R2 step runs; this adds only the
# inventory lines. TEMPORARY: removed before PR 185 merges.
cd "$(dirname "$0")/../.."
. .buildkite/commands/auris-hosted-tools.sh
set +e
echo "--- inventory"
rclone version 2>/dev/null | head -1 || echo "rclone: MISSING"
ruby -v 2>/dev/null || echo "ruby: MISSING"
bundle -v 2>/dev/null || echo "bundle: MISSING"
ruby -ropenssl -rpsych -rzlib -e 'puts :ok' 2>/dev/null || echo "native extensions: FAILED"
ls "$ANDROID_HOME/build-tools" 2>&1 | sed 's/^/  build-tools: /'
ls "$ANDROID_HOME/build-tools/36.0.0/apksigner" 2>/dev/null || echo "apksigner at pinned 36.0.0: MISSING"
"$ANDROID_HOME/build-tools/36.0.0/apksigner" --version 2>/dev/null | head -1
# needs mount-buildkite-agent: true on the step's plugin block; rc=100 on
# meta-data exists means the token works.
buildkite-agent --version 2>/dev/null || echo "buildkite-agent: MISSING"
buildkite-agent meta-data exists probe-key 2>/dev/null || echo "meta-data exists rc=$?"
