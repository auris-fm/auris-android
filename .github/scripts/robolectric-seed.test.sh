#!/bin/bash
# Controls for the android-all seed. Each drives the REAL script with a fake Maven repository on
# disk (file:// via a local HTTP server is not needed: curl reads file:// URLs), so no test depends
# on Maven being reachable -- which is the whole point of the change.
#
# The claims:
#   1. The coordinate is DERIVED from the repo's pins, not hardcoded.
#   2. A cold cache is seeded, and the jar lands where Robolectric reads it.
#   3. A corrupt download is refused and nothing is installed.
#   4. An interrupted download leaves no partial jar behind.
#   5. Retries happen, and exhaustion fails closed.
#   6. A present jar means no fetch at all.
set -u
DIR="$(cd "$(dirname "$0")/../.." && pwd)"
SEED="$DIR/.github/scripts/robolectric-seed.sh"
PASS=0; FAIL=0
ok()   { PASS=$((PASS+1)); echo "ok: $1"; }
bad()  { FAIL=$((FAIL+1)); echo "FAIL: $1"; }
check_zero() { if [ "$2" = 0 ]; then ok "$1"; else bad "$1 (exit $2)"; fi; }
check_nonzero() { if [ "$2" != 0 ]; then ok "$1"; else bad "$1 (unexpectedly succeeded)"; fi; }

command -v ruby >/dev/null 2>&1 || { echo "FAIL: ruby required"; exit 1; }
[ -x "$SEED" ] || { echo "FAIL: $SEED missing or not executable"; exit 1; }

WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

# The coordinate the repo's own pins select, computed independently of the script under test.
RV="$(sed -n 's/^robolectric = "org\.robolectric:robolectric:\([0-9.]*\)".*/\1/p' "$DIR/gradle/libs.versions.toml")"
SDK="$(sed -n 's/^sdk=\([0-9][0-9]*\).*/\1/p' "$DIR/modules/services/voice/src/test/resources/robolectric.properties")"
# The control must work on a COLD runner too, where Gradle has fetched nothing. Requiring a cached
# jar here would make the control fail exactly where the behaviour under test matters most -- and it
# did, on CI. So fetch it independently when absent, verifying its published checksum, from Maven
# directly rather than through the script under test: an oracle that shares the script's code would
# agree with any bug in it.
RJAR="$(find "${GRADLE_USER_HOME:-$HOME/.gradle}/caches/modules-2/files-2.1/org.robolectric/robolectric/$RV" -name "robolectric-$RV.jar" 2>/dev/null | head -1)"
if [ -z "$RJAR" ]; then
  ORACLE="$WORK/oracle"; mkdir -p "$ORACLE"
  RREL="org/robolectric/robolectric/$RV/robolectric-$RV"
  MAVEN="${ROBOLECTRIC_TEST_MAVEN_REPO:-https://repo1.maven.org/maven2}"
  ok_fetch=0
  for attempt in 1 2 3 4; do
    if curl -fsS --retry 2 --connect-timeout 20 --max-time 300 -o "$ORACLE/r.jar" "$MAVEN/$RREL.jar" \
       && curl -fsS --retry 2 --connect-timeout 20 --max-time 120 -o "$ORACLE/r.sha512" "$MAVEN/$RREL.jar.sha512"; then
      want="$(tr -d ' \t\r\n' < "$ORACLE/r.sha512")"
      got="$(shasum -a 512 "$ORACLE/r.jar" | awk '{print $1}')"
      if [ "$want" = "$got" ]; then ok_fetch=1; break; fi
      echo "--- oracle: checksum mismatch on attempt $attempt" >&2
    fi
    rm -f "$ORACLE/r.jar" "$ORACLE/r.sha512"
    sleep $((attempt * 3))
  done
  if [ "$ok_fetch" != 1 ]; then
    echo "FAIL: could not fetch robolectric-$RV.jar to compute the expected coordinate independently"
    exit 1
  fi
  RJAR="$ORACLE/r.jar"
fi
T="$WORK/probe"; mkdir -p "$T"
(cd "$T" && unzip -o -q "$RJAR" 'org/robolectric/plugins/DefaultSdkProvider*.class')
javap -p -c "$T/org/robolectric/plugins/DefaultSdkProvider.class" > "$T/prov.txt" 2>&1
AV="$(awk -v sdk="$SDK" '$0 ~ ("bipush *" sdk "$"){w=1;n=0;next} w && /\/\/ String /{n++; if(n==1){print $NF; exit}}' "$T/prov.txt")"
BID="$(awk -v sdk="$SDK" '$0 ~ ("bipush *" sdk "$"){w=1;n=0;next} w && /\/\/ String /{n++; if(n==2){print $NF; exit}}' "$T/prov.txt")"
VERSION="$AV-robolectric-$BID-i7"
ART="android-all-instrumented"
REL="org/robolectric/$ART/$VERSION/$ART-$VERSION"
echo "--- pins: robolectric $RV, sdk $SDK -> $ART $VERSION"

# A hermetic WARM GRADLE CACHE holding the Robolectric jar itself. The warm-cache cases below run
# the seed against a repository that does not exist, which is only a fair "no fetch" proof if the
# seed can still DERIVE the coordinate without a repository -- and it derives it from the Robolectric
# jar in the Gradle cache. Borrowing the runner's real cache made the control depend on job ordering:
# on a runner whose Gradle cache had not fetched Robolectric yet, the derivation fetch hit the
# nonexistent repository and the warm case failed before the warm android-all jar was looked at
# (seen on CI, 15 Dec). So the warm cases point GRADLE_USER_HOME here.
WARM_GHOME="$WORK/ghome-warm"
mkdir -p "$WARM_GHOME/caches/modules-2/files-2.1/org.robolectric/robolectric/$RV"
cp "$RJAR" "$WARM_GHOME/caches/modules-2/files-2.1/org.robolectric/robolectric/$RV/robolectric-$RV.jar"

