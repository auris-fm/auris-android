#!/bin/bash -eu

if "$(dirname "${BASH_SOURCE[0]}")/should-skip-job.sh" --job-type build; then
  exit 0
fi

"$(dirname "${BASH_SOURCE[0]}")/restore-cache.sh"

echo "--- :rubygems: Setting up Gems"

install_gems

echo "--- :closed_lock_with_key: Installing Secrets"

bundle exec fastlane run configure_apply

echo "--- ⚙️ Building release variant"

# No proxy strip here, unlike the AAB lane: this build sets
# -PskipSentryProguardMappingUpload=true, so nothing in it calls sentry-cli
# and the strip has nothing to fix. The strip stays scoped to the lane that
# needs direct egress.
./gradlew "$1:assembleRelease" -PskipSentryProguardMappingUpload=true
