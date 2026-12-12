#!/bin/bash -eu
# Control for the SENTRY-UPLOAD PROOF gate: a failed Sentry upload inside the
# release build must FAIL the release step.
#
# On build 139 (#core:#116) both upload tasks -- :app:sentryUploadSourceBundleRelease
# and :app:uploadSentryProguardMappingsRelease -- died on "curl: (6) Could not
# resolve host: sentry.io", yet the gradle build (and the Buildkite step) came
# out green: the Sentry gradle plugin logs upload failures instead of failing
# the task, so gradle's exit code certifies nothing about the uploads. The
# proof gate reads the captured gradle log and refuses to pass unless each of
# the two tasks ran AND its section carries sentry-cli's own success outcome
# with no failure markers -- the same standard the #116 Sentry proof used
# ("Nothing to upload, all files are on the server" or an explicit upload line).
# The release command tees gradle's output to the log the gate reads.

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
GATE="$SCRIPT_DIR/sentry-upload-proof.rb"

[ -f "$GATE" ] || { echo "FAIL: missing gate script: $GATE" >&2; exit 1; }
ruby -c "$GATE" >/dev/null

TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

# A green build's log: both tasks ran and sentry-cli reported success. Lines
# are REAL sentry-cli output (ci-mon, PR 152 proof run, daemon-4188; the "> "
# prefixes are sentry-cli's own), wrapped in the console's > Task sections.
cat > "$TMP/success.log" <<'LOG'
> Task :app:sentryUploadSourceBundleRelease
Created /…/app/build/intermediates/sentry/release/source-bundle/672a0247-80f5-4487-8aa4-b7187460a0ce.zip
> Found 32 files
> Bundled 32 files for upload
> Bundle ID: 672a0247-80f5-4487-8aa4-b7187460a0ce
> Found 4 debug information files (4 with embedded sources)
> Prepared debug information files for upload
> Uploaded 3 missing debug information files
> File upload complete:

  UPLOADED 1342d312-acd2-44dd-9a2a-73ecbfabd8d8 (1342d312-acd2-44dd-9a2a-73ecbfabd8d8.zip;  sources)
  UPLOADED b797ff19-1696-4b56-b945-83744d55e2c6 (b797ff19-1696-4b56-b945-83744d55e2c6.zip;  sources)
  UPLOADED 672a0247-80f5-4487-8aa4-b7187460a0ce (672a0247-80f5-4487-8aa4-b7187460a0ce.zip;  sources)

> Task :app:uploadSentryProguardMappingsRelease
> Uploaded 1 missing debug information file
> File upload complete:

  UPLOADED c60e068e-f29d-383f-8e63-27912a0f4cba (Proguard mapping)

BUILD SUCCESSFUL in 27m
LOG

# The already-present case (ci-mon, daemon-8325): "Uploaded 1 missing" then
# "Nothing to upload" -- both are sentry-cli's own conclusive outcomes.
cat > "$TMP/already-present.log" <<'LOG'
> Task :app:sentryUploadSourceBundleRelease
> Uploaded 1 missing debug information file
> Nothing to upload, all files are on the server

> Task :app:uploadSentryProguardMappingsRelease
> Uploaded 1 missing debug information file
> Nothing to upload, all files are on the server

BUILD SUCCESSFUL in 27m
LOG

# Build 139's REAL failure text (ci-mon, daemon-8754), console shape: the
# sentry-cli error block sits inside the task's section. Note there is NO
# "curl: (6)" line -- the error surfaces as "error: API request failed" plus
# a "Caused by:" chain. Gradle still printed BUILD SUCCESSFUL (the premise
# under review; see the task thread), so the gate is the line of defence.
real_failure_section() {
  cat <<LOG
> Task :app:$1
error: API request failed

Caused by:
    [6] Couldn't resolve host name (Could not resolve host: sentry.io)

Add --log-level=[info|debug] or export SENTRY_LOG_LEVEL=[info|debug] to see more output.
Please attach the full debug log to all bug reports.
LOG
}
cat > "$TMP/curl6-sourcebundle.log" <<LOG
$(real_failure_section sentryUploadSourceBundleRelease)

> Task :app:uploadSentryProguardMappingsRelease
> Uploaded 1 missing debug information file

BUILD SUCCESSFUL in 27m
LOG
cat > "$TMP/curl6-proguard.log" <<LOG
> Task :app:sentryUploadSourceBundleRelease
> Uploaded 1 missing debug information file

$(real_failure_section uploadSentryProguardMappingsRelease)

BUILD SUCCESSFUL in 27m
LOG

# A 401/TLS-shaped failure with NO resolve-host text: only the real
# "error: API request failed" block. The gate must still name and fail it.
cat > "$TMP/api-error.log" <<LOG
> Task :app:sentryUploadSourceBundleRelease
error: API request failed

