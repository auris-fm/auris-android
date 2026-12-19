#!/bin/bash
# Control for derive-test-sdk-list.sh's handling of the base Robolectric pin.
#
# Every suite without its own robolectric.properties resolves to dependencies.gradle.kts's
# targetSdkVersion. If that line moves or changes shape the derivation used to emit an
# incomplete list, and the step failed later inside Robolectric naming a missing SDK jar --
# pointing at the wrong file. It must fail here instead, saying which line is missing.

set -u
DIR="$(cd "$(dirname "$0")" && pwd)"
SCRIPT="$DIR/../commands/derive-test-sdk-list.sh"
fails=0
check() { if [ "$2" = 0 ]; then echo "ok: $1"; else echo "FAIL: $1"; fails=$((fails+1)); fi }

ROOT="$(mktemp -d)" || exit 1
trap 'rm -rf "$ROOT"' EXIT

mkdir -p "$ROOT/app" "$ROOT/dependencies.gradle.kts.d"
cat > "$ROOT/settings.gradle.kts" <<'SETTINGS'
include(":app")
SETTINGS
cat > "$ROOT/app/build.gradle.kts" <<'APP'
android { }
APP

# 1. The real shape derives the base SDK.
cat > "$ROOT/dependencies.gradle.kts" <<'DEPS'
dependencies {
        set("compileSdkVersion", 36)
        set("targetSdkVersion", 35)
}
DEPS
out="$(bash "$SCRIPT" "$ROOT" 2>&1)"; st=$?
check "a present targetSdkVersion derives" $st
echo "$out" | grep -qx 35; check "and emits its value" $?

# 2. A missing line is a named failure, not a silent short list.
cat > "$ROOT/dependencies.gradle.kts" <<'DEPS'
dependencies {
        set("compileSdkVersion", 36)
}
DEPS
out="$(bash "$SCRIPT" "$ROOT" 2>&1)"; st=$?
[ "$st" != 0 ]; check "a missing targetSdkVersion fails" $?
echo "$out" | grep -q 'FAIL: no targetSdkVersion'; check "and names the missing line" $?

# 3. A reworded line (same mistake, different shape) also fails rather than emitting nothing.
cat > "$ROOT/dependencies.gradle.kts" <<'DEPS'
dependencies {
        val targetSdkVersion = 35
}
DEPS
out="$(bash "$SCRIPT" "$ROOT" 2>&1)"; st=$?
[ "$st" != 0 ]; check "a reworded targetSdkVersion fails" $?

# 4. A Java suite's pin counts: it needs the same jar a Kotlin one does -- and Java spells an
# annotation's array with braces, so that is the spelling the fixture must use.
mkdir -p "$ROOT/app/src/test/java/example"
cat > "$ROOT/app/src/test/java/example/J.java" <<'JAVA'
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {32})
public class J {}
JAVA
cat > "$ROOT/dependencies.gradle.kts" <<'DEPS'
dependencies {
        set("targetSdkVersion", 35)
}
DEPS
out="$(bash "$SCRIPT" "$ROOT" 2>&1)"; st=$?
check "a Java @Config pin is a valid form" $st
echo "$out" | grep -qx 32; check "and its sdk level is derived" $?

echo
if [ "$fails" = 0 ]; then echo "PASS ($fails failures)"; else echo "FAIL ($fails failures)"; fi
[ "$fails" = 0 ]
