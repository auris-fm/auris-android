#!/bin/bash -eu
# TEMPORARY image audit for PR: provisioning + full frozen bundle install
# in the pinned image, no secrets. Lists every native-gem failure so the
# fix covers them all in one push. Removed before merge.
cd "$(dirname "$0")/../.."
. .buildkite/commands/auris-hosted-tools.sh
echo "--- audit: frozen bundle install"
bundle config set --local frozen true
if bundle install; then
  echo "--- audit: bundle install OK"
else
  rc=$?
  echo "--- audit: bundle install FAILED (rc=$rc); failed gems above"
  exit $rc
fi