# A fake Maven repository holding a small stand-in jar plus its true checksum. The script must not
# care that the payload is small: it verifies the checksum, not a size. It also serves the real
# Robolectric jar, so a cold Gradle home can derive the coordinate from this repository alone -- no
# case may depend on the machine having run a build.
REPO="$WORK/repo"
RREL="org/robolectric/robolectric/$RV/robolectric-$RV"
mkdir -p "$REPO/$(dirname "$RREL")"
cp "$RJAR" "$REPO/$RREL.jar"
( cd "$REPO/$(dirname "$RREL")" && shasum -a 512 "robolectric-$RV.jar" | awk '{print $1}' > "robolectric-$RV.jar.sha512" )
mkdir -p "$REPO/$(dirname "$REL")"
printf 'stand-in android-all payload\n' > "$REPO/$REL.jar"
( cd "$REPO/$(dirname "$REL")" && shasum -a 512 "$ART-$VERSION.jar" | awk '{print $1}' > "$ART-$VERSION.jar.sha512" )
printf '<project/>\n' > "$REPO/$REL.pom"
( cd "$REPO/$(dirname "$REL")" && shasum -a 512 "$ART-$VERSION.pom" | awk '{print $1}' > "$ART-$VERSION.pom.sha512" )

# Any fake repository used by a case must also serve the Robolectric jar: on a cold runner the
# script derives the coordinate from it, and a case that omits it would fail for the wrong reason.
serve_robolectric() { # serve_robolectric <repo-dir>
  local r="$1"
  mkdir -p "$r/$(dirname "$RREL")"
  cp "$RJAR" "$r/$RREL.jar"
  ( cd "$r/$(dirname "$RREL")" && shasum -a 512 "robolectric-$RV.jar" | awk '{print $1}' > "robolectric-$RV.jar.sha512" )
}

seed() { # seed <m2dir> [extra env...]
  local m2="$1"; shift
  ROBOLECTRIC_M2_DIR="$m2" ROBOLECTRIC_MAVEN_REPO="file://$REPO" "$@" bash "$SEED"
}

# Read the jar-present output a run wrote, if any.
output_of() { sed -n 's/^jar-present=//p' "$1" 2>/dev/null | tail -1; }

# 1 + 2. COLD CACHE: the derived coordinate is fetched into the path Robolectric reads.
M2="$WORK/m2-cold"
seed "$M2" > "$WORK/cold.out" 2>&1
check_zero "a cold cache is seeded" $?
if [ -s "$M2/$REL.jar" ]; then ok "the jar lands at \$M2/$REL.jar"; else bad "no jar at $M2/$REL.jar"; fi
grep -q "$ART $VERSION" "$WORK/cold.out" && ok "the coordinate comes from the repo's pins ($VERSION)" || bad "coordinate not derived: $(cat "$WORK/cold.out")"
for ext in pom pom.sha512 jar.sha512; do
  [ -s "$M2/$REL.$ext" ] && ok "the $ext sidecar is installed too" || bad "missing $ext sidecar"
done

# 1b. THE DERIVATION IS LIVE, not a constant that happens to match today's pins. A copy of the repo
#     with a different sdk pin must ask for that SDK's jar. Without this, hardcoding today's
#     coordinate passes every other case here.
ALT="$WORK/alt"
mkdir -p "$ALT/.github/scripts" "$ALT/gradle" "$ALT/modules/services/voice/src/test/resources"
cp "$SEED" "$ALT/.github/scripts/robolectric-seed.sh"
cp "$DIR/gradle/libs.versions.toml" "$ALT/gradle/libs.versions.toml"
ALT_SDK=34
printf 'sdk=%s\n' "$ALT_SDK" > "$ALT/modules/services/voice/src/test/resources/robolectric.properties"
ALT_AV="$(awk -v sdk="$ALT_SDK" '$0 ~ ("bipush *" sdk "$"){w=1;n=0;next} w && /\/\/ String /{n++; if(n==1){print $NF; exit}}' "$T/prov.txt")"
ALT_BID="$(awk -v sdk="$ALT_SDK" '$0 ~ ("bipush *" sdk "$"){w=1;n=0;next} w && /\/\/ String /{n++; if(n==2){print $NF; exit}}' "$T/prov.txt")"
ALT_VERSION="$ALT_AV-robolectric-$ALT_BID-i7"
if [ -z "$ALT_AV" ] || [ "$ALT_VERSION" = "$VERSION" ]; then
  bad "cannot exercise the derivation: SDK $ALT_SDK yields no distinct coordinate"
else
  ALTREPO="$WORK/repo-alt"
  ALT_REL="org/robolectric/$ART/$ALT_VERSION/$ART-$ALT_VERSION"
  mkdir -p "$ALTREPO/$(dirname "$ALT_REL")"
  serve_robolectric "$ALTREPO"
  printf 'stand-in payload for the alternate sdk\n' > "$ALTREPO/$ALT_REL.jar"
  ( cd "$ALTREPO/$(dirname "$ALT_REL")" && shasum -a 512 "$ART-$ALT_VERSION.jar" | awk '{print $1}' > "$ART-$ALT_VERSION.jar.sha512" )
  printf '<project/>\n' > "$ALTREPO/$ALT_REL.pom"
  ( cd "$ALTREPO/$(dirname "$ALT_REL")" && shasum -a 512 "$ART-$ALT_VERSION.pom" | awk '{print $1}' > "$ART-$ALT_VERSION.pom.sha512" )
  ROBOLECTRIC_M2_DIR="$WORK/m2-alt" ROBOLECTRIC_MAVEN_REPO="file://$ALTREPO" \
    ROBOLECTRIC_SEED_ATTEMPTS=1 bash "$ALT/.github/scripts/robolectric-seed.sh" > "$WORK/alt.out" 2>&1
  if grep -q "$ART $ALT_VERSION" "$WORK/alt.out" && [ -s "$WORK/m2-alt/$ALT_REL.jar" ]; then
    ok "a different sdk pin selects and seeds a different coordinate ($ALT_VERSION)"
  else
    bad "the coordinate did not follow the sdk pin: $(head -2 "$WORK/alt.out")"
  fi
fi

# 2b. THE REAL CI START STATE: an EMPTY Gradle home AND an empty ~/.m2. Gradle has not fetched the
#     Robolectric jar yet, so the script must fetch that too -- with the same retries and checksum
#     discipline -- rather than depending on a prior build. This is the case that broke an earlier
#     version of the cache change, so it is asserted, not assumed.
COLD="$WORK/cold-gradle"
mkdir -p "$COLD"
M2="$WORK/m2-coldgradle"
GRADLE_USER_HOME="$COLD" ROBOLECTRIC_M2_DIR="$M2" ROBOLECTRIC_MAVEN_REPO="file://$REPO" \
  bash "$SEED" > "$WORK/coldgradle.out" 2>&1
