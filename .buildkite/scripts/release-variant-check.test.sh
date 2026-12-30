#!/usr/bin/env bash
# Controls for release-variant-check.sh, through a stubbed bundletool (a real dump
# needs a real AAB; the exact-value comparison is what these controls pin):
#   - the production identity passes;
#   - a staging app ID does NOT pass for fm.auris (the old substring hole);
#   - a wrong name fails;
#   - a staging leak fails on the forbidden name;
#   - a missing artifact fails.
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
CHECK="$HERE/release-variant-check.sh"

WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

fail() { echo "FAIL: $1" >&2; exit 1; }

# The stub answers with the manifest package and the app_name dump the real
# bundletool would print, using the values each case sets below.
STUB="$WORK/bundletool-stub"
cat > "$STUB" <<'STUBSCRIPT'
#!/usr/bin/env bash
case "$1 $2 $3" in
  "dump manifest --bundle") echo "$STUB_PACKAGE" ;;
  "dump resources --bundle") printf 'Package %s:\n0x1 - string/app_name\n\t(default) - [STR] "%s"\n\tlocale: "en-XA" - [STR] "%s fake locale override"\n' "$STUB_PACKAGE" "$STUB_NAME" "$STUB_NAME" ;;
  *) echo "unexpected bundletool args: $*" >&2; exit 2 ;;
esac
STUBSCRIPT
chmod +x "$STUB"

run() { # <package> <name> <expected-id> <expected-name> [forbidden]
  STUB_PACKAGE="$1" STUB_NAME="$2" BUNDLETOOL_BIN="$STUB" \
    bash "$CHECK" "$WORK/fake.aab" "$3" "$4" "${5:-}"
}
touch "$WORK/fake.aab"

# 1. The production identity passes.
run 'fm.auris' 'Auris' 'fm.auris' 'Auris' 'Auris Staging' >/dev/null \
  || fail "the production identity was rejected"

# 2. The old hole: a staging app ID must fail the exact fm.auris comparison.
if run 'fm.auris.debug' 'Auris' 'fm.auris' 'Auris' 'Auris Staging' >/dev/null 2>&1; then
  fail "fm.auris.debug passed for fm.auris (substring hole)"
fi

# 3. A wrong label fails even when the package matches.
if run 'fm.auris' 'Auris Staging' 'fm.auris' 'Auris' 'Auris Staging' >/dev/null 2>&1; then
  fail "a wrong label passed"
fi

# 4. A staging leak fails on the forbidden name.
if run 'fm.auris' 'Auris Staging' 'fm.auris' 'Auris' 'Auris Staging' >/dev/null 2>&1; then
  fail "the forbidden name passed"
fi

# 5. A missing artifact fails.
if STUB_PACKAGE=fm.auris STUB_NAME=Auris BUNDLETOOL_BIN="$STUB" \
  bash "$CHECK" "$WORK/never.aab" 'fm.auris' 'Auris' >/dev/null 2>&1; then
  fail "a missing artifact passed"
fi

# 6. The parse has only ever seen the stub, so the stub could drift away from the real
# bundletool format and the check would pass on paper only. This case feeds the REAL
# output, captured from `bundletool-all-1.18.3 dump resources --bundle <debug AAB>
# --resource string/app_name --values` (tab indent, the locale rows, trailing blank
# line, the en-XA/ar-XB pseudolocales the debug build carries), and asserts the script
# reads the (default) row, not a locale row.
REAL_DUMP="$WORK/real-dump.txt"
cat > "$REAL_DUMP" <<'REALDUMP'
Package 'fm.auris.debug':
0x7f14004d - string/app_name
	(default) - [STR] "Auris Staging"
	locale: "en-XA" - [STR] "[Åûŕîš Šţåĝîñĝ one two]"
	locale: "ar-XB" - [STR] "‏‮Auris‬‏ ‏‮Staging‬‏"

REALDUMP
cat > "$WORK/real-stub" <<'REALSTUB'
#!/usr/bin/env bash
case "$1 $2 $3" in
  "dump manifest --bundle") echo "$STUB_PACKAGE" ;;
  "dump resources --bundle") cat "$REAL_DUMP_PATH" ;;
  *) echo "unexpected bundletool args: $*" >&2; exit 2 ;;
esac
REALSTUB
chmod +x "$WORK/real-stub"
STUB_PACKAGE=fm.auris.debug REAL_DUMP_PATH="$REAL_DUMP" BUNDLETOOL_BIN="$WORK/real-stub" \
  bash "$CHECK" "$WORK/fake.aab" 'fm.auris.debug' 'Auris Staging' >/dev/null \
  || fail "the real bundletool dump format was not parsed"

echo "release-variant-check controls passed"
