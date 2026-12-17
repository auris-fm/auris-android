#!/usr/bin/env bash
# Each variant's packaged build reports its identity from the artifact
# (docs/specs/build-variants.md, Tests): the app ID from the binary manifest and the
# home-screen name from the resource table, both read exactly with bundletool — a
# substring check would let fm.auris.debug pass as fm.auris.
#
#   release-variant-check.sh <bundle.aab> <expected-app-id> <expected-name> [forbidden-name]
#
# Tests override the bundletool invocation with BUNDLETOOL_BIN=<stub>.
# Exit 0 = every identity value matches exactly. Exit 1 = a mismatch or a missing artifact.
set -euo pipefail

AAB="${1:-}"; WANT_ID="${2:-}"; WANT_NAME="${3:-}"; FORBIDDEN_NAME="${4:-}"
[ -n "$AAB" ] && [ -n "$WANT_ID" ] && [ -n "$WANT_NAME" ] || { echo "usage: $0 <aab> <app-id> <name> [forbidden-name]" >&2; exit 1; }
[ -f "$AAB" ] || { echo "FAIL: no artifact at $AAB" >&2; exit 1; }

if [ -n "${BUNDLETOOL_BIN:-}" ]; then
  run_bundletool() { "$BUNDLETOOL_BIN" "$@"; }
else
  # The pinned self-contained release jar (same shape as auris-hosted-tools.sh's
  # pinned rclone): downloaded once, verified against this hash, run with java -jar.
  # No dependency on what AGP left in the local Gradle cache.
  BUNDLETOOL_VERSION="1.18.3"
  BUNDLETOOL_SHA256="a099cfa1543f55593bc2ed16a70a7c67fe54b1747bb7301f37fdfd6d91028e29"
  JAR="${TMPDIR:-/tmp}/bundletool-all-${BUNDLETOOL_VERSION}.jar"
  sha_of() { (command -v sha256sum >/dev/null 2>&1 && sha256sum || shasum -a 256) < "$1" | awk '{print $1}'; }
  # Verify on EVERY run: a cached copy can be a partial or tampered file from
  # another job on the same agent, so the download alone is never trusted.
  if [ ! -f "$JAR" ] || [ "$(sha_of "$JAR")" != "$BUNDLETOOL_SHA256" ]; then
    rm -f "$JAR"
    curl --fail --silent --show-error --retry 3 --retry-delay 5 --location -o "$JAR" \
      "https://github.com/google/bundletool/releases/download/${BUNDLETOOL_VERSION}/bundletool-all-${BUNDLETOOL_VERSION}.jar" \
      || { echo "FAIL: could not download bundletool ${BUNDLETOOL_VERSION}" >&2; rm -f "$JAR"; exit 1; }
    GOT_SHA="$(sha_of "$JAR")"
    if [ "$GOT_SHA" != "$BUNDLETOOL_SHA256" ]; then
      echo "FAIL: bundletool jar failed the checksum; check the pin in $0" >&2
      rm -f "$JAR"; exit 1
    fi
  fi
  run_bundletool() { java -jar "$JAR" "$@"; }
fi

MANIFEST="$(mktemp)"; RESOURCES="$(mktemp)"
trap 'rm -f "$MANIFEST" "$RESOURCES"' EXIT

# Exact values: the manifest's package attribute, and the app_name default resource.
run_bundletool dump manifest --bundle "$AAB" --xpath /manifest/@package > "$MANIFEST"
run_bundletool dump resources --bundle "$AAB" --resource string/app_name --values > "$RESOURCES"

# The resource dump prints one `- [STR] "value"` line per config; take the (default)
# one so a locale override can never stand in for the home-screen name.
VALUE="$(sed -n 's/^\t(default) - \[STR\] "\(.*\)"$/\1/p' "$RESOURCES" | head -1)"
[ -n "$VALUE" ] || { echo "FAIL: no default app_name value in the resource dump" >&2; exit 1; }

FAILURES=()
[ "$(cat "$MANIFEST")" = "$WANT_ID" ] || FAILURES+=("app id is '$(cat "$MANIFEST")', expected '$WANT_ID'")
[ "$VALUE" = "$WANT_NAME" ] || FAILURES+=("app name is '$VALUE', expected '$WANT_NAME'")
if [ -n "$FORBIDDEN_NAME" ]; then
  grep -Fq "$FORBIDDEN_NAME" "$MANIFEST" && FAILURES+=("forbidden name '$FORBIDDEN_NAME' appears in the manifest")
  grep -Fq "$FORBIDDEN_NAME" "$RESOURCES" && FAILURES+=("forbidden name '$FORBIDDEN_NAME' appears in the resources")
fi

if [ "${#FAILURES[@]}" -gt 0 ]; then
  for f in "${FAILURES[@]}"; do echo "FAIL: $f" >&2; done
  exit 1
fi
echo "variant identity ok: $(cat "$MANIFEST") / $VALUE"