check_zero "an empty Gradle home and empty ~/.m2 still seed" $?
if [ -s "$M2/$REL.jar" ]; then ok "the jar lands even with no prior Gradle build"; else bad "cold Gradle home produced no jar"; fi
grep -q "not in the Gradle cache; fetching it" "$WORK/coldgradle.out" \
  && ok "the Robolectric jar is fetched when Gradle has not resolved it" \
  || bad "the script did not fetch the Robolectric jar itself"

# 2c. That fetch FAILS CLOSED too: an unreachable repository with a cold Gradle home must not
#     silently fall back to a guessed coordinate.
GRADLE_USER_HOME="$COLD" ROBOLECTRIC_M2_DIR="$WORK/m2-coldfail" \
  ROBOLECTRIC_MAVEN_REPO="file://$WORK/no-such-repo" ROBOLECTRIC_SEED_ATTEMPTS=2 \
  bash "$SEED" > "$WORK/coldfail.out" 2>&1
check_nonzero "a cold Gradle home with an unreachable repository fails closed" $?
grep -q "robolectric-$RV.jar" "$WORK/coldfail.out" \
  && ok "the failure names the Robolectric jar it could not fetch" \
  || bad "failure does not name the Robolectric jar"

# 3. CORRUPT PAYLOAD: the checksum disagrees, so nothing may be installed.
BADREPO="$WORK/repo-bad"
mkdir -p "$BADREPO/$(dirname "$REL")"
serve_robolectric "$BADREPO"
cp "$REPO/$REL.pom" "$REPO/$REL.pom.sha512" "$REPO/$REL.jar.sha512" "$BADREPO/$(dirname "$REL")/"
printf 'truncated payload\n' > "$BADREPO/$REL.jar"
M2="$WORK/m2-corrupt"
ROBOLECTRIC_M2_DIR="$M2" ROBOLECTRIC_MAVEN_REPO="file://$BADREPO" bash "$SEED" > "$WORK/corrupt.out" 2>&1
check_nonzero "a checksum mismatch fails the step" $?
if [ ! -e "$M2/$REL.jar" ]; then ok "a corrupt jar is never installed"; else bad "a corrupt jar was installed"; fi
grep -qi "SHA-512" "$WORK/corrupt.out" && ok "the failure names the checksum" || bad "failure does not name the checksum"

# 4. INTERRUPTED DOWNLOAD: the jar is absent from the repository, so the fetch cannot complete.
PARTREPO="$WORK/repo-partial"
mkdir -p "$PARTREPO/$(dirname "$REL")"
serve_robolectric "$PARTREPO"
cp "$REPO/$REL.pom" "$REPO/$REL.pom.sha512" "$REPO/$REL.jar.sha512" "$PARTREPO/$(dirname "$REL")/"
M2="$WORK/m2-partial"
ROBOLECTRIC_M2_DIR="$M2" ROBOLECTRIC_MAVEN_REPO="file://$PARTREPO" ROBOLECTRIC_SEED_ATTEMPTS=2 \
  bash "$SEED" > "$WORK/partial.out" 2>&1
check_nonzero "an incomplete fetch fails the step" $?
if [ -z "$(find "$M2" -name '*.jar' 2>/dev/null)" ]; then ok "no partial jar is left behind"; else bad "a partial jar was left in the cache"; fi
# The sidecars must not be installed either: a half-populated directory is what a later run would
# mistake for a complete artifact. Downloading straight into the cache leaves these behind.
leftovers="$(find "$M2" -type f 2>/dev/null | wc -l | tr -d ' ')"
if [ "$leftovers" = 0 ]; then ok "an incomplete fetch installs nothing at all"; else bad "an incomplete fetch left $leftovers file(s) in the cache"; fi

# 5. RETRIES on the ANDROID-ALL fetch itself: the coordinate must be derivable (so the repository
#    serves the Robolectric jar) while the android-all artifact is absent. An entirely unreachable
#    repository would fail earlier, on the Robolectric jar, and prove nothing about this fetch.
RETRYREPO="$WORK/repo-noretryjar"
mkdir -p "$RETRYREPO"
serve_robolectric "$RETRYREPO"
M2="$WORK/m2-unreachable"
ROBOLECTRIC_M2_DIR="$M2" ROBOLECTRIC_MAVEN_REPO="file://$RETRYREPO" ROBOLECTRIC_SEED_ATTEMPTS=3 \
  bash "$SEED" > "$WORK/retry.out" 2>&1
check_nonzero "an unreachable repository fails closed" $?
tries="$(grep -c 'attempt .* for android-all-instrumented-.*\.jar failed' "$WORK/retry.out" || true)"
if [ "$tries" -ge 2 ]; then ok "the fetch is retried ($tries attempts logged)"; else bad "no retries logged ($tries)"; fi
grep -q "$ART-$VERSION" "$WORK/retry.out" && ok "the failure names the artifact it could not fetch" || bad "failure does not name the artifact"

# 6. WARM CACHE: a present jar means NO fetch, proven against a repository that does not exist.
M2="$WORK/m2-warm"
mkdir -p "$M2/$(dirname "$REL")"
for ext in jar jar.sha512 pom pom.sha512; do cp "$REPO/$REL.$ext" "$M2/$REL.$ext"; done
GRADLE_USER_HOME="$WARM_GHOME" ROBOLECTRIC_M2_DIR="$M2" ROBOLECTRIC_MAVEN_REPO="file://$WORK/no-such-repo" \
  bash "$SEED" > "$WORK/warm.out" 2>&1
check_zero "a warm cache needs no repository" $?
grep -q "already present" "$WORK/warm.out" && ok "a warm cache performs no fetch" || bad "a warm cache still fetched"