Caused by:
    [401] Unauthorized (https://sentry.io/api/0/.../files/)

> Task :app:uploadSentryProguardMappingsRelease
> Uploaded 1 missing debug information file

BUILD SUCCESSFUL in 27m
LOG

# The build "passed" but neither upload task ran at all (skipped, renamed, or
# silently not wired): without their sections there is no proof either.
cat > "$TMP/tasks-missing.log" <<'LOG'
> Task :app:bundleRelease
...irrelevant lines...

BUILD SUCCESSFUL in 27m
LOG

cat > "$TMP/task-skipped.log" <<'LOG'
> Task :app:sentryUploadSourceBundleRelease SKIPPED

> Task :app:uploadSentryProguardMappingsRelease
Nothing to upload, all files are on the server

BUILD SUCCESSFUL in 27m
LOG

# Interleaved output: gradle prints other task lines between the sentry ones,
# and the plugin prefixes its errors. The gate must still scope each failure
# to ITS task's section.
cat > "$TMP/interleaved.log" <<'LOG'
> Task :app:mergeReleaseResources
> Task :app:sentryUploadSourceBundleRelease
[sentry] Found 1 debug information file
> Task :app:bundleRelease
[sentry] error: curl: (6) Could not resolve host: sentry.io
> Task :app:uploadSentryProguardMappingsRelease
> Task :app:assembleRelease
BUILD SUCCESSFUL in 27m
LOG

# Prefixed output: some consoles prefix sentry-cli's lines ("> ", timestamps).
# The gate's success markers must not require line-start anchoring, or the
# first build on a new commit fails a good upload (reviewer, PR 181).
cat > "$TMP/prefixed.log" <<'LOG'
> Task :app:sentryUploadSourceBundleRelease
> Found 1 debug information file
> Prepared 1 debug information file
> Nothing to upload, all files are on the server

> Task :app:uploadSentryProguardMappingsRelease
> Uploaded 1 missing mapping file for fm.auris version 9616

BUILD SUCCESSFUL in 27m
LOG

pass=0
fail=0

expect() {
  local name="$1" want="$2" log="$TMP/$3.log"; shift 3
  local out rc
  out="$(ruby "$GATE" "$log" 2>&1)"; rc=$?
  if [ "$rc" -eq "$want" ]; then
    echo "ok: $name"
    pass=$((pass + 1))
  else
    echo "FAIL: $name (rc=$rc, want $want)"
    echo "$out" | sed 's/^/    /'
    fail=$((fail + 1))
  fi
  printf '%s\n' "$out"
}

# 1. Green build passes the gate (real PR 152 upload lines).
expect 'a green log with both uploads proven passes' 0 success
expect 'the already-present case passes (Uploaded + Nothing to upload)' 0 already-present
# 2-3. A curl failure inside either task fails the gate DESPITE BUILD SUCCESSFUL.
expect 'the real build-139 failure fails the gate' 1 curl6-sourcebundle
expect 'the real failure in the proguard task fails the gate' 1 curl6-proguard
expect 'a 401-shaped API failure fails the gate' 1 api-error
# 4-5. No section, or a skipped task, is no proof.
expect 'a log without the upload tasks fails the gate' 1 tasks-missing
expect 'a SKIPPED upload task fails the gate' 1 task-skipped
# 6. Interleaved logs must attribute the error to the right section.
expect 'an error after another task line still fails the gate' 1 interleaved
# 7. Prefixed success lines still prove the upload.
expect 'prefixed sentry-cli lines pass the gate' 0 prefixed

# Named evidence in the gate's output: a red gate must say WHICH task failed.
out="$(ruby "$GATE" "$TMP/api-error.log" 2>&1 || true)"
case "$out" in
  *sentryUploadSourceBundleRelease*)
    echo "ok: gate names the failing task"
    pass=$((pass + 1))
    ;;
  *)
    echo "FAIL: gate output does not name the failing task"
    echo "$out" | sed 's/^/    /'
    fail=$((fail + 1))
    ;;
esac
if printf '%s' "$out" | grep -q 'BUILD SUCCESSFUL'; then
  echo 'FAIL: gate output repeats the gradle success line, which reads as proof'
  fail=$((fail + 1))
else
  echo 'ok: gate does not pass through the gradle success line as proof'
  pass=$((pass + 1))
fi

# Usage: no argument is a control bug, not a gate pass.
if ruby "$GATE" >/dev/null 2>&1; then
  echo "FAIL: gate accepts a missing log argument"
  fail=$((fail + 1))
else
  echo "ok: gate rejects a missing log argument"
  pass=$((pass + 1))
fi

echo "$pass passed, $fail failed"
[ "$fail" -eq 0 ]
