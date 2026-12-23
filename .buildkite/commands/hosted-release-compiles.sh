#!/bin/bash
# Compile every module's release-variant Kotlin source set for the PR-test pipeline.
#
# WHY: Android CI never compiled the release variant, so a release-only source-set break
# merged silently (PR 221 left a dangling `@Binds @IntoSet` in the analytics release
# module; main's release build was red with every PR check green). This step compiles
# exactly the modules that HAVE a `src/release/kotlin` source set — discovered here, not
# listed, so a module gaining one is covered without touching the pipeline.
#
# The app module is NOT compiled: its release source set carries no Kotlin (manifest
# only), and the app's google-services plugin needs the release google-services.json,
# which only the release jobs hold. Module release Kotlin is where the class of break
# lives.
#
# discovery failure is a HARD FAIL: a glob that silently finds nothing would check
# nothing (the PR 214 vacuous-guard trap).
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="${RELEASE_COMPILES_ROOT:-$SCRIPT_DIR/../..}"
GRADLE="${RELEASE_COMPILES_GRADLE:-$SCRIPT_DIR/hosted-gradle.sh}"

TASKS=()
while IFS= read -r dir; do
  rel="${dir#"$ROOT"/}"; rel="${rel%/src/release/kotlin}"
  TASKS+=(":${rel//\//:}:compileReleaseKotlin")
done < <(find "$ROOT" -type d -path "*/src/release/kotlin" -not -path "*/build/*" | sort)

if [ "${#TASKS[@]}" -eq 0 ]; then
  echo "FAIL: no module has a src/release/kotlin source set; either the discovery glob" >&2
  echo "FAIL: broke (check the find above against the repo layout) or the release source" >&2
  echo "FAIL: sets were removed — in both cases this step must not pass vacuously." >&2
  exit 1
fi

echo "release-compiles: ${TASKS[*]}"
exec "$GRADLE" "${TASKS[@]}"
