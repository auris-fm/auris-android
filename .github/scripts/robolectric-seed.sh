#!/bin/bash
# Seed the android-all jar Robolectric needs, so a Maven outage at TEST time cannot fail the suite.
#
# Why a download step exists at all: the cache alone can never be seeded on main. When Gradle serves
# the test task from its build cache, Robolectric never runs, ~/.m2 stays empty, and actions/cache's
# post step reports success while saving nothing ("Path Validation Error: paths do not exist"). A
# green job is therefore not evidence that the jar was ever fetched. Seeding must not depend on the
# tests running, so it happens here, before them, and the workflow saves whatever this produced.
#
# The coordinate is DERIVED, never hardcoded: the Robolectric version comes from the version catalog
# and the SDK from robolectric.properties, and the android-all version for that SDK is read out of
# the Robolectric jar those two pins select. A deliberate bump moves the requirement with it.
set -uo pipefail

DIR="$(cd "$(dirname "$0")/../.." && pwd)"
REPO="${ROBOLECTRIC_MAVEN_REPO:-https://repo1.maven.org/maven2}"
M2="${ROBOLECTRIC_M2_DIR:-$HOME/.m2/repository}"

# ROBOLECTRIC MUST LOOK WHERE THE SEED WROTE, AND THE STEP MUST FAIL IF IT DOESN'T.
#
# The container runs as the agent's uid with no home, so HOME=/tmp/home, while this script writes
# to $ROBOLECTRIC_M2_DIR (/m2/repository, the mounted cache). Robolectric reads neither: it
# resolves $HOME/.m2/repository. Two directories that never met, so the seeded jars were invisible,
# Robolectric found an empty repository and fell back to a ~200 MB Maven download, and that failed
# -- BK 577, where every Robolectric class died at classMethod while the compile step passed.
#
# The link is made here, once, because this script is what owns $ROBOLECTRIC_M2_DIR. It points at
# the repository directory itself, not its parent: the parent is only the mount while the variable
# happens to end in /repository.
#
# AND IT IS CHECKED. A link that silently does not happen leaves the build to fail later in a class
# that names nothing useful, which is the diagnosis BK 577 cost two rounds to reach. If
# $HOME/.m2/repository exists and is not already the same directory, this is a misconfiguration:
# say so and fail.
ensure_robolectric_home() {
  [ -n "${ROBOLECTRIC_M2_DIR:-}" ] || return 0
  local want="$ROBOLECTRIC_M2_DIR" home_m2="$HOME/.m2" got
  # ALREADY THE SAME PLACE: nothing to arrange, and nothing to require. A caller that points HOME
  # at the cache (or a machine where .m2 is the mount) must not need `ln` at all, and a stubbed
  # PATH in a test harness may not have it.
  if [ -d "$home_m2/repository" ] && [ ! -L "$home_m2/repository" ] \
     && [ "$(cd "$home_m2/repository" && pwd -P)" = "$(cd "$want" && pwd -P)" ]; then
    got="$(cd "$home_m2/repository" && pwd -P)"
    echo "--- robolectric resolution ---"
    echo "user.home=$HOME"
    echo "seed cache=$want"
    echo "$home_m2/repository is already $got"
    ls -1 "$home_m2/repository/org/robolectric" 2>/dev/null | head -10 || echo "  (nothing under org/robolectric yet)"
    return 0
  fi
  mkdir -p "$home_m2"
  if [ -e "$home_m2/repository" ] && [ ! -L "$home_m2/repository" ]; then
    # A real directory here is either the same place (a machine that made .m2 the mount) or a
    # local cache the seed did not write. Only the first is usable.
    if [ "$(cd "$home_m2/repository" && pwd -P)" = "$(cd "$want" && pwd -P)" ]; then
      got="$(cd "$home_m2/repository" && pwd -P)"
    else
      fail "$HOME/.m2/repository is a real directory, not a link to $want, so Robolectric would read the wrong jars"
    fi
  else
    [ -L "$home_m2/repository" ] && rm -f "$home_m2/repository"
    ln -s "$want" "$home_m2/repository" || fail "cannot link $home_m2/repository to $want"
    got="$(cd "$home_m2/repository" && pwd -P)"
  fi
  [ "$got" = "$(cd "$want" && pwd -P)" ] \
    || fail "Robolectric would read $got but the seed wrote $want"
  echo "--- robolectric resolution ---"
  echo "user.home=$HOME"
  echo "seed cache=$want"
  echo "linked $home_m2/repository -> $got"
  ls -1 "$home_m2/repository/org/robolectric" 2>/dev/null | head -10 || echo "  (nothing under org/robolectric yet)"
}
mkdir -p "$M2"
ATTEMPTS="${ROBOLECTRIC_SEED_ATTEMPTS:-4}"
# Transfer bounds. The speed floor is the important one: a curl with only --max-time holds the
# step for the full timeout on a connection that stays open but stops sending bytes (seen live
# on the runner: 31 minutes at 0 bytes through a flaky proxy). --speed-limit/--speed-time abort
# a transfer that averages below the floor for that many seconds, so a stalled download fails
# in minutes, not in max-time.
#
# The two bounds answer different failures, and BOTH are needed. A healthy but slow transfer is
# what the mini's proxy gives (~150 KB/s measured in BK 454): the largest jar (220 MB) needs
# 220*1024/150 = 1502 s = 25 min, so --max-time 900 cut every attempt off at ~130 MB. That is why
# --max-time is 3000 s (50 min, 2x the 25 min) AND why attempts resume: a slow proxy that drops a
# connection mid-transfer would otherwise restart at zero each time. A stalled transfer is still
# aborted by the speed floor in ~60 s, so the longer limit does not reintroduce the hang. All three
# are overridable so the controls can exercise the bounding and the resumption with small values.
SPEED_LIMIT="${ROBOLECTRIC_SEED_SPEED_LIMIT:-1024}"
SPEED_TIME="${ROBOLECTRIC_SEED_SPEED_TIME:-60}"
MAX_TIME="${ROBOLECTRIC_SEED_MAX_TIME:-3000}"

