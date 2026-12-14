#!/bin/bash
# Controls for the release build's SENTRY CONTRACT.
#
# The failure this guards (builds 126 and earlier): Gradle printed
#   WARNING: Sentry configuration not found. The ProGuard mapping files won't be uploaded.
# on every main release build, because the lane hands the credentials over in
# secret.properties while the build only looked at environment variables. The
# mapping upload has therefore never been switched on, and the warning and the
# upload disagreed.
#
# WHY THE CONTRACT LOOKS THE WAY IT DOES (io.sentry.android.gradle 6.19.0):
#   - the token reaches sentry-cli only as the grader extension's `authToken`,
#     copied into the CHILD process env (SentryCliExecTask.setSentryAuthTokenEnv,
#     SentryCliProvider.kt:257) -- the Gradle JVM's SENTRY_AUTH_TOKEN is never read
#     for uploads, and a BLANK extension value becomes SENTRY_AUTH_TOKEN="" (the
#     Nov 30 empty-overwrite finding);
#   - org/project come from the ROOT project extra properties `sentryOrg` /
#     `sentryProject` (SentryPlugin.kt:53-55, 72-73);
#   - sentry.properties is consulted only for the CLI executable path.
# So the values must be handed to the build as Gradle properties, from ONE file.
#
# This control drives the REAL build scripts: dependencies.gradle.kts carries
# the keys into the root extras, root build.gradle.kts decides, modules only
# report. It
# runs Gradle on the real project with a fake secret.properties and asserts the
# WARNING'S PRESENCE, never a credential value (the values are dummies).
set -u
DIR="$(cd "$(dirname "$0")/../.." && pwd)"
PASS=0; FAIL=0
check() {
  if [ "$2" = "$3" ]; then PASS=$((PASS+1)); echo "ok: $1";
  else FAIL=$((FAIL+1)); echo "FAIL: $1 (got '$3' want '$2')"; fi
}
has() { case "$1" in *"$2"*) echo yes ;; *) echo no ;; esac }

# 0. The control's own Gradle runs must never publish a build scan: CI=true
# arms scan publishing (uploadInBackground=false), so a run whose result
# depends on reaching scans.gradle.com is a flaky control -- a dropped link
# turned a passing contract run red.
# STATIC: every non-comment invocation line must carry --no-scan, and there
# must be at least one. (gradlew_pat keeps this check's own lines from
# matching the invocation grep.)
gradlew_pat='./gradlew'
invocations="$(grep -v '^[[:space:]]*#' "$0" | grep -F "$gradlew_pat" | grep -v 'gradlew_pat' || true)"
check "every gradle invocation in the control carries --no-scan" yes \
  "$(if [ -n "$invocations" ] && [ -z "$(printf '%s\n' "$invocations" | grep -vF -- '--no-scan')" ]; then echo yes; else echo no; fi)"

WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT
cd "$DIR"

# STATIC: every contract run must be offline, so an egress flap mid-control can
# never kill one; the warm-up (defined further down) carries the retries.
# At least one :app:tasks invocation must exist, or the check would pass
# vacuously if the task were renamed away.
check "the :app:tasks contract runs carry --offline" yes \
  "$(if [ -n "$(printf '%s\n' "$invocations" | grep ':app:tasks')" ] && [ -z "$(printf '%s\n' "$invocations" | grep ':app:tasks' | grep -v -- '--offline')" ]; then echo yes; else echo no; fi)"



# 1. STATIC: dependencies.gradle.kts must copy the sentry keys from
#    secret.properties into the root extras -- that copy IS the delivery path to
#    findProperty, whatever the lane writes.
check "dependencies.gradle.kts carries the sentry keys into the root extras" yes \
  "$(grep -q 'set("sentryAuthToken"' dependencies.gradle.kts && grep -q 'set("sentryOrg"' dependencies.gradle.kts && echo yes || echo no)"

# 2. STATIC: the root build must decide once, and the app module must not
#    re-derive the decision from the environment (that re-derivation is the bug).
check "the root build computes the wired state" yes \
  "$(grep -q 'aurisSentryWired' build.gradle.kts && echo yes || echo no)"
check "the app module no longer reads SENTRY_AUTH_TOKEN from the env" no \
  "$(grep -q 'System.getenv("SENTRY_AUTH_TOKEN")' app/build.gradle.kts && echo yes || echo no)"
check "the app module no longer reads SENTRY_ORG from the env" no \
  "$(grep -q 'System.getenv("SENTRY_ORG")' app/build.gradle.kts && echo yes || echo no)"