# 6b. A CACHED JAR THAT FAILS ITS DIGEST IS STILL NOT REFETCHED, AND THE RUN SAYS SO. A refetch of a
#     version the cache already holds with a published digest rewrites the same bytes and the same
#     verified digest, so it cannot change what the tests load -- it only re-downloads, gated behind
#     the speed floor (which is how a 60 MB jar came to be re-downloaded on a branch that does not
#     use it). What must not happen is silence: the run warns, on stderr and in the step summary.
M2="$WORK/m2-warmcorrupt"
mkdir -p "$M2/$(dirname "$REL")"
for ext in jar jar.sha512 pom pom.sha512; do cp "$REPO/$REL.$ext" "$M2/$REL.$ext"; done
printf 'truncated after a restore\n' > "$M2/$REL.jar"
printf 'this jar is unverifiable\n' > "$M2/$REL.jar.original"
cp "$M2/$REL.jar" "$M2/$REL.jar.before"
GRADLE_USER_HOME="$WARM_GHOME" ROBOLECTRIC_M2_DIR="$M2" ROBOLECTRIC_MAVEN_REPO="file://$WORK/no-such-repo" \
  GITHUB_STEP_SUMMARY="$WORK/warmcorrupt.summary" bash "$SEED" > "$WORK/warmcorrupt.out" 2>&1
check_zero "an unmatched cached jar does not fail the run it is asked for" $?
cmp -s "$M2/$REL.jar.before" "$M2/$REL.jar" \
  && ok "an unmatched cached jar is left exactly as the cache holds it" \
  || bad "an unmatched cached jar was rewritten"
grep -q "does not match its published sha512" "$WORK/warmcorrupt.out" \
  && ok "the mismatch is reported on stderr" \
  || bad "the mismatch was silent"
grep -q "does not match its published sha512" "$WORK/warmcorrupt.summary" 2>/dev/null \
  && ok "the mismatch reaches the step summary" \
  || bad "the mismatch did not reach the step summary"

# 6c. A cached jar with NO DIGEST is reported the same way, and is likewise not refetched: the digest
#     is what a refetch would have verified, and paying a download to re-establish it on a machine
#     inside the same step is the cost this script exists to avoid.
M2="$WORK/m2-warmpartial"
mkdir -p "$M2/$(dirname "$REL")"
printf 'jar with no digest beside it\n' > "$M2/$REL.jar"
cp "$M2/$REL.jar" "$M2/$REL.jar.before"
GRADLE_USER_HOME="$WARM_GHOME" ROBOLECTRIC_M2_DIR="$M2" ROBOLECTRIC_MAVEN_REPO="file://$WORK/no-such-repo" bash "$SEED" > "$WORK/warmpartial.out" 2>&1
check_zero "a cached jar with no digest does not fail the run" $?
cmp -s "$M2/$REL.jar.before" "$M2/$REL.jar" \
  && ok "the unverifiable cached jar is left in place" \
  || bad "an unverifiable cached jar was rewritten"
grep -q "no published sha512 beside it" "$WORK/warmpartial.out" \
  && ok "the missing digest is reported" \
  || bad "a jar with no digest passed silently"

# 6e. TWO SDKS SIDE BY SIDE: the all-modules step seeds the targetSdk default and the voice pin
#     into the same ~/.m2. A warm cache for EACH must fetch nothing (the old exactly-one-version-dir
#     check would have refetched or misread this state), and a corrupt jar in ONE version must
#     refetch only that one.
ALT_SDK2=34
ALT_AV2="$(awk -v sdk="$ALT_SDK2" '$0 ~ ("bipush *" sdk "$"){w=1;n=0;next} w && /\/\/ String /{n++; if(n==1){print $NF; exit}}' "$T/prov.txt")"
ALT_BID2="$(awk -v sdk="$ALT_SDK2" '$0 ~ ("bipush *" sdk "$"){w=1;n=0;next} w && /\/\/ String /{n++; if(n==2){print $NF; exit}}' "$T/prov.txt")"
ALT_VER2="$ALT_AV2-robolectric-$ALT_BID2-i7"
if [ -z "$ALT_AV2" ] || [ "$ALT_VER2" = "$VERSION" ]; then
  bad "cannot exercise the side-by-side cases: SDK $ALT_SDK2 yields no distinct coordinate"
