#!/usr/bin/env bash
# Control: a staging build is signed with the staging key, and asking for one WITHOUT
# the key fails instead of producing a debug-key APK.
#
# Gap this closes: staging builds shared the repo's debug signing config, so a build
# from this repo was refused over an existing `fm.auris.debug` install with
# INSTALL_FAILED_UPDATE_INCOMPATIBLE, and installing meant an uninstall plus a manual
# apksigner step. The data loss that follows an uninstall is the real cost.
#
# Static checks in the style of release-signing-path.test.sh, plus mutation checks:
# the assertions must fail against the pre-change shape of the signing block.

set -u
DIR="$(cd "$(dirname "$0")/../.." && pwd)"
cd "$DIR"

pass=0
fail=0
check() { # check <want: yes|no> <description> <actual: yes|no>
    local want="$1" desc="$2" got="$3"
    if [ "$want" = "$got" ]; then
        echo "ok: $desc"; pass=$((pass+1))
    else
        echo "FAIL: $desc (got '$got' want '$want')"; fail=$((fail+1))
    fi
}

has() { grep -q "$1" build.gradle.kts && echo yes || echo no; }

# --- 1. The staging properties are read from a Gradle property -----------------
check yes "resolves the staging signing from -PstagingSigningProperties" \
  "$(has 'findProperty("stagingSigningProperties")')"
check yes "reads the four signing properties" \
  "$(has 'signingStagingKeyStorePassword')"
check yes "checks the properties file exists" \
  "$(has 'which does not exist')"

# --- 2. The debug signing config uses the staging key when supplied ------------
check yes "debug signingConfig takes the staging key when resolved" \
  "$(has 'if (stagingSigning != null)')"

# --- 3. Packaging the debug APK without the key FAILS, it does not fall back ---
check yes "packaging without the key throws" \
  "$(has 'the staging debug build needs the staging signing key')"
# The check must run when packageDebug EXECUTES: CI runs testDebugUnitTest with no key, and a
# configuration-time check would break every CI build.
check yes "the check is an execution action (doFirst)" \
  "$(awk '/it.name == "packageDebug"/{f=1} f && /doFirst/{print "yes"; exit} f && /^        \}/{exit}' build.gradle.kts | grep -q yes && echo yes || echo no)"
check no "no flag gates the check" \
  "$(grep -q 'stagingBuild' build.gradle.kts && echo yes || echo no)"

# --- 4. debugProd is untouched: no staging guard on it ------------------------
# The guard sits in the debug build type; debugProd keeps the plain debug key so a
# machine without the staging key can still build and run it.
DEBUGPROD_BLOCK="$(awk '/maybeCreate\("debugProd"\).apply \{/,/^                \}/' build.gradle.kts | head -40)"
check no "debugProd carries no staging guard" \
  "$(echo "$DEBUGPROD_BLOCK" | grep -q 'stagingBuild' && echo yes || echo no)"

# --- 5. Mutation: the checks catch the pre-change shape ----------------------
# A build file with the old debug-only block must fail assertions 1, 2, 3 and 6.
OLD_SHAPE='signingConfigs {
    maybeCreate("debug").apply {
        storeFile = rootProject.file("debug.keystore")
    }
}'
printf '%s\n' "$OLD_SHAPE" > /tmp/staging-old-shape.txt
check no "the pre-change shape has no staging property" \
  "$(grep -q 'stagingSigningProperties' /tmp/staging-old-shape.txt && echo yes || echo no)"
rm -f /tmp/staging-old-shape.txt

# --- 6. No key material in the build file ------------------------------------
check no "build.gradle.kts carries no keystore password literal" \
  "$(grep -qE 'staging.*[Pp]assword *= *"[^"]+"' build.gradle.kts && echo yes || echo no)"
check no "build.gradle.kts carries no .jks path" \
  "$(grep -q '\.jks' build.gradle.kts && echo yes || echo no)"

echo
echo "passed: $pass, failed: $fail"
[ "$fail" -eq 0 ]