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

# Modules that are part of the build, from settings.gradle.kts: `include(":a:b")` lines become
# repo-relative directories. Sources of modules excluded from the build (the unshipped
# automotive/tv/wear ones are kept in the tree but disabled) must not contribute a jar
# requirement: their suites never run, and seeding for them ships jars nothing consumes.
included_module_paths() {
  sed -n 's/^[[:space:]]*include(":\([^\"()]*\)")[[:space:]]*$/\1/p' "$ROOT/settings.gradle.kts" 2>/dev/null |
    sed 's/:/\//g' | sed "s|^|$ROOT/|" | sort -u
}

# A parse miss must not silently shrink the set: if the include list parses to nothing, or
# parses to fewer entries than the file declares (an include form this parser does not
# understand, e.g. include(":a", ":b")), the step fails instead of seeding a short list.
declared="$(grep -c 'include(' "$ROOT/settings.gradle.kts" 2>/dev/null || echo 0)"
parsed="$(included_module_paths | wc -l | tr -d ' ')"
if [ "$parsed" -eq 0 ] || [ "$parsed" -ne "$declared" ]; then
  echo "FAIL: settings.gradle.kts include parsing mismatch: declared $declared include line(s), parsed $parsed module(s) — extend derive-test-sdk-list.sh" >&2
  exit 1
fi

# The find predicate for INCLUDED modules' sources (bash 3.2: no associative arrays). Built once,
# used by the properties scan and the @Config scan below.
PRED_ARGS=()
first=1
while IFS= read -r mdir; do
  [ -n "$mdir" ] || continue
  if [ "$first" = 1 ]; then
    PRED_ARGS=( -path "$mdir/*" )
    first=0
  else
    PRED_ARGS+=( -o -path "$mdir/*" )
  fi
done < <(included_module_paths)

# The module defaults for suites with no robolectric.properties of their own: the phone
# targetSdkVersion, plus a variant pin (targetSdkVersionWear, ...) only when a module of that
# name is actually part of the build.
{
  base_target_sdk="$(sed -n 's/^[[:space:]]*set("targetSdkVersion", \([0-9][0-9]*\))$/\1/p' "$ROOT/dependencies.gradle.kts" 2>/dev/null | head -1)"
  # A missing base pin is not "no SDKs to seed": every suite without its own robolectric.properties
  # resolves to targetSdkVersion, so the list would silently lose that jar and the step would fail
  # later inside Robolectric, naming a missing SDK jar rather than the line that moved. Fail here,
  # where the cause is obvious.
  if [ -z "$base_target_sdk" ]; then
    echo "FAIL: no targetSdkVersion in dependencies.gradle.kts (expected set(\"targetSdkVersion\", N))" >&2
    exit 1
  fi
  echo "$base_target_sdk"
  sed -n 's/^[[:space:]]*set("targetSdkVersion\([A-Za-z]*\)", \([0-9][0-9]*\))$/\1 \2/p' "$ROOT/dependencies.gradle.kts" 2>/dev/null |
    while IFS= read -r variant; do
      vname="${variant%% *}"; vnum="${variant##* }"
      [ -n "$vname" ] || continue
      lname="$(echo "$vname" | tr 'A-Z' 'a-z')"
      if [ -d "$ROOT/$lname" ] && included_module_paths | grep -qxF "$ROOT/$lname"; then
        echo "$vnum"
      fi
    done
  # Per-suite pins, from INCLUDED modules only (same predicate as the @Config scan).
  if [ "$first" = 0 ]; then
    { find "$ROOT" \( "${PRED_ARGS[@]}" \) -name 'robolectric.properties' -not -path '*/.git/*' -not -path '*/build/*' -print0 2>/dev/null |
        xargs -0 grep -h '^sdk=[0-9]' 2>/dev/null || true; } | cut -d= -f2
  fi
  # Literal @Config pins: bracketed groups, numbers or VERSION_CODES names, possibly split
  # across lines (perl slurps each file whole). Only TEST source sets of INCLUDED modules are
  # scanned -- Robolectric pins cannot exist elsewhere, src/main would turn any production
  # variable named sdk into a red step, and an excluded module's suites never run. The
  # lookbehind keeps taskSdk/minSdk from matching; each element prints on its own line.
  COUNT=0
  if [ "$first" = 0 ]; then
    COUNT="$(find "$ROOT" \( "${PRED_ARGS[@]}" \) \( -path '*/src/test/*' -o -path '*/src/sharedTest/*' \) \( -name '*.kt' -o -name '*.java' \) -not -path '*/.git/*' -not -path '*/build/*' 2>/dev/null | wc -l | tr -d ' ')"
  fi
  if [ "$COUNT" -gt 0 ]; then
    # A @Config pin in a form this derivation does not parse (a scalar `sdk = 28`,
    # intArrayOf(...), a different spelling) would silently miss its jar, so it must fail the
    # step: every @Config group whose arguments set sdk must assign it an array -- `[..]` in
    # Kotlin, `{..}` in Java, since an annotation's array spelling follows the source language.
    find "$ROOT" \( "${PRED_ARGS[@]}" \) \( -path '*/src/test/*' -o -path '*/src/sharedTest/*' \) \( -name '*.kt' -o -name '*.java' \) -not -path '*/.git/*' -not -path '*/build/*' -print0 2>/dev/null |
      xargs -0 perl -0777 -ne '
        while (/@Config\s*(\((?:[^()]|(?1))*\))/g) {
          my $g = $1;
          if ($g =~ /(?<![A-Za-z_])sdk\s*=/ && $g !~ /(?<![A-Za-z_])sdk\s*=\s*[\[{]/) {
            print STDERR "FAIL: unparsed \@Config sdk form (need sdk = [..] or {..}) in $ARGV: $g\n";
            $bad = 1;
          }
        }
        END { exit 1 if $bad; }' || exit 1
    # Both source languages: an annotation's array spelling follows the source language, so a
    # Java suite's pin is just as real a jar requirement as a Kotlin one's.
    find "$ROOT" \( "${PRED_ARGS[@]}" \) \( -path '*/src/test/*' -o -path '*/src/sharedTest/*' \) \( -name '*.kt' -o -name '*.java' \) -not -path '*/.git/*' -not -path '*/build/*' -print0 2>/dev/null |
      xargs -0 perl -0777 -ne '
        while (/(?<![A-Za-z_])sdk\s*=\s*(?:\[([^\]]*)\]|\{([^}]*)\})/g) {
          print "$_\n" for split /\s*,\s*/, (defined $1 ? $1 : $2);
        }' |
      while IFS= read -r t; do emit "$t"; done
  fi
} | sort -un