else
  ALT_REL2="org/robolectric/$ART/$ALT_VER2/$ART-$ALT_VER2"
  mkdir -p "$REPO/$(dirname "$ALT_REL2")"
  printf 'stand-in payload for the second sdk\n' > "$REPO/$ALT_REL2.jar"
  ( cd "$REPO/$(dirname "$ALT_REL2")" && shasum -a 512 "$ART-$ALT_VER2.jar" | awk '{print $1}' > "$ART-$ALT_VER2.jar.sha512" )
  printf '<project/>\n' > "$REPO/$ALT_REL2.pom"
  ( cd "$REPO/$(dirname "$ALT_REL2")" && shasum -a 512 "$ART-$ALT_VER2.pom" | awk '{print $1}' > "$ART-$ALT_VER2.pom.sha512" )

  SHARED="$WORK/m2-sidebyside"
  seed "$SHARED" > "$WORK/sbs1.out" 2>&1
  check_zero "the default-pin seed runs into the shared cache" $?
  ROBOLECTRIC_M2_DIR="$SHARED" ROBOLECTRIC_MAVEN_REPO="file://$REPO" \
    ROBOLECTRIC_SDK="$ALT_SDK2" bash "$SEED" > "$WORK/sbs2.out" 2>&1
  check_zero "the ROBOLECTRIC_SDK-pinned seed runs into the same shared cache" $?
  [ -s "$SHARED/$REL.jar" ] && [ -s "$SHARED/$ALT_REL2.jar" ] \
    && ok "both version directories exist side by side" \
    || bad "side-by-side seeding incomplete"

  # Warm for BOTH, against a repository that does not exist: neither version may fetch.
  GRADLE_USER_HOME="$WARM_GHOME" ROBOLECTRIC_M2_DIR="$SHARED" ROBOLECTRIC_MAVEN_REPO="file://$WORK/no-such-repo" \
    bash "$SEED" > "$WORK/sbs-warm1.out" 2>&1
  check_zero "a warm shared cache needs no repository (default pin)" $?
  GRADLE_USER_HOME="$WARM_GHOME" ROBOLECTRIC_M2_DIR="$SHARED" ROBOLECTRIC_MAVEN_REPO="file://$WORK/no-such-repo" \
    ROBOLECTRIC_SDK="$ALT_SDK2" bash "$SEED" > "$WORK/sbs-warm2.out" 2>&1
  check_zero "a warm shared cache needs no repository (pinned sdk)" $?
  grep -q "already present" "$WORK/sbs-warm1.out" \
    && ok "the default-pin warm seed short-circuits" \
    || bad "the default-pin warm seed still fetched"
  grep -q "already present" "$WORK/sbs-warm2.out" \
    && ok "the pinned-sdk warm seed short-circuits" \
    || bad "the pinned-sdk warm seed still fetched"

  # Corrupt ONE version; the other stays warm. A run on the corrupted version reports it and leaves
  # the file alone; the healthy version is untouched by that run.
  printf 'truncated side-by-side payload\n' > "$SHARED/$ALT_REL2.jar"
  cp "$SHARED/$ALT_REL2.jar" "$WORK/corrupt-pinned.before"
  cp "$SHARED/$REL.jar" "$WORK/keep-default.jar"
  GRADLE_USER_HOME="$WARM_GHOME" ROBOLECTRIC_M2_DIR="$SHARED" ROBOLECTRIC_MAVEN_REPO="file://$WORK/no-such-repo" \
    ROBOLECTRIC_SDK="$ALT_SDK2" bash "$SEED" > "$WORK/sbs-refetch.out" 2>&1
  check_zero "a run on a version with a bad digest does not fail" $?
  grep -q "does not match its published sha512" "$WORK/sbs-refetch.out" \
    && ok "the corrupt pinned version is reported, not silently used" \
    || bad "the corrupt pinned version was silent"
  cmp -s "$WORK/corrupt-pinned.before" "$SHARED/$ALT_REL2.jar" \
    && ok "the corrupt pinned jar is left as the cache holds it" \
    || bad "the corrupt pinned jar was rewritten"
  cmp -s "$WORK/keep-default.jar" "$SHARED/$REL.jar" && ok "the healthy default version is untouched" || bad "the run disturbed the other version"

  # 9. A CACHE MISS IS NOT A REASON TO THROW AWAY A COMPLETE VERSION. The cache holds a complete
  #    version whose published digest is missing or does not match the file. A run needing it cannot
  #    use it, but a run needing a DIFFERENT version must not be made to refetch it -- that is what
  #    happened live: with two versions in the cache and one of them unmatched, a branch wanting the
  #    other version re-downloaded the jar to "repair" a version it does not use.
  SHARED2="$WORK/m2-mismatch"
  mkdir -p "$SHARED2"
  ROBOLECTRIC_M2_DIR="$SHARED2" ROBOLECTRIC_MAVEN_REPO="file://$REPO" bash "$SEED" > "$WORK/mm-seed.out" 2>&1
  check_zero "the default version seeds into a fresh cache" $?
  # Break the DEFAULT version's digest only, leaving a complete jar and a digest that does not match.
  printf '%0128d\n' 0 > "$SHARED2/$REL.jar.sha512"
  # A run needing the OTHER version must succeed WITHOUT a repository it could fetch from: that is the
  # whole point -- it must neither refetch its sibling nor fail on the sibling's bad digest. (The
  # sibling's own recovery is the case above, where a repository IS available.)
  ROBOLECTRIC_M2_DIR="$SHARED2" ROBOLECTRIC_MAVEN_REPO="file://$REPO" \
    ROBOLECTRIC_SDK="$ALT_SDK2" bash "$SEED" > "$WORK/mm-other.out" 2>&1
  check_zero "a run needing the other version, with an unmatched version in the cache, still succeeds" $?
  grep -q "does not match its published sha512" "$WORK/mm-other.out" \
    && bad "the run touched a sibling version it does not need" \
    || ok "the other version is not the cache's business"
  grep -q "FAIL" "$WORK/mm-other.out" \
    && bad "an unmatched version in the cache failed a run that does not need it" \
    || ok "an unmatched sibling does not fail a run that does not need it"
  [ -s "$SHARED2/$ALT_REL2.jar" ] && ok "the version the run needed was fetched" || bad "the needed version was not fetched"
  grep -q "$(printf '%0128d' 0)" "$SHARED2/$REL.jar.sha512" \
    && ok "the unmatched version was left alone" \
    || bad "the unmatched version was rewritten by a run that does not need it"
fi

# 6f. ROBOLECTRIC_SDK SET BUT EMPTY is an error naming the pin, not a silent fall-back to the voice
#     file (which would seed the wrong sdk and read as success).
ROBOLECTRIC_M2_DIR="$WORK/m2-emptypin" ROBOLECTRIC_MAVEN_REPO="file://$REPO" ROBOLECTRIC_SDK= \
  bash "$SEED" > "$WORK/emptypin.out" 2>&1
check_nonzero "a set-but-empty ROBOLECTRIC_SDK fails" $?
grep -q "ROBOLECTRIC_SDK is set but empty" "$WORK/emptypin.out" \
  && ok "the empty-pin failure names the variable" \
  || bad "the empty-pin failure is misleading: $(tail -1 "$WORK/emptypin.out")"

# 7. THE SDK SOURCE IS NAMED: a caller reading the log must see where sdk came from, so a wrong
#    seed is diagnosable without opening the script.
seed "$WORK/m2-source" > "$WORK/source.out" 2>&1
grep -q "from modules/services/voice/src/test/resources/robolectric.properties" "$WORK/source.out" \
  && ok "the unpinned seed names the voice pin as its sdk source" \
  || bad "the unpinned seed does not name its sdk source"
ROBOLECTRIC_M2_DIR="$WORK/m2-source2" ROBOLECTRIC_MAVEN_REPO="file://$REPO" ROBOLECTRIC_SDK="$SDK" \
  bash "$SEED" > "$WORK/source2.out" 2>&1
grep -q "from the ROBOLECTRIC_SDK pin" "$WORK/source2.out" \
  && ok "the pinned seed names ROBOLECTRIC_SDK as its sdk source" \
  || bad "the pinned seed does not name its sdk source"

