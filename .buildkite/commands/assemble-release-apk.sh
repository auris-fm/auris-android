#!/bin/bash -eu

<<<<<<< HEAD
# Auris is MOBILE ONLY: automotive, wear and TV are never built,
# so the script accepts only the app module and the per-form-factor Gradle
# properties are gone.
APP="${1:?Expected the app module: app}"
if [ "$APP" != "app" ]; then
  echo "Unsupported app module: $APP (Auris builds the app module only)" >&2
  exit 1
fi
GRADLE_PROPERTIES=(-PskipSentryProguardMappingUpload=true)
=======
APP="${1:?Expected an app module: app, automotive, wear, or tv}"
GRADLE_PROPERTIES=(-PskipSentryProguardMappingUpload=true)
case "$APP" in
  app) ;;
  automotive) GRADLE_PROPERTIES+=(-PIS_AUTOMOTIVE_BUILD=true) ;;
  wear) GRADLE_PROPERTIES+=(-PIS_WEAR_BUILD=true) ;;
  tv) GRADLE_PROPERTIES+=(-PIS_TV_BUILD=true) ;;
  *) echo "Unsupported app module: $APP" >&2; exit 1 ;;
esac
>>>>>>> b6aa1e604680ac6330a92d12d46e063d6f2f4993

if "$(dirname "${BASH_SOURCE[0]}")/should-skip-job.sh" --job-type "$APP-build"; then
  exit 0
fi

"$(dirname "${BASH_SOURCE[0]}")/restore-cache.sh"

echo "--- :rubygems: Setting up Gems"

install_gems

echo "--- :closed_lock_with_key: Installing Secrets"

bundle exec fastlane run configure_apply

echo "--- ⚙️ Building release variant"

<<<<<<< HEAD
# No proxy strip here, unlike the AAB lane: this build sets
# -PskipSentryProguardMappingUpload=true, so nothing in it calls sentry-cli
# and the strip has nothing to fix. The strip stays scoped to the lane that
# needs direct egress.
=======
>>>>>>> b6aa1e604680ac6330a92d12d46e063d6f2f4993
./gradlew "$APP:assembleRelease" "${GRADLE_PROPERTIES[@]}"
