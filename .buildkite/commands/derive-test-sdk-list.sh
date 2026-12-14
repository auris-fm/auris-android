#!/usr/bin/env bash
# Derive the android-all SDK set the all-module test step must seed.
#
# Robolectric resolves a different android-all-instrumented jar for every SDK any suite pins:
# robolectric.properties sdk= lines, literal @Config(sdk = [..]) entries (numbers or
# Build.VERSION_CODES names), and the targetSdkVersion default for unpinned suites. A missing jar
# is fetched by Robolectric at test time straight from Maven — the rate-limited egress the seeding
# exists to avoid — so the set must come from the tree, never a hardcoded list, and an unmapped
# name must FAIL rather than be skipped silently (a skipped SDK ships a step that waits on
# rate-limited egress mid-run).
#
# Usage: derive-test-sdk-list.sh [repo-root]   (default: .) — prints one SDK per line.
set -euo pipefail

ROOT="${1:-.}"

# Build.VERSION_CODES names seen in test pins. Extend on a compileSdk/targetSdk bump.
# Build.VERSION_CODES names seen in test pins. Extend on a compileSdk/targetSdk bump.
# A case statement, not an associative array: macOS ships bash 3.2 (no declare -A) and this
# script runs there — under /bin/bash an associative array dies with "unbound variable".
sdk_for_name() { # sdk_for_name <name> -> echo sdk level, or fail
  case "$1" in
    S) echo 31;;
    S_V2) echo 32;;
    TIRAMISU) echo 33;;
    UPSIDE_DOWN_CAKE) echo 34;;
    VANILLA_ICE_CREAM) echo 35;;
    BAKLAVA) echo 36;;
    *)
      echo "FAIL: @Config sdk name not in the mapping table: $1 — extend derive-test-sdk-list.sh" >&2
      exit 1;;
  esac
}

emit() { # emit <sdk-token>: number, mapped VERSION_CODES name, or a hard failure
  local t="$1" n
  t="${t//[[:space:]]/}"
  [ -n "$t" ] || return 0
  if [[ "$t" =~ ^[0-9]+$ ]]; then
    echo "$t"
    return
  fi
  t="${t##*.}" # strip any Build.VERSION_CODES. qualifier
  sdk_for_name "$t"
}

{
  # The module default for suites with no robolectric.properties of their own.
  sed -n 's/^[[:space:]]*set("targetSdkVersion", \([0-9][0-9]*\))$/\1/p' "$ROOT/dependencies.gradle.kts" | head -1
  # Per-suite pins.
  grep -rh '^sdk=[0-9]' --include='robolectric.properties' "$ROOT" 2>/dev/null || true
  # Literal test pins, one bracket group per line; numbers and VERSION_CODES names both allowed.
  grep -rhoE 'sdk *= *\[[^]]*\]' --include='*.kt' "$ROOT/app" "$ROOT/modules" 2>/dev/null || true
} | {
  while IFS= read -r line; do
    line="${line//[[:space:]]/}" # the emit-side trims cannot help before the brackets go
    line="${line#*sdk*=}"        # drop the 'sdk=' prefix from the @Config lines
    line="${line#\[}"             # drop a leading bracket (glob [ is a class, so escape it)
    line="${line%]}"             # drop a trailing bracket
    IFS=',' read -ra parts <<< "$line"
    for p in "${parts[@]}"; do
      emit "$p"
    done
  done
} | sort -un