# 6d. THE STEP OUTPUT A GATE WOULD READ (the Actions save job is gone; the seed still
#     reports jar-present, and that contract is what remains). hashFiles only sees files under GITHUB_WORKSPACE, so a
#     gate written against ~/.m2 is always empty and the save silently never runs. The script must
#     report presence itself, on every path: yes when a verified jar is in place, no when it failed.
GHO="$WORK/gho-cold"; : > "$GHO"
M2="$WORK/m2-out-cold"
GITHUB_OUTPUT="$GHO" ROBOLECTRIC_M2_DIR="$M2" ROBOLECTRIC_MAVEN_REPO="file://$REPO" \
  bash "$SEED" > "$WORK/out-cold.out" 2>&1
check_zero "a successful seed runs" $?
[ "$(output_of "$GHO")" = yes ] && ok "a successful seed reports jar-present=yes" || bad "seed reported '$(output_of "$GHO")' after seeding"

GHO="$WORK/gho-warm"; : > "$GHO"
M2="$WORK/m2-out-warm"
mkdir -p "$M2/$(dirname "$REL")"
for ext in jar jar.sha512 pom pom.sha512; do cp "$REPO/$REL.$ext" "$M2/$REL.$ext"; done
GITHUB_OUTPUT="$GHO" GRADLE_USER_HOME="$WARM_GHOME" ROBOLECTRIC_M2_DIR="$M2" ROBOLECTRIC_MAVEN_REPO="file://$WORK/no-such-repo" \
  bash "$SEED" > "$WORK/out-warm.out" 2>&1
check_zero "a warm cache runs" $?
[ "$(output_of "$GHO")" = yes ] && ok "a warm cache also reports jar-present=yes" || bad "warm cache reported '$(output_of "$GHO")'"

GHO="$WORK/gho-fail"; : > "$GHO"
GITHUB_OUTPUT="$GHO" ROBOLECTRIC_M2_DIR="$WORK/m2-out-fail" \
  ROBOLECTRIC_MAVEN_REPO="file://$RETRYREPO" ROBOLECTRIC_SEED_ATTEMPTS=1 \
  bash "$SEED" > "$WORK/out-fail.out" 2>&1
check_nonzero "a failed seed fails" $?
[ "$(output_of "$GHO")" = no ] \
  && ok "a failed seed reports jar-present=no, so nothing empty is cached" \
  || bad "failed seed reported '$(output_of "$GHO")' instead of no"

# 10. THE SDK DERIVATION (derive-test-sdk-list.sh): the set the all-modules step seeds must come
#     from the tree. A bracketed VERSION_CODES name, a numeric list, and an unknown name that must
#     fail rather than be skipped — a skipped SDK ships a step that waits on rate-limited egress.
FIXT="$WORK/fixture"
mkdir -p "$FIXT/app/src/test/java" "$FIXT/app/src/sharedTest/kotlin" "$FIXT/app/src/main/java" \
       "$FIXT/modules/a/src/test/java" "$FIXT/modules/b/src/test/resources" "$FIXT/wear/src/test/java" \
       "$FIXT/wear/src/test/resources"
