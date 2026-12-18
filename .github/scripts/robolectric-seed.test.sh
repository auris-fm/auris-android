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
mkdir -p "$WORK"
trap 'rm -rf "$WORK"' EXIT

# HOME IS NEVER THE REAL ONE. The seed links $HOME/.m2/repository to its cache, and this suite runs
# it dozens of times. With the real HOME that would fail every case on a machine that has a normal
# ~/.m2, and on one that doesn't it would replace ~/.m2/repository with a link into $WORK and leave
# it dangling when the trap fires. Exported once, before any case runs.
HOME="$WORK/home"
export HOME
mkdir -p "$HOME"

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

# 3b. CORRUPT THEN GOOD: a bad-but-complete file must not doom the later attempts. Resuming a
#     full-length wrong file appends nothing (or answers 416), so every attempt would fail the same
#     way; the seed must discard it and start clean, then succeed on the next attempt.
SWREPO="$WORK/repo-switch"
mkdir -p "$SWREPO/$(dirname "$REL")"
serve_robolectric "$SWREPO"
cp "$REPO/$REL.pom" "$REPO/$REL.pom.sha512" "$REPO/$REL.jar.sha512" "$SWREPO/$(dirname "$REL")/"
# Same length as the real jar, different bytes: a resume would see a "complete" file.
dd if=/dev/zero of="$SWREPO/$REL.jar" bs=1 count="$(wc -c < "$REPO/$REL.jar" | tr -d ' ')" 2>/dev/null
echo "--- serving corrupt payload of the true length" >&2
M2="$WORK/m2-switch"
ROBOLECTRIC_M2_DIR="$M2" ROBOLECTRIC_MAVEN_REPO="file://$SWREPO" ROBOLECTRIC_SEED_ATTEMPTS=3 \
  bash "$SEED" > "$WORK/switch.out" 2>&1 &
SEEDPID=$!
# Wait for the first mismatch, then swap in the good jar for the retry.
for _ in $(seq 1 400); do
  grep -q "SHA-512 mismatch" "$WORK/switch.out" 2>/dev/null && break
  sleep 0.05
done
cp "$REPO/$REL.jar" "$SWREPO/$REL.jar"
wait "$SEEDPID"; SWST=$?
if [ "$SWST" = 0 ] && [ -s "$M2/$REL.jar" ]; then
  ok "a corrupt-then-good transfer seeds the jar on a later attempt"
else
  bad "a corrupt first attempt still doomed the retry ($(tail -3 "$WORK/switch.out"))"
fi
grep -q "discarding it and refetching" "$WORK/switch.out" \
  && ok "and the corrupt file was discarded rather than resumed" \
  || bad "the corrupt file was not discarded"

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

# 6b. A CACHED JAR THAT FAILS ITS DIGEST IS NOT WARM. Presence alone is what let a truncated file be
#     treated as cached in the first place, so the warm short circuit must verify, and refetch when
#     the digest disagrees.
M2="$WORK/m2-warmcorrupt"
mkdir -p "$M2/$(dirname "$REL")"
for ext in jar jar.sha512 pom pom.sha512; do cp "$REPO/$REL.$ext" "$M2/$REL.$ext"; done
printf 'truncated after a restore\n' > "$M2/$REL.jar"
ROBOLECTRIC_M2_DIR="$M2" ROBOLECTRIC_MAVEN_REPO="file://$REPO" bash "$SEED" > "$WORK/warmcorrupt.out" 2>&1
check_zero "a cached jar failing its digest is refetched" $?
grep -q "fails its checksum; refetching" "$WORK/warmcorrupt.out" \
  && ok "the warm check verifies the digest rather than trusting presence" \
  || bad "the warm check did not notice the corrupt cached jar"
cmp -s "$REPO/$REL.jar" "$M2/$REL.jar" && ok "the refetched jar matches the repository" || bad "the corrupt jar was left in place"