# 3. BEHAVIOUR, on the real build scripts with dummy values: with the keys in
#    secret.properties the release variant must NOT warn, and with an empty file
#    it MUST warn (naming the missing keys). Gradle is driven through
#    `help` + --dry-run on the app project, so no compile happens.
# Warm the plugin/dependency caches once, with retries: the flake's real cause
# (read from a failed run's own transcript) was a transient egress failure
# resolving the com.gradle.develocity plugin on a cold runner, which killed the
# first configuration run. Warm with retries until one succeeds; the contract
# runs then go --offline and cannot touch the network at all.
warm_gradle_caches() {
    local attempt=1 start now out
    while [ "$attempt" -le 5 ]; do
        start="$(date +%s)"
        out="$(env CI=true ./gradlew help --no-daemon --no-configuration-cache --console=plain --no-scan 2>&1)"
        now="$(date +%s)"
        case "$out" in *"BUILD SUCCESSFUL"*)
            echo "--- warm-up attempt $attempt succeeded in $((now - start))s" >&2
            return 0 ;;
        esac
        echo "--- warm-up attempt $attempt failed after $((now - start))s (transient egress while resolving plugins)" >&2
        if [ "$attempt" = 5 ]; then
            echo "--- FAIL: the cache warm-up never succeeded; last attempt's failure transcript:" >&2
            printf '%s\n' "$out" | awk '/\* What went wrong:/{w=1} w' | sed 's/^/    /' >&2
            printf '%s\n' "$out" | grep -q '^\* What went wrong:' || printf '%s\n' "$out" | tail -60 | sed 's/^/    /' >&2
        fi
        attempt=$((attempt + 1))
        sleep 10
    done
    return 1
}

# One gradle configuration run, through the controls' test seam (see below).
run_gradle_config() {
    # Test seam, controls only: feed the controls a synthetic failed transcript
    # so they can prove the failure mode without driving Gradle into it. Not a
    # production path.
    if [ "${SENTRY_CONTRACT_SIMULATE:-}" = failed ]; then
        printf 'FAILURE: Build failed with an exception.\nBUILD FAILED in 4s\n'
        return 0
    fi
    # --offline: the caches were warmed above, so configuration resolves from
    # disk only -- an egress flap mid-control can no longer kill a run.
    if [ "${SKIP_SENTRY:-}" = true ]; then
        env CI=true ./gradlew :app:tasks --no-daemon --no-configuration-cache --console=plain --no-scan --offline \
            -PskipSentryProguardMappingUpload=true 2>&1
    else
        env CI=true ./gradlew :app:tasks --no-daemon --no-configuration-cache --console=plain --no-scan --offline 2>&1
    fi
}

run_release_config() {
    # $1 = secret.properties content. Configuration only (no compile): the
    # warning is printed while the release variant is configured.
    printf '%s\n' "$1" > secret.properties
    # --no-configuration-cache: the warning is a CONFIGURATION-time print, and
    # a stored entry would replay the previous run's answer (with the empty
    # file the build would silently reuse the wired run's evaluation).
    # The output is captured LOCALLY (the caller captures the function's
    # stdout, so a variable written here would be lost) and echoed once, so the
    # caller sees exactly what the assertions see.
    local out
    out="$(run_gradle_config)"

    # The control drives CONFIGURATION only, so a healthy run is always BUILD
    # SUCCESSFUL. BUILD FAILED is not an assertion input: its output carries
    # none of the assertion strings, so the positive checks would fail with
    # 'no' and no diagnosis -- exactly how this control used to flake. Any run
    # that is not BUILD SUCCESSFUL is dumped (tail of the transcript to stderr)
    # and fails the control, so the real failure reason lands in the step log.
    # RETURN 1, not exit: the caller captures this function's stdout in $(...),
    # where exit would only end the subshell.
    case "$out" in *"BUILD SUCCESSFUL"*) : ;;
      *)
        echo "--- FAIL: the gradle run did not BUILD SUCCESSFUL; failure transcript:" >&2
        # Gradle failure reasons print several lines below "* What went wrong:"
        # and "* Try:" can follow; dump from that header to the end so the real
        # reason is never cut.
        printf '%s\n' "$out" | awk '/\* What went wrong:/{w=1} w' | sed 's/^/    /' >&2
        printf '%s\n' "$out" | grep -q '^\* What went wrong:' || printf '%s\n' "$out" | tail -60 | sed 's/^/    /' >&2
        return 1 ;;
    esac
    # BEHAVIOUR: the run must not have published -- or tried to publish -- a
    # build scan; that network call is what made the control flaky.
    case "$out" in *"Publishing build scan"*|*"scans.gradle.com"*)
        echo "--- FAIL: the gradle run reached the build-scan publisher; --no-scan must keep it offline" >&2
        return 1 ;;
    esac
    printf '%s\n' "$out"
}