# wear is deliberately NOT included: an excluded module's test sources must contribute nothing.
printf 'include(":app")\ninclude(":modules:a")\ninclude(":modules:b")\n' > "$FIXT/settings.gradle.kts"
printf 'ext {\n  set("targetSdkVersion", 36)\n  set("targetSdkVersionWear", 45)\n}\n' > "$FIXT/dependencies.gradle.kts"
printf 'sdk=30\n' > "$FIXT/modules/b/src/test/resources/robolectric.properties"
printf 'sdk=46\n' > "$FIXT/wear/src/test/resources/robolectric.properties"
printf '@Config(sdk = [Build.VERSION_CODES.TIRAMISU])\n' > "$FIXT/app/src/test/java/A.kt"
printf '@Config(sdk = [31, 32])\n' > "$FIXT/modules/a/src/test/java/B.kt"
# A bracket group split across lines (seen in real suites) must still be covered...
printf '@Config(\n  sdk = [\n    Build.VERSION_CODES.UPSIDE_DOWN_CAKE,\n  ],\n)\n' > "$FIXT/app/src/sharedTest/kotlin/C.kt"
# ...and a pin under a top-level module outside modules/ too...
printf '@Config(sdk = [Build.VERSION_CODES.VANILLA_ICE_CREAM])\n' > "$FIXT/wear/src/test/java/W.kt"
# ...while a pin in src/main must NOT count: scanning src/main would fail the step on the
# unmapped name P, and the exact-set check below catches it either way.
printf '@Config(sdk = [Build.VERSION_CODES.P])\n' > "$FIXT/app/src/main/java/M.kt"
# 30 comes ONLY from the properties pin, 34 ONLY from the sharedTest multi-line bracket,
# 36 from the base targetSdk: delete any fixture file and its level drops out of the set.
# wear is excluded from settings.gradle.kts, so its test pin (35) and its variant pin
# targetSdkVersionWear (45, deliberately distinctive) must NOT appear: seeding an SDK nothing
# consumes ships dead jars, and the exact-set check fails the step if they leak in.
DERIVED="$(bash "$DIR/.buildkite/commands/derive-test-sdk-list.sh" "$FIXT" 2>&1)"
if [ "$DERIVED" = "30
31
32
33
34
36" ]; then
  ok "the derivation covers included modules only, multi-line brackets, sharedTest and top-level modules, and ignores src/main and excluded modules"
else
  bad "derivation wrong: $DERIVED"
fi
# A robolectric.properties pin under the EXCLUDED wear module (46) must be absent too.
if echo "$DERIVED" | grep -qx 46; then
  bad "an excluded module's robolectric.properties pin leaked into the set: $DERIVED"
else
  ok "an excluded module's robolectric.properties pin is ignored"
fi
# An EXCLUDED module (wear) contributes neither its test pins nor its variant targetSdk; adding
# it to settings brings both back, proving the include list drives the set, not a hardcoded
# module list.
printf 'include(":app")\ninclude(":modules:a")\ninclude(":modules:b")\ninclude(":wear")\n' > "$FIXT/settings.gradle.kts"
DERIVED="$(bash "$DIR/.buildkite/commands/derive-test-sdk-list.sh" "$FIXT" 2>&1)"
if [ "$DERIVED" = "30
31
32
33
34
35
36
45
46" ]; then
  ok "including wear restores its test, variant-targetSdk and properties pins"
else
  bad "wear include did not restore 35/45/46: $DERIVED"
fi
printf 'include(":app")\ninclude(":modules:a")\ninclude(":modules:b")\n' > "$FIXT/settings.gradle.kts"
# A MULTI-ARGUMENT include line is a form the parser does not handle: every parsed module would
# silently drop out, so the step must fail and say so, not seed a short set.
printf 'include(":app", ":modules:a")\ninclude(":modules:b")\n' > "$FIXT/settings.gradle.kts"
DERIVED="$(bash "$DIR/.buildkite/commands/derive-test-sdk-list.sh" "$FIXT" 2>&1)"
DERIVED_RC=$?
if [ "$DERIVED_RC" != 0 ] && echo "$DERIVED" | grep -q "include parsing mismatch"; then
  ok "a multi-argument include line fails the step, naming the mismatch"
else
  bad "a multi-argument include line did not fail: rc=$DERIVED_RC out=$DERIVED"
fi
printf 'include(":app")\ninclude(":modules:a")\ninclude(":modules:b")\n' > "$FIXT/settings.gradle.kts"
printf '@Config(sdk = [Build.VERSION_CODES.CUR_DEVELOPMENT])\n' > "$FIXT/modules/a/src/test/java/B.kt"
DERIVED="$(bash "$DIR/.buildkite/commands/derive-test-sdk-list.sh" "$FIXT" 2>&1)"
DERIVED_RC=$?
if [ "$DERIVED_RC" != 0 ]; then
  ok "an unmapped VERSION_CODES name fails the step (exit $DERIVED_RC)"
else
  bad "an unknown sdk name exited 0"
fi
if echo "$DERIVED" | grep -q "not in the mapping table"; then
  ok "an unmapped VERSION_CODES name says which name was unmapped"
else
  bad "an unknown sdk name was not reported: $DERIVED"
fi
# A @Config pin in a form the derivation does not parse (Java-style scalar, intArrayOf) would
# silently miss its jar, so it must fail the step and name the file.
printf '@Config(sdk = 28)\n' > "$FIXT/app/src/test/java/A.kt"
# stderr only: the FAIL line must reach the step log even when the caller captures stdout.
DERIVED_RC=0
DERIVED_ERR="$(bash "$DIR/.buildkite/commands/derive-test-sdk-list.sh" "$FIXT" 2>&1 >/dev/null)" || DERIVED_RC=$?
if [ "$DERIVED_RC" != 0 ] && echo "$DERIVED_ERR" | grep -q "unparsed @Config sdk form"; then
  ok "a Java-style scalar @Config(sdk = 28) fails the step, naming the file on stderr"
else
  bad "a Java-style scalar sdk pin did not fail on stderr: rc=$DERIVED_RC err=$DERIVED_ERR"
fi
printf '@Config(sdk = intArrayOf(28, 29))\n' > "$FIXT/app/src/test/java/A.kt"
DERIVED_RC=0
DERIVED_ERR="$(bash "$DIR/.buildkite/commands/derive-test-sdk-list.sh" "$FIXT" 2>&1 >/dev/null)" || DERIVED_RC=$?
if [ "$DERIVED_RC" != 0 ] && echo "$DERIVED_ERR" | grep -q "unparsed @Config sdk form"; then
  ok "an intArrayOf @Config sdk pin fails the step"
else
  bad "an intArrayOf sdk pin did not fail on stderr: rc=$DERIVED_RC err=$DERIVED_ERR"
fi
# The exact case the ruling names: a JAVA test source with a scalar pin, which the parser's
# *.kt find would skip entirely.
rm "$FIXT/app/src/test/java/A.kt"
printf '@Config(sdk = 28)\n' > "$FIXT/app/src/test/java/T.java"
DERIVED_RC=0
DERIVED_ERR="$(bash "$DIR/.buildkite/commands/derive-test-sdk-list.sh" "$FIXT" 2>&1 >/dev/null)" || DERIVED_RC=$?
if [ "$DERIVED_RC" != 0 ] && echo "$DERIVED_ERR" | grep -q "unparsed @Config sdk form"; then
  ok "a scalar pin in a .java test source fails the step"
else
  bad "a .java scalar sdk pin did not fail: rc=$DERIVED_RC err=$DERIVED_ERR"
fi
rm "$FIXT/app/src/test/java/T.java"
printf '@Config(sdk = [Build.VERSION_CODES.TIRAMISU])\n' > "$FIXT/app/src/test/java/A.kt"
printf '@Config(sdk = [31, 32])\n' > "$FIXT/modules/a/src/test/java/B.kt"
DERIVED="$(bash "$DIR/.buildkite/commands/derive-test-sdk-list.sh" "$FIXT" 2>&1)"
DERIVED_RC=$?
if [ "$DERIVED_RC" = 0 ]; then
  ok "a bracketed @Config sdk pin still passes"
else
  bad "bracketed sdk pin broke the step: $DERIVED"
fi

# 8. THE CONTROLS RUN WHEN THE PINS CHANGE. The seed derives its coordinate from the version catalog
#    and robolectric.properties; if a bump does not trigger this job, the derivation is unguarded
#    exactly when it matters. Both the PR path filter and the in-job queue scope must cover them.
cat > "$WORK/scope.rb" <<'RUBY'
  wf = YAML.load_file(ARGV[0])
  on = wf["on"] || wf[true]
  paths = on["pull_request"]["paths"]
  pins = %w[gradle/libs.versions.toml modules/services/voice/src/test/resources/robolectric.properties]
  pins.each do |p|
    abort "PR path filter misses #{p}" unless paths.include?(p)
  end
  # A change to the hosted pipeline itself must run the controls too — a YAML-only edit that
  # skips the controls ships an unguarded pipeline change.
  abort "PR path filter misses .buildkite/**" unless paths.include?(".buildkite/**")
  # The in-job scope decides for merge_group, where there is no path filter at all.
  scope = wf["jobs"]["controls"]["steps"].map { |s| s["run"].to_s }.find { |r| r.include?("run=true") }
  abort "no in-job scope decision found" unless scope
  regex = scope[/'(\^[^']*)'/, 1]
  abort "cannot read the scope regex" unless regex
  re = Regexp.new(regex)
  pins.each { |p| abort "queue scope misses #{p}" unless re.match?(p) }
  abort "queue scope misses the hosted pipeline (.buildkite/pipeline.hosted.yml)" unless re.match?(".buildkite/pipeline.hosted.yml")
  puts "both pins trigger the controls, on PRs and in the queue"
RUBY
ruby -ryaml "$WORK/scope.rb" "$DIR/.github/workflows/release-script-controls.yml" > "$WORK/scope.out" 2>&1
check_zero "a pin bump runs the seed control on PRs and in the merge queue" $?
sed 's/^/    /' "$WORK/scope.out"

# 9. THE DIGEST TOOL IS NOT ASSUMED. The hosted Linux image (see .buildkite/pipeline.hosted.yml)
#    has coreutils' `sha512sum` but no Perl `shasum`; macOS runners have the opposite. The seed
#    must verify with whichever exists and must fail with a CLEAR error when neither does — a
#    bare "command not found" from inside the retry loop reads as a network problem.
fakebin() { # fakebin <dest> [tool...]; excludes shasum unless named
  local d="$1"; shift; mkdir -p "$d"
  local t src
  for t in bash curl tr awk sed find wc sort head tail grep unzip mkdir rm cp mv sleep cat openssl shasum sha512sum dirname basename uname mktemp readlink javap java "$@"; do
    src="$(command -v "$t" 2>/dev/null)" || continue
    ln -sf "$src" "$d/$t"
  done
  rm -f "$d/shasum"
}
sha512sum_shim() { # a minimal coreutils-style sha512sum, via openssl (macOS has no sha512sum)
  rm -f "$1"
  cat > "$1" <<'SHIM'
#!/bin/bash
exec "$(command -v openssl)" dgst -r -sha512 "$@"
SHIM
  chmod +x "$1"
}
# Case A: shasum ABSENT, a real sha512sum present -> the seed still verifies and installs.
BIN_A="$WORK/bin-noshasum"; fakebin "$BIN_A"; sha512sum_shim "$BIN_A/sha512sum"
M2_A="$WORK/m2-noshasum"
ROBOLECTRIC_M2_DIR="$M2_A" ROBOLECTRIC_MAVEN_REPO="file://$REPO" PATH="$BIN_A" bash "$SEED" > "$WORK/noshasum.out" 2>&1
check_zero "a shasum-less environment still seeds (sha512sum accepted)" $?
[ -s "$M2_A/$REL.jar" ] && ok "the shasum-less seed installs the digest-verified jar" || bad "shasum-less seed installed nothing"
# Case B: NEITHER tool -> fail closed with an error naming the requirement, not mid-retry.
BIN_B="$WORK/bin-notools"; fakebin "$BIN_B"; rm -f "$BIN_B/sha512sum"
M2_B="$WORK/m2-notools"
ROBOLECTRIC_M2_DIR="$M2_B" ROBOLECTRIC_MAVEN_REPO="file://$REPO" PATH="$BIN_B" bash "$SEED" > "$WORK/notools.out" 2>&1
check_nonzero "with neither digest tool the seed fails closed" $?
grep -qi "digest" "$WORK/notools.out" && ok "the no-tool failure names the digest requirement" || bad "no-tool failure is not diagnosable: $(tail -1 "$WORK/notools.out")"
grep -q "attempt 1/" "$WORK/notools.out" && bad "the no-tool run downloaded before discovering the missing tool" || ok "the no-tool run fails before any download"
[ -e "$M2_B/$REL.jar" ] && bad "the no-tool run left a jar behind" || ok "the no-tool run installs nothing"

# 8. THE DOWNLOAD IS BOUNDED AGAINST A STALLING SERVER: a connection that stays open but stops
#    sending bytes must fail the fetch in minutes via the speed floor, not hold the step for
#    --max-time (900s default). Small bounds here keep the control itself quick.
STALL_PORT_FILE="$WORK/stall.port"
python3 - "$WORK" <<'PY' &
import socketserver, sys, time, re
work = sys.argv[1]
class H(socketserver.BaseRequestHandler):
    def handle(self):
        try:
            data = self.request.recv(65536)
            path = re.search(rb'GET (\S+)', data).group(1).decode()
        except Exception:
            return
        if path.endswith('.jar'):
            self.request.sendall(b'HTTP/1.1 200 OK\r\nContent-Length: 104857600\r\n\r\n' + b'x' * 2048)
            time.sleep(600)          # connection open, bytes stopped: the stall
        else:
            self.request.sendall(b'HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n')
class S(socketserver.ThreadingTCPServer):
    allow_reuse_address = True
srv = S(('127.0.0.1', 0), H)
open(work + '/stall.port', 'w').write(str(srv.server_address[1]))
srv.serve_forever()
PY
STALL_SERVER=$!
for i in $(seq 1 50); do [ -s "$STALL_PORT_FILE" ] && break; sleep 0.2; done
STALL_PORT="$(cat "$STALL_PORT_FILE")"
M2="$WORK/m2-stall"
START="$(date +%s)"
GRADLE_USER_HOME="$WARM_GHOME" ROBOLECTRIC_M2_DIR="$M2" \
  ROBOLECTRIC_MAVEN_REPO="http://127.0.0.1:$STALL_PORT" \
  ROBOLECTRIC_SEED_ATTEMPTS=1 ROBOLECTRIC_SEED_MAX_TIME=600 \
  ROBOLECTRIC_SEED_SPEED_LIMIT=1024 ROBOLECTRIC_SEED_SPEED_TIME=3 \
  bash "$SEED" > "$WORK/stall.out" 2>&1
RC=$?
END="$(date +%s)"
ELAPSED=$((END - START))
check_nonzero "a stalling download fails the seed" $RC
if [ "$ELAPSED" -lt 120 ]; then ok "the stall is bounded by the speed floor (${ELAPSED}s, far under the 600s max-time)"; else bad "the stall held for ${ELAPSED}s -- the speed floor is not bounding"; fi
grep -q "attempt 1/" "$WORK/stall.out" && ok "the stalled fetch is reported as a named attempt" || bad "the stall failure is not reported as a fetch attempt"
kill "$STALL_SERVER" 2>/dev/null || true

echo "$PASS passed, $FAIL failed"
[ "$FAIL" = 0 ]
