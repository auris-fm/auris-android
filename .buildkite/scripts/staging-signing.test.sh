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
# All four, one at a time: grepping one would pass with the other three dropped.
for prop in signingStagingKeyStoreFile signingStagingKeyStorePassword \
            signingStagingKeyAlias signingStagingKeyPassword; do
    check yes "reads $prop" "$(has "$prop")"
done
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
# The AAB signs with the same `debug` config as the APK, and this AGP version has no separate
# sign task for it, so bundleDebug has to carry the guard too.
check yes "the guard covers the debug bundle" \
  "$(has 'it.name == "bundleDebug"')"

# --- 4. debugProd signs with the plain debug key, never the staging key ------
# debugProd talks to the production API while sharing `fm.auris.debug` with the staging
# app. If it carried the staging signature Android would install it over the staging app
# without objecting; with the debug key the install is refused instead.
DEBUGPROD_BLOCK="$(awk '/maybeCreate\("debugProd"\).apply \{/,/^                \}/' build.gradle.kts)"
check yes "debugProd asks for the debugKey config" \
  "$(echo "$DEBUGPROD_BLOCK" | grep -q 'getByName("debugKey")' && echo yes || echo no)"
check no "debugProd does not ask for the debug config" \
  "$(echo "$DEBUGPROD_BLOCK" | grep -q 'getByName("debug")' && echo yes || echo no)"
# The debugKey config itself must hold the repo debug keystore, or the name would be a lie.
DEBUGKEY_BLOCK="$(awk '/maybeCreate\("debugKey"\).apply \{/,/^                \}/' build.gradle.kts)"
check yes "debugKey holds the repo debug keystore" \
  "$(echo "$DEBUGKEY_BLOCK" | grep -q 'debug.keystore' && echo yes || echo no)"

# --- 5. The staging signing and the guard are limited to :app ---------------
# Only :app is the phone app that becomes the staging install. The other app modules keep
# the debug key and must keep working on a machine without the staging key.
check yes "staging signing is resolved only for :app" \
  "$(has 'val stagingSigning = if (path == ":app")')"
# Resolved ONCE: the signing config and the guard both read the same value. A second
# `resolveStagingSigning` call would read the properties file twice and could disagree with
# itself if the file changes mid-configuration.
RESOLVES="$(grep -c 'resolveStagingSigning(rootProject, project)' build.gradle.kts)"
check yes "the staging signing is resolved exactly once" \
  "$([ "$RESOLVES" -eq 1 ] && echo yes || echo no)"
APP_GUARDS="$(grep -c 'path == ":app"' build.gradle.kts)"
check yes "one :app gate for the resolution, one for the guard task" \
  "$([ "$APP_GUARDS" -eq 2 ] && echo yes || echo no)"
check yes "the guard reads the shared value, not a fresh lookup" \
  "$(has 'val stagingKeySupplied = stagingSigning != null')"

# --- 6. No key material in the build file ------------------------------------
check no "build.gradle.kts carries no keystore password literal" \
  "$(grep -qE 'staging.*[Pp]assword *= *"[^"]+"' build.gradle.kts && echo yes || echo no)"
check no "build.gradle.kts carries no .jks path" \
  "$(grep -q '\.jks' build.gradle.kts && echo yes || echo no)"

echo
echo "passed: $pass, failed: $fail"
[ "$fail" -eq 0 ]