if [ -f secret.properties ]; then
    mv secret.properties secret.properties.control-bak
    trap 'rm -rf "$WORK"; mv -f secret.properties.control-bak secret.properties 2>/dev/null' EXIT
else
    trap 'rm -rf "$WORK"; rm -f secret.properties' EXIT
fi

warm_gradle_caches || exit 1

WIRED_OUT="$(run_release_config 'sentryAuthToken=dummy-not-a-token
sentryOrg=dummy-org
sentryAndroidProject=dummy-project')" || exit 1
# Other modules (wear/automotive) have their own project slugs this dummy file
# does not carry, so they may still warn with their own missing list; THE APP
# must not warn at all. The app's warning is the only one that can name
# sentryAuthToken, so assert on that key, never on the bare warning string.
check "a wired app release does NOT warn" no \
  "$(has "$WIRED_OUT" "missing: sentryAuthToken")"

# The value can only leak on a build that HAS one, so this is checked on the
# wired output; EMPTY_OUT never contained the token, which made the old check
# unable to fail.
check "the wired build never prints the token value" no "$(has "$WIRED_OUT" "dummy-not-a-token")"
check "the wired build never prints the org value" no "$(has "$WIRED_OUT" "dummy-org")"

# RED for that check: the same assertion against text that DOES carry the value
# must fail, or the check can never catch a leak.
check "the value check can fail (prints value => caught)" yes \
  "$(printf 'org=not a real org value %s' "dummy-not-a-token" > "$WORK/leaky.txt"; \
     [ "$(has "$(cat "$WORK/leaky.txt")" "dummy-not-a-token")" = yes ] && echo yes || echo no)"

# RED for the build-outcome gate: a gradle run that DIED and printed BUILD
# FAILED carries none of the assertion strings, so the positive checks below
# would fail with 'no' and no diagnosis. The control must refuse such a run.
check "a BUILD FAILED gradle run fails the control" yes \
  "$(SENTRY_CONTRACT_SIMULATE=failed run_release_config '' >/dev/null 2>&1 && echo no || echo yes)"

EMPTY_OUT="$(run_release_config '')" || exit 1
check "an unwired release build DOES warn" yes "$(has "$EMPTY_OUT" "Sentry configuration not found")"
check "the warning names the missing keys" yes "$(has "$EMPTY_OUT" "sentryAuthToken")"

# 4. BEHAVIOUR: a DELIBERATE skip is not "configuration not found". With the
#    keys present but the skip flag set, the app must say skipped, not missing.
SKIP_OUT="$(SKIP_SENTRY=true run_release_config 'sentryAuthToken=dummy-not-a-token
sentryOrg=dummy-org
sentryAndroidProject=dummy-project')" || exit 1
check "a skip-flagged build reports skipped, not missing" yes \
  "$(has "$SKIP_OUT" "Sentry mapping upload skipped")"
# THE APP must never claim missing configuration. (The bare claim can't be
# grepped on the whole output: :automotive/:wear legitimately warn about their
# own blank slugs in the same run.) The old app code printed exactly
# "missing: skipSentryProguardMappingUpload"; both the skip key and the app's
# slug are checked.
check "a skip-flagged app never claims missing configuration" no \
  "$(has "$SKIP_OUT" "missing: sentryAndroidProject")"
check "the skip key is never reported as missing" no \
  "$(has "$SKIP_OUT" "missing: skipSentryProguardMappingUpload")"
# RED for those checks: the OLD app code's output line -- "missing:
# skipSentryProguardMappingUpload" with the keys present -- is caught by both.
OLD_STYLE="WARNING: Sentry configuration not found (missing: skipSentryProguardMappingUpload). The ProGuard mapping files won't be uploaded."
check "the missing-claim checks can fail (old code's line caught)" yes \
  "$([ "$(has "$OLD_STYLE" "missing: skipSentryProguardMappingUpload")" = yes ] && echo yes || echo no)"

echo "---"
echo "passed: $PASS  failed: $FAIL"
[ "$FAIL" -eq 0 ]