# 6c. A cached jar with NO DIGEST cannot be verified, so it must be refetched, not trusted. This is
#     the state an interrupted download leaves, and treating it as warm is how a truncated jar gets
#     used.
M2="$WORK/m2-warmpartial"
mkdir -p "$M2/$(dirname "$REL")"
printf 'jar with no digest beside it\n' > "$M2/$REL.jar"
ROBOLECTRIC_M2_DIR="$M2" ROBOLECTRIC_MAVEN_REPO="file://$REPO" bash "$SEED" > "$WORK/warmpartial.out" 2>&1
check_zero "a cached jar with no digest is refetched" $?
cmp -s "$REPO/$REL.jar" "$M2/$REL.jar" \
  && ok "the unverifiable cached jar was replaced" \
  || bad "an unverifiable cached jar was trusted"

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

  # Corrupt ONE version; the other stays warm. The pinned seed refetches only its own version and
  # must not touch the healthy one.
  printf 'truncated side-by-side payload\n' > "$SHARED/$ALT_REL2.jar"
  cp "$SHARED/$REL.jar" "$WORK/keep-default.jar"
  ROBOLECTRIC_M2_DIR="$SHARED" ROBOLECTRIC_MAVEN_REPO="file://$REPO" \
    ROBOLECTRIC_SDK="$ALT_SDK2" bash "$SEED" > "$WORK/sbs-refetch.out" 2>&1
  check_zero "a corrupt jar in one version refetches that version" $?
  grep -q "fails its checksum; refetching" "$WORK/sbs-refetch.out" \
    && ok "the corrupt pinned version is refetched" \
    || bad "the corrupt pinned version was treated as warm"
  cmp -s "$REPO/$ALT_REL2.jar" "$SHARED/$ALT_REL2.jar" && ok "the pinned version is repaired" || bad "the corrupt pinned jar was left in place"
  cmp -s "$WORK/keep-default.jar" "$SHARED/$REL.jar" && ok "the healthy default version is untouched" || bad "the refetch disturbed the other version"

  # 9. A SIBLING'S STATE IS NOT THIS RUN'S BUSINESS. A version in the shared cache has a complete jar
  #    and a digest that does not match. A run needing the OTHER version must fetch exactly its own
  #    version and leave the sibling's files untouched: not refetch them, not fail because of them.
  printf '%0128d\n' 0 > "$SHARED/$REL.jar.sha512"
  cp "$SHARED/$REL.jar" "$WORK/mm-sibling.before"
  cp "$SHARED/$REL.jar.sha512" "$WORK/mm-sibling-digest.before"
  rm -f "$SHARED/$ALT_REL2.jar"
  ROBOLECTRIC_M2_DIR="$SHARED" ROBOLECTRIC_MAVEN_REPO="file://$REPO" \
    ROBOLECTRIC_SDK="$ALT_SDK2" bash "$SEED" > "$WORK/mm-other.out" 2>&1
  check_zero "a run needing the other version succeeds with an unmatched sibling in the cache" $?
  [ -s "$SHARED/$ALT_REL2.jar" ] && ok "the version the run needed was fetched" || bad "the needed version was not fetched"
  cmp -s "$WORK/mm-sibling.before" "$SHARED/$REL.jar" \
    && ok "the unmatched sibling's jar is untouched" \
    || bad "the run rewrote a sibling version it does not need"
  cmp -s "$WORK/mm-sibling-digest.before" "$SHARED/$REL.jar.sha512" \
    && ok "the unmatched sibling's digest is untouched" \
    || bad "the run rewrote a sibling version's digest"

  # A NEEDED VERSION THAT CANNOT BE VERIFIED FAILS LOUDLY: after its own refetch attempt, never by
  # trusting the file that did not match, and never by proceeding into the tests.
  printf '%0128d\n' 0 > "$SHARED/$ALT_REL2.jar.sha512"
  ROBOLECTRIC_M2_DIR="$SHARED" ROBOLECTRIC_MAVEN_REPO="file://$WORK/no-such-repo" \
    ROBOLECTRIC_SDK="$ALT_SDK2" bash "$SEED" > "$WORK/mm-fail.out" 2>&1
  check_nonzero "a needed version that cannot be verified fails the step" $?
  grep -q "FAIL" "$WORK/mm-fail.out" && ok "the failure is loud" || bad "the failure is silent"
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
  # ln is here because the seed links $HOME/.m2/repository to its cache: a harness that omits it
  # is asserting the seed works without a tool it now needs, which is not the case being tested.
  for t in bash curl tr awk sed find wc sort head tail grep unzip mkdir rm cp mv sleep cat openssl shasum sha512sum dirname basename uname mktemp readlink ln javap java "$@"; do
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
#    --max-time (3000s default). Small bounds here keep the control itself quick.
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
            open(work + '/stall.served', 'w').write(path)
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
STALL_PORT="$(cat "$STALL_PORT_FILE" 2>/dev/null)"
# A missing port means the server never came up; curl against an empty port would fail instantly
# and every check below would pass for the wrong reason.
[ -n "$STALL_PORT" ] || { bad "the stall server never wrote its port"; STALL_PORT=1; }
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
# The control must prove a stall really happened: the server saw the jar request and then hung.
[ -s "$WORK/stall.served" ] \
  && ok "the server received the jar request before stalling" \
  || bad "the server never received the jar request: the case did not exercise a stall"
