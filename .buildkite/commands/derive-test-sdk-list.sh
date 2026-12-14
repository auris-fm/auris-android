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
  # The module defaults for suites with no robolectric.properties of their own: the phone
  # targetSdkVersion plus the wear/automotive/tv variants, so a bump of any one of them moves
  # the jar requirement with it.
  sed -n 's/^[[:space:]]*set("targetSdkVersion[A-Za-z]*", \([0-9][0-9]*\))$/\1/p' "$ROOT/dependencies.gradle.kts" | sort -u
  # Per-suite pins.
  { grep -rh '^sdk=[0-9]' --include='robolectric.properties' "$ROOT" 2>/dev/null || true; } | cut -d= -f2
  # Literal @Config pins: bracketed groups, numbers or VERSION_CODES names, possibly split
  # across lines (perl slurps each file whole). Only TEST source sets are scanned -- Robolectric
  # pins cannot exist elsewhere, and scanning src/main would turn any production variable named
  # sdk into a red step. The scan covers the top-level automotive/, tv/ and wear/ modules and
  # app's sharedTest set alongside src/test. The lookbehind keeps taskSdk/minSdk from matching;
  # each element prints on its own line.
  COUNT="$(find "$ROOT" \( -path '*/src/test/*' -o -path '*/src/sharedTest/*' \) \( -name '*.kt' -o -name '*.java' \) -not -path '*/.git/*' -not -path '*/build/*' 2>/dev/null | wc -l | tr -d ' ')"
  if [ "$COUNT" -gt 0 ]; then
    # A @Config pin in a form this derivation does not parse (Java-style scalar `sdk = 28`,
    # intArrayOf(...), a different spelling) would silently miss its jar, so it must fail the
    # step: every @Config group whose arguments set sdk must assign it a bracket group.
    find "$ROOT" \( -path '*/src/test/*' -o -path '*/src/sharedTest/*' \) \( -name '*.kt' -o -name '*.java' \) -not -path '*/.git/*' -not -path '*/build/*' -print0 2>/dev/null |
      xargs -0 perl -0777 -ne '
        while (/@Config\s*(\((?:[^()]|(?1))*\))/g) {
          my $g = $1;
          if ($g =~ /(?<![A-Za-z_])sdk\s*=/ && $g !~ /(?<![A-Za-z_])sdk\s*=\s*\[/) {
            print STDERR "FAIL: unparsed \@Config sdk form (need sdk = [..]) in $ARGV: $g\n";
            $bad = 1;
          }
        }
        END { exit 1 if $bad; }' || exit 1
    find "$ROOT" \( -path '*/src/test/*' -o -path '*/src/sharedTest/*' \) -name '*.kt' -not -path '*/.git/*' -not -path '*/build/*' -print0 2>/dev/null |
      xargs -0 perl -0777 -ne '
        while (/(?<![A-Za-z_])sdk\s*=\s*\[([^\]]*)\]/g) {
          print "$_\n" for split /\s*,\s*/, $1;
        }' |
      while IFS= read -r t; do emit "$t"; done
  fi
} | sort -un