fail() {
  echo "FAIL: $*" >&2
  # A failed seed must not read as cacheable. GITHUB_OUTPUT may be unset outside CI.
  if [ -n "${GITHUB_OUTPUT:-}" ]; then echo "jar-present=no" >> "$GITHUB_OUTPUT"; fi
  exit 1
}

# Require the digest tool UP FRONT, before any download: discovering it missing after four
# retries wastes the fetches and reads as a network problem.
if ! command -v shasum >/dev/null 2>&1 && ! command -v sha512sum >/dev/null 2>&1; then
  fail "no SHA-512 digest tool available: install either 'shasum' or 'sha512sum'"
fi

# After fail() exists, and before anything is downloaded: a wrong $HOME is not worth a fetch.
ensure_robolectric_home

# The digest tool is NOT assumed: macOS ships Perl's `shasum`, Ubuntu-based Linux images ship
# coreutils' `sha512sum` and often not the former (the hosted Linux image is the case in point).
# Require one up front with a clear error -- a bare "command not found" from inside the verify
# loop reads as a network problem and sends the wrong debug down the wrong lane.
sha512_line() { # sha512_line <file> -> "<hex>  <file>" on stdout; fails closed if no tool exists
  if command -v shasum >/dev/null 2>&1; then
    shasum -a 512 "$@"
  elif command -v sha512sum >/dev/null 2>&1; then
    sha512sum "$@"
  else
    fail "no SHA-512 digest tool available: install either 'shasum' or 'sha512sum'"
  fi
}

# Tell the workflow whether the cache is worth saving. `hashFiles` only sees files under
# GITHUB_WORKSPACE, so a gate written against ~/.m2 is always empty and the save never runs -- which
# is silent, and is how the jar stayed uncached. This output is the readable signal.
report_present() { # report_present <yes|no>
  [ -n "${GITHUB_OUTPUT:-}" ] || return 0
  echo "jar-present=$1" >> "$GITHUB_OUTPUT"
}

