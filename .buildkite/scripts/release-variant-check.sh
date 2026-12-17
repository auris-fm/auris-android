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

# The pinned runtime for bundletool 1.18.x. guava must stay 33.6.0-jre: newer versions
# break DumpCommand (Predicates/ImmutableMap method drift). If a pin rots, the dump
# below fails loudly and this list is what to update.
resolve_jar() { # <artifact-path-under-caches> <glob>
  local jar
  jar="$(find "${GRADLE_USER_HOME:-$HOME/.gradle}/caches/modules-2/files-2.1/$1" -name "$2" 2>/dev/null | sort | tail -1)"
  [ -n "$jar" ] || { echo "FAIL: bundletool runtime jar not found: $1/$2 — update the pins in $0" >&2; exit 1; }
  printf '%s' "$jar"
}

if [ -n "${BUNDLETOOL_BIN:-}" ]; then
  run_bundletool() { "$BUNDLETOOL_BIN" "$@"; }
else
  BT="$(resolve_jar com.android.tools.build/bundletool 'bundletool-*.jar')"
  PJ="$(resolve_jar com.google.protobuf/protobuf-java 'protobuf-java-3.25.*.jar')"
  GV="$(resolve_jar com.google.guava/guava 'guava-33.6.0-jre.jar')"
  FA="$(resolve_jar com.google.guava/failureaccess 'failureaccess-*.jar')"
  JS="$(resolve_jar org.bitbucket.b_c/jose4j 'jose4j-*.jar')"
  AP="$(resolve_jar com.android.tools.build/aapt2-proto 'aapt2-proto-*.jar')"
  run_bundletool() {
    java -cp "$BT:$PJ:$GV:$FA:$JS:$AP" com.android.tools.build.bundletool.BundleToolMain "$@"
  }
fi

MANIFEST="$(mktemp)"; RESOURCES="$(mktemp)"
trap 'rm -f "$MANIFEST" "$RESOURCES"' EXIT

# Exact values: the manifest's package attribute, and the app_name default resource.
run_bundletool dump manifest --bundle "$AAB" --xpath /manifest/@package > "$MANIFEST"
run_bundletool dump resources --bundle "$AAB" --resource string/app_name --values > "$RESOURCES"

# The resource dump prints each config's value as `- [STR] "value"`; take the default.
VALUE="$(sed -n 's/^.*\[STR\] "\(.*\)"$/\1/p' "$RESOURCES" | head -1)"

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