kill "$STALL_SERVER" 2>/dev/null || true

# 10. A TIMED-OUT ATTEMPT RESUMES. A slow proxy cannot deliver a large jar inside one --max-time; the
#     attempts must add up, not each restart at zero (BK 454: 130 of 220 MB downloaded, thrown away,
#     four times). The server here serves the first request only half the jar and then stalls, with the
#     max time set low so attempt 1 dies mid-transfer; attempt 2 must send a Range request and finish.
RESUME_PORT_FILE="$WORK/resume.port"
RESUME_PAYLOAD="$WORK/resume.payload"
head -c 300000 /dev/urandom > "$RESUME_PAYLOAD"
python3 - "$WORK" "$RESUME_PAYLOAD" <<'PY' &
import http.server, os, re, socketserver, sys, threading, time
work, payload_path = sys.argv[1], sys.argv[2]
payload = open(payload_path, 'rb').read()
state = {"hits": 0}
lock = threading.Lock()
class H(http.server.BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.0"
    def log_message(self, *a): pass
    def do_GET(self):
        if self.path.endswith('.sha512'):
            body = __import__('hashlib').sha512(payload).hexdigest().encode() + b"\n"
            self.send_response(200); self.send_header("Content-Length", str(len(body))); self.end_headers()
            self.wfile.write(body); return
        rng = self.headers.get('Range')
        with lock:
            state["hits"] += 1
            first = state["hits"] == 1
        start = 0
        if rng:
            m = re.match(r'bytes=(\d+)-', rng)
            if m: start = int(m.group(1))
        body = payload[start:]
        with open(work + '/resume.server.log', 'a') as fh:
            fh.write(("206" if rng else "200") + " " + str(start) + "\n")
        if rng:
            self.send_response(206)
            self.send_header("Content-Range", "bytes %d-%d/%d" % (start, len(payload)-1, len(payload)))
        else:
            self.send_response(200)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        if not rng:
            # Every un-ranged request stalls half way. curl --retry must not be able to finish it
            # within one invocation, or the loop never gets to make its own resuming attempt and
            # the case would pass without our -C - ever being used.
            self.wfile.write(body[:len(body)//2]); self.wfile.flush()
            time.sleep(30)          # die mid-transfer: the attempt times out with a partial file
            return
        self.wfile.write(body)
class S(socketserver.ThreadingTCPServer):
    allow_reuse_address = True
srv = S(('127.0.0.1', 0), H)
open(work + '/resume.port', 'w').write(str(srv.server_address[1]))
srv.serve_forever()
PY
RESUME_SERVER=$!
for i in $(seq 1 50); do [ -s "$RESUME_PORT_FILE" ] && break; sleep 0.2; done
RESUME_PORT="$(cat "$RESUME_PORT_FILE")"
M2="$WORK/m2-resume"
SUMDIR="$WORK/resume-repo"
mkdir -p "$SUMDIR/$(dirname "$REL")"
GRADLE_USER_HOME="$WARM_GHOME" ROBOLECTRIC_M2_DIR="$M2" \
  ROBOLECTRIC_MAVEN_REPO="http://127.0.0.1:$RESUME_PORT" \
  ROBOLECTRIC_SEED_ATTEMPTS=3 ROBOLECTRIC_SEED_MAX_TIME=4 \
  ROBOLECTRIC_SEED_SPEED_LIMIT=0 ROBOLECTRIC_SEED_SPEED_TIME=0 \
  bash "$SEED" > "$WORK/resume.out" 2>&1
check_zero "a transfer that times out mid-way completes on a later attempt" $?
# Assert on what the server saw, not on the attempt counter. `curl --retry N` retries inside a
# single invocation, so the loop's own "attempt 2" line only appears when curl itself gives up --
# asserting on it would test curl's retry policy, not our resume. What matters is that a Range
# request reached the server (proof that a partial file was there to resume from) and that the
# installed jar is byte-identical to the payload.
grep -q "^206 " "$WORK/resume.server.log" \
  && ok "a resumed request reached the server with a Range header" \
  || bad "no Range request: the partial file was discarded instead of resumed"
# And the jar on disk must be whole. curl can exit 0 having written fewer bytes than promised, so
# the digest check in the script is what makes this true; assert it separately from the exit code.
[ "$(wc -c < "$M2/$REL.jar" | tr -d ' ')" = "300000" ] \
  && ok "the resumed jar is the full size" \
  || bad "the jar is $(wc -c < "$M2/$REL.jar") bytes, not the full 300000"
cmp -s "$RESUME_PAYLOAD" "$M2/$REL.jar" \
  && ok "the resumed download is byte-identical to what the server holds" \
  || bad "the resumed download is corrupt (resumption restarted or overlapped)"
kill "$RESUME_SERVER" 2>/dev/null || true

# 11. A COMPLETE JAR MUST SURVIVE A DIGEST FETCH THAT FAILS. The jar arrives in full, then the .sha512
#     request fails once. If that failure is treated as a failed *transfer*, the complete jar is kept
#     and the next attempt's `-C -` asks for bytes past the end, gets a 416, and curl -f makes that an
#     error -- so every later attempt fails the same way and the seed never recovers. The digest has to
#     be fetched in its own step, so only a failed jar transfer keeps a partial file.
DIGEST_PORT_FILE="$WORK/digest.port"
DIGEST_PAYLOAD="$WORK/digest.payload"
head -c 200000 /dev/urandom > "$DIGEST_PAYLOAD"
python3 - "$WORK" "$DIGEST_PAYLOAD" "$REPO/$REL" <<'PY' &
import hashlib, http.server, os, socketserver, sys, threading
work, payload_path, artifact = sys.argv[1], sys.argv[2], sys.argv[3]
payload = open(payload_path, 'rb').read()
state = {"jar_hits": 0, "digest_hits": 0, "served_full": 0}
lock = threading.Lock()
def serve_file(self, path):
    # Truthful bytes per artifact: the pom side comes from the real repo, so this case tests
    # only the jar's digest failure.
    name = path.lstrip('/')
    if name.endswith('.jar.sha512'):
        body = hashlib.sha512(payload).hexdigest().encode() + b"\n"
    elif name.endswith('.pom.sha512'):
        with open(artifact + '.pom', 'rb') as f: body = hashlib.sha512(f.read()).hexdigest().encode() + b"\n"
    elif name.endswith('.jar'):
        body = payload
    else:
        with open(artifact + '.pom', 'rb') as f: body = f.read()
    self.send_response(200); self.send_header("Content-Length", str(len(body))); self.end_headers()
    self.wfile.write(body)
class H(http.server.BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.0"
    def log_message(self, *a): pass
    def do_GET(self):
        if self.path.endswith('.jar.sha512'):
            # The JAR's digest fails, once per retry exhaustion: curl --retry retries inside one
            # invocation, so a single failure never reaches our loop.
            with lock:
                state["digest_hits"] += 1
                first = state["digest_hits"] <= 4
            if first:
                # The digest fetch itself fails once, after the jar is already complete on disk.
                self.send_response(500); self.send_header("Content-Length", "0"); self.end_headers()
                return
            serve_file(self, self.path); return
        # Pom transfers and the pom's digest come before the jar counter: a pom download must not
        # count as "the jar served in full", or ranged-after-complete stops meaning what it says.
        if not self.path.endswith('.jar'):
            serve_file(self, self.path); return
        rng = self.headers.get('Range')
        with lock:
            state["jar_hits"] += 1
            already_complete = state["served_full"] == 1
            if not rng:
                state["served_full"] = 1
        if rng and already_complete:
            # The jar was already served in full, so nothing is left to resume: a ranged request here
            # is the bug this control exists for. Record it and keep answering, so the assertion is
            # on what the server saw rather than on the seed's exit code (which varies by curl
            # version: 8.7.1 swallows a 416 under -f, older builds fail on it).
            with open(work + '/digest.ranged-after-complete', 'a') as fh:
                fh.write(self.headers.get('Range') + "\n")
        if rng:
            self.send_response(416)
            self.send_header("Content-Range", "bytes */%d" % len(payload))
            self.send_header("Content-Length", "0"); self.end_headers(); return
        serve_file(self, self.path)
class S(socketserver.ThreadingTCPServer):
    allow_reuse_address = True
srv = S(('127.0.0.1', 0), H)
open(work + '/digest.port', 'w').write(str(srv.server_address[1]))
srv.serve_forever()
PY
DIGEST_SERVER=$!
for i in $(seq 1 50); do [ -s "$DIGEST_PORT_FILE" ] && break; sleep 0.2; done
DIGEST_PORT="$(cat "$DIGEST_PORT_FILE")"
M3="$WORK/m3-digest"
GRADLE_USER_HOME="$WARM_GHOME" ROBOLECTRIC_M2_DIR="$M3" \
  ROBOLECTRIC_MAVEN_REPO="http://127.0.0.1:$DIGEST_PORT" \
  ROBOLECTRIC_SEED_ATTEMPTS=3 ROBOLECTRIC_SEED_MAX_TIME=120 \
  ROBOLECTRIC_SEED_SPEED_LIMIT=0 ROBOLECTRIC_SEED_SPEED_TIME=0 \
  bash "$SEED" > "$WORK/digest.out" 2>&1
check_zero "a digest fetch that fails once does not doom the seed" $?
cmp -s "$DIGEST_PAYLOAD" "$M3/$REL.jar" \
  && ok "the jar from that run is intact" \
  || bad "the jar is wrong after a digest failure"
grep -q "could not fetch the SHA-512" "$WORK/digest.out" \
  && ok "the digest failure is reported as its own kind of failure" \
  || bad "a digest failure was not distinguished from a failed transfer"
# The failure must not have been taken as "the transfer failed": that branch is what kept the jar for
# resuming and made every retry a 416.
grep -q "attempt 1/3 for .* failed; retrying" "$WORK/digest.out" \
  && bad "the digest failure was reported as a failed jar transfer" \
  || ok "the digest failure was not mistaken for a jar transfer failure"
# Independent of the curl version: once the jar has been served in full, no ranged request may be
# made at all. A 416 is only an error under -f for curl before 8.6, so an exit-code assertion would
# pass on a newer local curl while the seed still fails on CI.
[ ! -s "$WORK/digest.ranged-after-complete" ] \
  && ok "the complete jar was never requested again" \
  || bad "a ranged request followed the complete jar: $(cat "$WORK/digest.ranged-after-complete" | tr '\n' ' ')"
kill "$DIGEST_SERVER" 2>/dev/null || true

echo "$PASS passed, $FAIL failed"
[ "$FAIL" = 0 ]