# Fetch one Maven artifact and its published SHA-512 into a staging directory, verifying the digest
# before returning. Retries then fails closed: a partial file must never be mistaken for a complete
# artifact, whether it is the android-all jar or the Robolectric jar the coordinate is read from.
#   fetch <relative-path-without-extension> <file-stem> <dest-dir> [extension]
fetch() {
  local rel="$1" stem="$2" dest="$3" ext="${4:-jar}" attempt=1
  mkdir -p "$dest" || return 1
  # Whether the artifact transfer has already finished. This has to be remembered, not inferred from
  # the file being non-empty: once the jar is complete, requesting it again with -C - asks for
  # bytes=<size>-, and a server answers that with 416. Curl builds before 8.6 treat that as an error
  # under -f, so the loop would fail every attempt even though the jar on disk was already right.
  local have_artifact=0
  while [ "$attempt" -le "$ATTEMPTS" ]; do
    # -C - resumes the partial file a timed-out attempt left behind, so the attempts add up instead
    # of each restarting at zero. --max-time alone is not enough on a slow proxy: a 220 MB jar at
    # ~150 KB/s (measured on the mini's proxy, BK 454) needs about 25 minutes, so every attempt hit
    # the 900 s limit having downloaded 130 MB and threw it away.
    echo "--- ${stem}.${ext}: attempt $attempt/$ATTEMPTS" >&2
    if [ "$have_artifact" = 0 ]; then
      if ! curl -fsS --retry 2 --connect-timeout 20 --max-time "$MAX_TIME" \
           --speed-limit "$SPEED_LIMIT" --speed-time "$SPEED_TIME" \
           -C - -o "$dest/$stem.$ext" "$REPO/$rel.$ext"; then
        # The transfer did not finish, so the file on disk is a partial prefix: keep it for -C - to
        # resume from. Only this branch may keep a partial file.
        echo "--- attempt $attempt/$ATTEMPTS for $stem.$ext failed; retrying" >&2
        rm -f "$dest/$stem.$ext.sha512"
        attempt=$((attempt + 1))
        sleep $((attempt * 3))
        continue
      fi
      have_artifact=1
    fi
    # The artifact is complete, so it is not requested again this pass or the next. Fetch the digest
    # in its own step: a digest failure must NOT look like a failed transfer, which would send the
    # loop back to -C - against a complete file and 416 forever.
    if ! curl -fsS --retry 2 --connect-timeout 20 --max-time 120 \
         -o "$dest/$stem.$ext.sha512" "$REPO/$rel.$ext.sha512"; then
      echo "--- could not fetch the SHA-512 for $stem.$ext on attempt $attempt; keeping the jar" >&2
      # The complete artifact stays; only the digest is fetched again next attempt.
      attempt=$((attempt + 1))
      sleep $((attempt * 3))
      continue
    fi
    local want got
    want="$(tr -d ' \t\r\n' < "$dest/$stem.$ext.sha512")"
    got="$(sha512_line "$dest/$stem.$ext" | awk '{print $1}')"
    if [ "$want" = "$got" ]; then
      return 0
    fi
    # A mismatched file is complete-length but wrong, so resuming it gets nowhere: the next
    # attempt would append nothing (or answer 416) and fail the same way forever. Delete it and
    # start clean. Only an INCOMPLETE transfer is worth keeping -- that is what -C - resumes.
    echo "--- SHA-512 mismatch for $stem.$ext on attempt $attempt; discarding it and refetching" >&2
    rm -f "$dest/$stem.$ext" "$dest/$stem.$ext.sha512"
    # The artifact is gone, so the next attempt must transfer it again.
    have_artifact=0
    attempt=$((attempt + 1))
    sleep $((attempt * 3))
  done
  return 1
}

# The android-all cache check is per-derived-version below: several SDKs may be seeded side by
# side (the voice suite pins 35; suites without a robolectric.properties fall back to the module
# targetSdk), so "exactly one version dir" can no longer identify a hit.
RV="$(sed -n 's/^robolectric = "org\.robolectric:robolectric:\([0-9.]*\)".*/\1/p' "$DIR/gradle/libs.versions.toml")"
[ -n "$RV" ] || fail "no org.robolectric:robolectric pin in gradle/libs.versions.toml"
# The SDK comes from an explicit ROBOLECTRIC_SDK pin when the caller sets one (a suite that pins a
# different SDK than the voice one, or relies on the targetSdk default); otherwise from the voice
# suite's pin. A set-but-empty pin is an error, not a silent fall-back, and the failure names the
# source the SDK was read from.
VOICE_PIN="modules/services/voice/src/test/resources/robolectric.properties"
if [ "${ROBOLECTRIC_SDK+x}" = x ]; then
  if [ -z "$ROBOLECTRIC_SDK" ]; then
    fail "ROBOLECTRIC_SDK is set but empty: an explicit pin must be a numeric SDK level"
  fi
  SDK="$ROBOLECTRIC_SDK"
  SDK_SOURCE="the ROBOLECTRIC_SDK pin"
else
  SDK="$(sed -n 's/^sdk=\([0-9][0-9]*\).*/\1/p' "$DIR/$VOICE_PIN")"
  SDK_SOURCE="$VOICE_PIN"
fi
[ -n "$SDK" ] || fail "no sdk pin found (read from $SDK_SOURCE)"
echo "--- sdk $SDK (from $SDK_SOURCE)"

TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

# The jar Gradle resolved for that exact version. Searching by version keeps this honest: a stale
# jar from another version cannot supply the coordinate. On a cold runner Gradle has not fetched it
# yet, so fetch it here with the same retries and checksum discipline as the android-all jar --
# otherwise the seed would depend on a prior build having run, which is the dependency this change
# exists to remove.
GRADLE_FILES="${GRADLE_USER_HOME:-$HOME/.gradle}/caches/modules-2/files-2.1"
RJAR="$(find "$GRADLE_FILES/org.robolectric/robolectric/$RV" -name "robolectric-$RV.jar" 2>/dev/null | head -1)"
if [ -z "$RJAR" ]; then
  echo "--- Robolectric $RV is not in the Gradle cache; fetching it to read its SDK table"
  RREL="org/robolectric/robolectric/$RV/robolectric-$RV"
  mkdir -p "$TMP/robolectric"
  fetch "$RREL" "robolectric-$RV" "$TMP/robolectric" \
    || fail "could not fetch robolectric-$RV.jar to derive the android-all coordinate"
  RJAR="$TMP/robolectric/robolectric-$RV.jar"
fi
(cd "$TMP" && unzip -o -q "$RJAR" 'org/robolectric/plugins/DefaultSdkProvider*.class') \
  || fail "could not read DefaultSdkProvider from $RJAR"
javap -p -c "$TMP/org/robolectric/plugins/DefaultSdkProvider.class" > "$TMP/prov.txt" 2>&1 \
  || fail "could not disassemble DefaultSdkProvider"
# Each SDK row pushes the API level then loads two strings: the Android version and the build id.
# The FIRST bipush of that value is the map key, the second is the constructor argument; either is
# followed by the same two strings, so taking the first match is enough.
read -r ANDROID_VERSION BUILD_ID <<ROW
$(awk -v sdk="$SDK" '
  $0 ~ ("bipush *" sdk "$") { want=1; n=0; next }
  want && /\/\/ String / { n++; if (n==1) av=$NF; if (n==2) { print av, $NF; exit } }
' "$TMP/prov.txt")
ROW
[ -n "${ANDROID_VERSION:-}" ] && [ -n "${BUILD_ID:-}" ] \
  || fail "Robolectric $RV declares no android-all for SDK $SDK"

# Preinstrumented jars are the default (robolectric.usePreinstrumentedJars=true), which is what the
# suite loads: android-all-instrumented/<androidVersion>-robolectric-<buildId>-i7.
VERSION="$ANDROID_VERSION-robolectric-$BUILD_ID-i7"
ARTIFACT="android-all-instrumented"
REL="org/robolectric/$ARTIFACT/$VERSION/$ARTIFACT-$VERSION"
DEST="$M2/$(dirname "$REL")"
# A cached jar for exactly this VERSION is reused only if its published digest is there AND matches.
# Missing digest means refetch-and-verify, which is safe, so requiring the file here is an
# optimisation, not a guard; the comparison below is the guard. The POM is Maven metadata and is not
# needed to load classes.
base="android-all-instrumented-$VERSION"
# THIS VERSION ONLY. The cache is shared by runs that need different versions (the all-modules step
# seeds several side by side), so nothing here may read, rewrite or delete a version other than the
# one derived above: a sibling's state is another run's business.
#
# A verified jar for exactly this VERSION is what "warm" means. Missing or unmatched, the run fetches
# this version (and only this version) and verifies the result; a fetch that does not verify fails the
# step loudly rather than handing the tests a jar nobody checked.
STAGE="$TMP/stage"
mkdir -p "$STAGE"
if [ -s "$DEST/$base.jar" ]; then
  if [ -s "$DEST/$base.jar.sha512" ] \
     && [ "$(tr -d ' \t\r\n' < "$DEST/$base.jar.sha512")" = "$(sha512_line "$DEST/$base.jar" | awk '{print $1}')" ]; then
    echo "--- already present, nothing to fetch"
    report_present yes
    exit 0
  fi
  echo "--- cached jar fails its checksum; refetching $VERSION only" >&2
fi

echo "--- seeding $ARTIFACT $VERSION into $DEST"

mkdir -p "$DEST" || fail "cannot create $DEST"
# Fetch to a staging directory and move only after the checksum matches, so an interrupted download
# can never leave a truncated jar that Robolectric would treat as cached.
# The jar (verified inside fetch), then the POM and its digest. Robolectric reads all four files
# from this directory, so all four are installed -- but only after every one of them is complete.
fetch "$REL" "$ARTIFACT-$VERSION" "$STAGE" jar \
  || fail "could not fetch $ARTIFACT-$VERSION.jar after $ATTEMPTS attempts"
fetch "$REL" "$ARTIFACT-$VERSION" "$STAGE" pom \
  || fail "could not fetch $ARTIFACT-$VERSION.pom after $ATTEMPTS attempts"

for ext in jar jar.sha512 pom pom.sha512; do
  [ -s "$STAGE/$ARTIFACT-$VERSION.$ext" ] || fail "missing $ARTIFACT-$VERSION.$ext after a successful fetch"
  mv "$STAGE/$ARTIFACT-$VERSION.$ext" "$DEST/$ARTIFACT-$VERSION.$ext" || fail "cannot install $ext"
done
echo "--- seeded $ARTIFACT-$VERSION.jar ($(wc -c < "$DEST/$ARTIFACT-$VERSION.jar") bytes)"
report_present yes
