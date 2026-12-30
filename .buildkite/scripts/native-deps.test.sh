#!/bin/bash
# Controls for the native dependency fetch on the release path.
#
# The defect these exist for: the release build clones llama.cpp and oboe at CMake CONFIGURE time,
# once per ABI, from inside the checkout. A clone that fails outright retries three times and then
# fails the build; a clone that TRICKLES never fails at all, so CMake's retry loop waits forever.
# One release build died on the first case and hung on the second, in the same run.
#
# Every case here runs the REAL script against REAL throwaway git repositories, and the wiring
# cases run REAL cmake. Nothing asserts on what the script printed when it can assert on what it
# did: the tree on disk, the exit status, and whether a clone was attempted at all.
set -uo pipefail

DIR="$(cd "$(dirname "$0")/../.." && pwd)"
SCRIPT="$DIR/.buildkite/scripts/native-deps.sh"
CML="$DIR/modules/services/voice/src/main/cpp/CMakeLists.txt"
PASS=0; FAIL=0
ok()  { echo "ok: $1"; PASS=$((PASS + 1)); }
bad() { echo "FAIL: $1"; FAIL=$((FAIL + 1)); }
check() { if [ "$2" = "$3" ]; then ok "$1"; else bad "$1 (got '$3' want '$2')"; fi; }
check_nonzero() { if [ "$2" != 0 ]; then ok "$1"; else bad "$1 (unexpectedly succeeded)"; fi; }

[ -f "$SCRIPT" ] || { echo "FAIL: $SCRIPT missing"; exit 1; }
[ -f "$CML" ] || { echo "FAIL: $CML missing"; exit 1; }
command -v cmake >/dev/null 2>&1 || { echo "FAIL: cmake required"; exit 1; }
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

# The pins come from the CHECKOUT, never from literals in this control: a hardcoded copy would
# keep passing after a bump and certify a revision nobody builds.
read_pins() {
  ruby - "$CML" <<'RUBY'
    src = File.read(ARGV[0])
    src.scan(/FetchContent_Declare\(\s*(\w+)(.*?)\)/m).each do |name, body|
      repo = body[/GIT_REPOSITORY\s+(\S+)/, 1]
      tag  = body[/GIT_TAG\s+(\S+)/, 1]
      puts "#{name} #{repo} #{tag}"
    end
RUBY
}
PINS="$(read_pins)"
[ -n "$PINS" ] || { echo "FAIL: no FetchContent declarations found in $CML"; exit 1; }
LLAMA_TAG="$(printf '%s\n' "$PINS" | awk '$1=="llama"{print $3}')"
OBOE_TAG="$(printf '%s\n' "$PINS" | awk '$1=="oboe"{print $3}')"

# A real repository with one commit, served over file:// so a clone is a real clone.
make_repo() { # make_repo <dir> <content>
  local r="$1" content="$2"
  mkdir -p "$r"
  (
    cd "$r"
    git init -q -b main
    git config user.email t@t; git config user.name t; git config commit.gpgsign false
    printf '%s\n' "$content" > MARKER
    mkdir -p include
    printf '// %s\n' "$content" > include/header.h
    git add -A; git commit -qm one
  )
  git -C "$r" rev-parse HEAD
}

# Run the real script with both dependencies pointed at local repositories.
run_deps() { # run_deps <cache-root> <llama-url> <llama-sha> <oboe-url> <oboe-sha> [extra env...]
  local root="$1" lu="$2" ls="$3" ou="$4" os="$5"; shift 5
  env "$@" \
    AURIS_NATIVE_DEPS_CACHE="$root" \
    AURIS_NATIVE_LLAMA_URL="$lu" AURIS_NATIVE_LLAMA_SHA="$ls" \
    AURIS_NATIVE_OBOE_URL="$ou" AURIS_NATIVE_OBOE_SHA="$os" \
    bash "$SCRIPT" > "$WORK/deps.out" 2>&1
}

LLAMA_REPO="$WORK/llama-remote"; OBOE_REPO="$WORK/oboe-remote"
LLAMA_SHA="$(make_repo "$LLAMA_REPO" llama-one)"
OBOE_SHA="$(make_repo "$OBOE_REPO" oboe-one)"
LLAMA_URL="file://$LLAMA_REPO"; OBOE_URL="file://$OBOE_REPO"
export GIT_CONFIG_COUNT=1 GIT_CONFIG_KEY_0=protocol.file.allow GIT_CONFIG_VALUE_0=always

# --- 1. Cold cache: both trees land, at the pinned revisions, outside the checkout. -------------
CACHE="$WORK/cache"
run_deps "$CACHE" "$LLAMA_URL" "$LLAMA_SHA" "$OBOE_URL" "$OBOE_SHA"; RC=$?
check "cold cache succeeds" 0 "$RC"
sed 's/^/    /' "$WORK/deps.out" | tail -3
LLAMA_DIR="$CACHE/llama/$LLAMA_SHA"
OBOE_DIR="$CACHE/oboe/$OBOE_SHA"
check "llama tree is keyed by its pin" yes "$([ -f "$LLAMA_DIR/MARKER" ] && echo yes || echo no)"
check "oboe tree is keyed by its pin" yes "$([ -f "$OBOE_DIR/MARKER" ] && echo yes || echo no)"
check "llama tree is AT the pinned revision" "$LLAMA_SHA" "$(git -C "$LLAMA_DIR" rev-parse HEAD 2>/dev/null)"
check "oboe tree is AT the pinned revision" "$OBOE_SHA" "$(git -C "$OBOE_DIR" rev-parse HEAD 2>/dev/null)"
# The DEFAULT path is what production uses; asserting only on the override this control passes
# would pass for a default that writes into the checkout and is wiped by the next clean build.
DEFAULT_CACHE="$(env -u AURIS_NATIVE_DEPS_CACHE bash "$SCRIPT" --print-cache 2>/dev/null || true)"
if [ -z "$DEFAULT_CACHE" ]; then
  DEFAULT_CACHE="$(env -u AURIS_NATIVE_DEPS_CACHE bash -c '. '"$SCRIPT"' --print-cache' 2>/dev/null || true)"
fi
case "$DEFAULT_CACHE" in
  "") bad "the script does not report its default cache path";;
  "$DIR"*) bad "the DEFAULT cache lives inside the checkout ($DEFAULT_CACHE)";;
  /*) ok "the default cache is absolute and outside the checkout";;
  *) bad "the default cache is relative ($DEFAULT_CACHE)";;
esac

# --- 2. Warm cache: ZERO clones. A git that records every clone attempt proves it. --------------
mkdir -p "$WORK/spy"
cat > "$WORK/spy/git" <<'SPY'
#!/bin/bash
for a in "$@"; do
  if [ "$a" = clone ] || [ "$a" = fetch ]; then echo "$a" >> "$GIT_SPY_LOG"; break; fi
done
exec REAL_GIT_PLACEHOLDER "$@"
SPY
sed -i.bak "s|REAL_GIT_PLACEHOLDER|$(command -v git)|" "$WORK/spy/git" && rm -f "$WORK/spy/git.bak"
chmod +x "$WORK/spy/git"
: > "$WORK/spy.log"
run_deps "$CACHE" "$LLAMA_URL" "$LLAMA_SHA" "$OBOE_URL" "$OBOE_SHA" \
  PATH="$WORK/spy:$PATH" GIT_SPY_LOG="$WORK/spy.log"; RC=$?
check "warm cache succeeds" 0 "$RC"
check "warm cache performs NO clone and NO fetch" "" "$(cat "$WORK/spy.log")"

# --- 3. A new pin must NOT reuse the old tree. ---------------------------------------------------
printf 'two\n' >> "$LLAMA_REPO/MARKER"
git -C "$LLAMA_REPO" commit -qam two
LLAMA_SHA2="$(git -C "$LLAMA_REPO" rev-parse HEAD)"
run_deps "$CACHE" "$LLAMA_URL" "$LLAMA_SHA2" "$OBOE_URL" "$OBOE_SHA"; RC=$?
check "a bumped pin succeeds" 0 "$RC"
check "the bumped pin gets its OWN directory" two "$(cat "$CACHE/llama/$LLAMA_SHA2/MARKER" 2>/dev/null | tail -1)"
check "the old pin's tree is untouched" llama-one "$(cat "$LLAMA_DIR/MARKER" 2>/dev/null | tail -1)"

# --- 4. An incomplete fetch leaves NOTHING behind, so the next run refetches. -------------------
#     A half-populated tree that looks present is worse than no tree: the warm path would use it.
BAD_REPO="$WORK/bad-remote"
mkdir -p "$BAD_REPO"
git -C "$BAD_REPO" init -q -b main
MISSING_SHA="0123456789abcdef0123456789abcdef01234567"
run_deps "$CACHE" "file://$BAD_REPO" "$MISSING_SHA" "$OBOE_URL" "$OBOE_SHA"; RC=$?
check_nonzero "an unfetchable revision fails" "$RC"
# The destination must not EXIST, not merely be empty: a directory left behind is what a presence
# check would later read as a cached tree, and an empty one still hides the failed fetch.
check "a failed fetch leaves no destination at all" no "$([ -e "$CACHE/llama/$MISSING_SHA" ] && echo yes || echo no)"
check "no staging directory is left behind" 0 "$(find "$CACHE" -maxdepth 2 -name '.stage-*' 2>/dev/null | wc -l | tr -d ' ')"

# --- 5. A corrupt cached tree is refetched, not trusted. ----------------------------------------
rm -rf "$OBOE_DIR/.git"
run_deps "$CACHE" "$LLAMA_URL" "$LLAMA_SHA2" "$OBOE_URL" "$OBOE_SHA"; RC=$?
check "a cache entry with no git metadata is repaired" 0 "$RC"
check "the repaired tree is at the pinned revision" "$OBOE_SHA" "$(git -C "$OBOE_DIR" rev-parse HEAD 2>/dev/null)"

# --- 6. A STALLED transfer must FAIL, not hang. This is the arm64 case. -------------------------
#     CMake's own loop retries a clone that fails and waits forever on one that trickles, so the
#     bound has to be on the transfer itself. The bound under test is GIT'S OWN stall detection
#     (http.lowSpeedLimit / http.lowSpeedTime), which the script exports as runtime config -- so
#     this case runs a REAL git against a REAL endpoint that accepts the connection and then never
#     answers. A wrapper that merely sleeps would test the wrapper, not the bound.
STALL_PORT_FILE="$WORK/stall-port"
ruby -rsocket -e '
  s = TCPServer.new("127.0.0.1", 0)
  File.write(ARGV[0], s.addr[1].to_s)
  # Accept and hold: the request is read but never answered, so throughput stays at zero.
  Thread.new { loop { c = s.accept; Thread.new(c) { |c| c.gets; sleep 600 } } }
  sleep 600
' "$STALL_PORT_FILE" &
STALL_PID=$!
for _ in 1 2 3 4 5 6 7 8 9 10; do [ -s "$STALL_PORT_FILE" ] && break; sleep 0.3; done
STALL_PORT="$(cat "$STALL_PORT_FILE" 2>/dev/null || true)"
if [ -z "$STALL_PORT" ]; then
  bad "could not start the stalling endpoint"
else
  FRESH="$WORK/fresh-cache"
  START=$(date +%s)
  run_deps "$FRESH" "http://127.0.0.1:$STALL_PORT/repo.git" "$LLAMA_SHA" "$OBOE_URL" "$OBOE_SHA" \
    AURIS_NATIVE_FETCH_TIMEOUT=3 AURIS_NATIVE_ATTEMPTS=1; RC=$?
  ELAPSED=$(( $(date +%s) - START ))
  check_nonzero "a stalled transfer fails instead of hanging" "$RC"
  if [ "$ELAPSED" -lt 60 ]; then ok "the stall is bounded (${ELAPSED}s)"; else bad "the stall was not bounded (${ELAPSED}s)"; fi
  check "a timed-out fetch leaves no tree" 0 "$(find "$FRESH" -type f 2>/dev/null | wc -l | tr -d ' ')"
fi
kill "$STALL_PID" 2>/dev/null || true
wait "$STALL_PID" 2>/dev/null || true

# --- 6b. A SLOW BUT STEADY transfer must SUCCEED. The other half of the bound. ------------------
#     Case 6 proves a stall becomes a failure. That is only half the contract: a cap on TOTAL
#     duration also kills a transfer that is still moving and would have finished, which is what
#     happened on the runner -- a large repo cloned past a 240 s watchdog, four times, and every
#     release build failed. A control that only proves the bound fires cannot see that.
#
#     The wrapper delays a real fetch past the old cap (TIMEOUT*2 = 6 s here) and then performs it,
#     so the transfer is genuinely slow and genuinely completes.
mkdir -p "$WORK/slow"
cat > "$WORK/slow/git" <<'SLOW'
#!/bin/bash
for a in "$@"; do
  if [ "$a" = clone ] || [ "$a" = fetch ]; then sleep "$SLOW_SECONDS"; break; fi
done
exec REAL_GIT_PLACEHOLDER "$@"
SLOW
sed -i.bak "s|REAL_GIT_PLACEHOLDER|$(command -v git)|" "$WORK/slow/git" && rm -f "$WORK/slow/git.bak"
chmod +x "$WORK/slow/git"
SLOWCACHE="$WORK/slow-cache"
run_deps "$SLOWCACHE" "$LLAMA_URL" "$LLAMA_SHA" "$OBOE_URL" "$OBOE_SHA" \
  PATH="$WORK/slow:$PATH" SLOW_SECONDS=8 AURIS_NATIVE_FETCH_TIMEOUT=3 AURIS_NATIVE_ATTEMPTS=1; RC=$?
check "a steady transfer slower than the old total-duration cap succeeds" 0 "$RC"
check "the slow transfer's tree is at the pinned revision" "$LLAMA_SHA" \
  "$(git -C "$SLOWCACHE/llama/$LLAMA_SHA" rev-parse HEAD 2>/dev/null)"

# --- 6c. Only the PINNED commit is fetched, not every branch tip. -------------------------------
#     `clone --depth 1 --no-single-branch` downloads the tip of every branch before the pin is
#     asked for. On a repository with many branches that is most of the transfer, and it is what
#     made the cold fetch too slow to finish. A remote with a second, unrelated branch proves the
#     fetch asks for the pin alone.
BRANCHY="$WORK/branchy-remote"
mkdir -p "$BRANCHY"
(
  cd "$BRANCHY"
  git init -q -b main
  git config user.email t@t; git config user.name t; git config commit.gpgsign false
  printf 'wanted\n' > MARKER; git add -A; git commit -qm wanted
  git checkout -q -b other
  # Unrelated history with content the pin does not contain.
  git checkout -q --orphan unrelated
  git rm -rq --cached . 2>/dev/null || true
  printf 'unwanted\n' > OTHER_MARKER; git add -A; git commit -qm other
  git checkout -q main
)
BRANCHY_SHA="$(git -C "$BRANCHY" rev-parse main)"
mkdir -p "$WORK/argspy"
cat > "$WORK/argspy/git" <<'ARGSPY'
#!/bin/bash
printf '%s\n' "$*" >> "$GIT_ARG_LOG"
exec REAL_GIT_PLACEHOLDER "$@"
ARGSPY
sed -i.bak "s|REAL_GIT_PLACEHOLDER|$(command -v git)|" "$WORK/argspy/git" && rm -f "$WORK/argspy/git.bak"
chmod +x "$WORK/argspy/git"
: > "$WORK/args.log"
BCACHE="$WORK/branchy-cache"
run_deps "$BCACHE" "file://$BRANCHY" "$BRANCHY_SHA" "$OBOE_URL" "$OBOE_SHA" \
  PATH="$WORK/argspy:$PATH" GIT_ARG_LOG="$WORK/args.log"; RC=$?
check "a multi-branch remote succeeds" 0 "$RC"
check "the pinned commit's content is present" wanted "$(cat "$BCACHE/llama/$BRANCHY_SHA/MARKER" 2>/dev/null)"
check "no other branch's content was transferred" no "$([ -e "$BCACHE/llama/$BRANCHY_SHA/OTHER_MARKER" ] && echo yes || echo no)"
# The fetch must NAME the pin. A clone of all branch tips never mentions it.
check "the transfer asks for the pinned commit by sha" yes \
  "$(grep -q "fetch.*$BRANCHY_SHA" "$WORK/args.log" && echo yes || echo no)"
check "no all-branches clone is attempted" no \
  "$(grep -q -- '--no-single-branch' "$WORK/args.log" && echo yes || echo no)"

# --- 7. A failed attempt is RETRIED, and a later success is used. -------------------------------
mkdir -p "$WORK/flaky"
cat > "$WORK/flaky/git" <<'FLAKY'
#!/bin/bash
for a in "$@"; do
  if [ "$a" = fetch ]; then
    n=$(cat "$FLAKY_COUNT" 2>/dev/null || echo 0); n=$((n + 1)); echo "$n" > "$FLAKY_COUNT"
    if [ "$n" -lt 2 ]; then exit 128; fi
    break
  fi
done
exec REAL_GIT_PLACEHOLDER "$@"
FLAKY
sed -i.bak "s|REAL_GIT_PLACEHOLDER|$(command -v git)|" "$WORK/flaky/git" && rm -f "$WORK/flaky/git.bak"
chmod +x "$WORK/flaky/git"
echo 0 > "$WORK/flaky-count"
run_deps "$WORK/flaky-cache" "$LLAMA_URL" "$LLAMA_SHA" "$OBOE_URL" "$OBOE_SHA" \
  PATH="$WORK/flaky:$PATH" FLAKY_COUNT="$WORK/flaky-count" AURIS_NATIVE_ATTEMPTS=3; RC=$?
check "a transient fetch failure is retried and then succeeds" 0 "$RC"
# Two dependencies are fetched, so a single failed attempt means three fetches in total. The count
# is asserted rather than assumed: "it succeeded" alone would also pass with no retry at all.
check "exactly one attempt failed and was retried" 3 "$(cat "$WORK/flaky-count")"

# --- 8. The script prints the pair CMake needs, with ABSOLUTE paths. ----------------------------
EXPORTS="$WORK/exports"
AURIS_NATIVE_DEPS_CACHE="$CACHE" \
AURIS_NATIVE_LLAMA_URL="$LLAMA_URL" AURIS_NATIVE_LLAMA_SHA="$LLAMA_SHA2" \
AURIS_NATIVE_OBOE_URL="$OBOE_URL" AURIS_NATIVE_OBOE_SHA="$OBOE_SHA" \
bash "$SCRIPT" > "$EXPORTS" 2>/dev/null
check "the overrides are printed for the caller" yes "$([ -s "$EXPORTS" ] && echo yes || echo no)"
# shellcheck disable=SC1090
. "$EXPORTS" 2>/dev/null
check "llama source dir is exported" "$CACHE/llama/$LLAMA_SHA2" "${FETCHCONTENT_SOURCE_DIR_LLAMA:-}"
check "oboe source dir is exported" "$OBOE_DIR" "${FETCHCONTENT_SOURCE_DIR_OBOE:-}"
case "${FETCHCONTENT_SOURCE_DIR_LLAMA:-}" in /*) ok "the exported path is absolute";; *) bad "the exported path is relative";; esac

# --- 9. REAL cmake consumes the exported pair and clones NOTHING. -------------------------------
#     An unreachable URL proves it: if cmake still tried to populate, configure would fail.
mkdir -p "$WORK/consumer"
cat > "$WORK/consumer/CMakeLists.txt" <<'CONSUMER'
cmake_minimum_required(VERSION 3.22)
project(native_deps_control NONE)
include(FetchContent)
FetchContent_Declare(llama GIT_REPOSITORY https://example.invalid/unreachable.git GIT_TAG deadbeef GIT_SHALLOW TRUE)
FetchContent_Declare(oboe  GIT_REPOSITORY https://example.invalid/unreachable.git GIT_TAG deadbeef GIT_SHALLOW TRUE)
FetchContent_MakeAvailable(llama)
FetchContent_MakeAvailable(oboe)
message(STATUS "LLAMA_SRC=${llama_SOURCE_DIR}")
message(STATUS "OBOE_SRC=${oboe_SOURCE_DIR}")
CONSUMER
rm -rf "$WORK/consumer/b"
cmake -S "$WORK/consumer" -B "$WORK/consumer/b" \
  -DFETCHCONTENT_SOURCE_DIR_LLAMA="$CACHE/llama/$LLAMA_SHA2" \
  -DFETCHCONTENT_SOURCE_DIR_OBOE="$OBOE_DIR" > "$WORK/cmake.out" 2>&1
check "cmake configures with the cached trees and an UNREACHABLE url" 0 $?
check "cmake used the llama tree" yes "$(grep -q "LLAMA_SRC=$CACHE/llama/$LLAMA_SHA2" "$WORK/cmake.out" && echo yes || echo no)"
check "cmake used the oboe tree" yes "$(grep -q "OBOE_SRC=$OBOE_DIR" "$WORK/cmake.out" && echo yes || echo no)"
check "cmake attempted no clone" no "$(grep -qi 'Cloning into' "$WORK/cmake.out" && echo yes || echo no)"

# --- 9b. The REAL CMakeLists consumes the pair, for BOTH ABIs, cloning nothing. -----------------
#     Case 9 proves cmake honours the mechanism on a stand-in project. This one runs the file the
#     build actually uses, with the real URLs made unreachable: if either declaration were left
#     without an override, or a third dependency were added later, configure would try to clone.
mkdir -p "$WORK/realcml"
sed -e 's#https://github.com/ggerganov/llama.cpp.git#https://example.invalid/unreachable.git#' \
    -e 's#https://github.com/google/oboe.git#https://example.invalid/unreachable.git#' \
    "$CML" > "$WORK/realcml/CMakeLists.txt"
check "both real declarations were redirected for this case" 2 "$(grep -c 'example.invalid' "$WORK/realcml/CMakeLists.txt" | tr -d ' ')"
rm -rf "$WORK/realcml/b"
cmake -S "$WORK/realcml" -B "$WORK/realcml/b" \
  -DFETCHCONTENT_SOURCE_DIR_LLAMA="$CACHE/llama/$LLAMA_SHA2" \
  -DFETCHCONTENT_SOURCE_DIR_OBOE="$OBOE_DIR" \
  -DFETCHCONTENT_FULLY_DISCONNECTED=ON > "$WORK/realcmake.out" 2>&1
RC=$?
# Configure may fail later on Android-specific targets; what must NOT happen is a population attempt.
check "the real CMakeLists attempts no clone with both trees supplied" no "$(grep -qi 'Cloning into\|Performing download step' "$WORK/realcmake.out" && echo yes || echo no)"
if [ "$RC" -ne 0 ]; then
  echo "    (configure stopped later, as expected off-Android: $(grep -m1 'CMake Error' "$WORK/realcmake.out" | cut -c1-100))"
fi

# --- 9c. THE PRODUCER AND CONSUMER AS A PAIR: real helper -> the release step's OWN parse loop ->
#     the Gradle block's OWN split -> real cmake. Building the -D arguments by hand here would test
#     a seam that production does not use, and both defects below shipped through exactly that gap.
PAIR_CACHE="$WORK/pair-cache"
AURIS_NATIVE_DEPS_CACHE="$PAIR_CACHE" \
AURIS_NATIVE_LLAMA_URL="$LLAMA_URL" AURIS_NATIVE_LLAMA_SHA="$LLAMA_SHA2" \
AURIS_NATIVE_OBOE_URL="$OBOE_URL" AURIS_NATIVE_OBOE_SHA="$OBOE_SHA" \
bash "$SCRIPT" > "$WORK/pair-exports" 2>"$WORK/pair-stderr"
check "the helper succeeds for the pair case" 0 $?

# Extracted from the release step itself, not retyped: a copy here could drift from what runs.
sed -n '/^NATIVE_CMAKE_ARGS=()/,/^done < "\$NATIVE_EXPORTS"/p' \
  "$DIR/.buildkite/commands/auris-release-aab.sh" > "$WORK/parse-loop.sh"
check "the release step's parse loop was extracted" yes "$([ -s "$WORK/parse-loop.sh" ] && echo yes || echo no)"
NATIVE_EXPORTS="$WORK/pair-exports"
# shellcheck disable=SC1090
. "$WORK/parse-loop.sh"
check "exactly one argument per dependency" 2 "${#NATIVE_CMAKE_ARGS[@]}"
for arg in "${NATIVE_CMAKE_ARGS[@]}"; do
  case "$arg" in
    -DFETCHCONTENT_SOURCE_DIR_LLAMA="$PAIR_CACHE/llama/$LLAMA_SHA2"|\
    -DFETCHCONTENT_SOURCE_DIR_OBOE="$PAIR_CACHE/oboe/$OBOE_SHA")
      ok "argument is exactly a source-dir override: ${arg%%=*}";;
    *) bad "stray or malformed cmake argument: $arg";;
  esac
done
# No quote characters may survive into the path: nothing between Gradle and cmake strips them.
check "no literal quotes reach cmake" no "$(printf '%s\n' "${NATIVE_CMAKE_ARGS[@]}" | grep -q '"' && echo yes || echo no)"
check "progress goes to stderr, not into the overrides" yes "$([ -s "$WORK/pair-stderr" ] && echo yes || echo no)"

# The Gradle block splits the joined string on spaces; reproduce THAT, then run real cmake.
JOINED="$(printf '%s ' "${NATIVE_CMAKE_ARGS[@]}")"
rm -rf "$WORK/consumer/pair"
# shellcheck disable=SC2086
cmake -S "$WORK/consumer" -B "$WORK/consumer/pair" $JOINED > "$WORK/pair-cmake.out" 2>&1
check "cmake configures from the producer's own output" 0 $?
check "cmake resolved the llama tree to a real directory" yes "$(grep -q "LLAMA_SRC=$PAIR_CACHE/llama/$LLAMA_SHA2$" "$WORK/pair-cmake.out" && echo yes || echo no)"
check "cmake resolved the oboe tree to a real directory" yes "$(grep -q "OBOE_SRC=$PAIR_CACHE/oboe/$OBOE_SHA$" "$WORK/pair-cmake.out" && echo yes || echo no)"
check "the pair path attempted no clone" no "$(grep -qi 'Cloning into' "$WORK/pair-cmake.out" && echo yes || echo no)"

# --- 9d. A BAD DECLARATION MUST FAIL THE HELPER, not yield empty output. ------------------------
#     The loop reads the declarations through a process substitution, whose exit status is not the
#     script's. If the ruby guard aborts -- a pin back to a tag, a missing URL -- the loop simply
#     gets no lines and the helper exits 0 with empty stdout. The release then runs with NO
#     overrides and silently clones per ABI again, which is the whole defect this PR removes.
BADDIR="$WORK/badcml"; mkdir -p "$BADDIR/modules/services/voice/src/main/cpp"
sed 's/GIT_TAG 03242e9ef9495e418e6ae83954d239dc9193ec5c/GIT_TAG 1.9.0/' "$CML" \
  > "$BADDIR/modules/services/voice/src/main/cpp/CMakeLists.txt"
mkdir -p "$BADDIR/.buildkite/scripts"
cp "$SCRIPT" "$BADDIR/.buildkite/scripts/native-deps.sh"
AURIS_NATIVE_DEPS_CACHE="$WORK/badcache" bash "$BADDIR/.buildkite/scripts/native-deps.sh" \
  > "$WORK/bad.out" 2>"$WORK/bad.err"
check_nonzero "a tag pin fails the helper instead of returning nothing" $?
check "the failure names the reason" yes "$(grep -qi 'not a full commit sha' "$WORK/bad.err" && echo yes || echo no)"

# A declaration that loses its URL entirely must fail the same way.
sed 's#GIT_REPOSITORY https://github.com/google/oboe.git##' "$CML" \
  > "$BADDIR/modules/services/voice/src/main/cpp/CMakeLists.txt"
AURIS_NATIVE_DEPS_CACHE="$WORK/badcache" bash "$BADDIR/.buildkite/scripts/native-deps.sh" \
  > "$WORK/nourl.out" 2>"$WORK/nourl.err"
check_nonzero "a declaration with no URL fails the helper" $?

# And a CMakeLists with no declarations at all must not read as "nothing to do".
printf 'cmake_minimum_required(VERSION 3.22)\nproject(x NONE)\n' \
  > "$BADDIR/modules/services/voice/src/main/cpp/CMakeLists.txt"
AURIS_NATIVE_DEPS_CACHE="$WORK/badcache" bash "$BADDIR/.buildkite/scripts/native-deps.sh" \
  > "$WORK/none.out" 2>"$WORK/none.err"
check_nonzero "no declarations at all fails the helper" $?

# --- 10. Both declarations carry a TRANSFER BOUND, and oboe is pinned to a commit. --------------
ruby - "$CML" <<'RUBY' > "$WORK/shape.out" 2>&1
  src = File.read(ARGV[0])
  decls = src.scan(/FetchContent_Declare\(\s*(\w+)(.*?)\)/m)
  abort "expected two declarations, found #{decls.size}" unless decls.size == 2
  decls.each do |name, body|
    abort "#{name}: no transfer bound (http.lowSpeedLimit)" unless body.include?("http.lowSpeedLimit")
    abort "#{name}: no transfer bound (http.lowSpeedTime)"  unless body.include?("http.lowSpeedTime")
    tag = body[/GIT_TAG\s+(\S+)/, 1].to_s
    abort "#{name}: GIT_TAG '#{tag}' is not a full commit sha" unless tag.match?(/\A[0-9a-f]{40}\z/)
  end
  puts "both declarations are commit-pinned and transfer-bounded"
RUBY
check "every native declaration is commit-pinned and bounds a stalled transfer" 0 $?
sed 's/^/    /' "$WORK/shape.out"

# --- 11. The release step USES the helper, BEFORE gradle runs. ----------------------------------
ruby - "$DIR" <<'RUBY' > "$WORK/wiring.out" 2>&1
  step = File.read(File.join(ARGV[0], ".buildkite/commands/auris-release-aab.sh"))
  lines = step.lines.reject { |l| l.strip.start_with?("#") }
  body = lines.join
  call = lines.index { |l| l.include?("native-deps.sh") }
  gradle = lines.index { |l| l.include?("./gradlew") }
  abort "the release step never runs the native dependency helper" unless call
  abort "no gradle invocation found" unless gradle
  abort "the helper runs AFTER gradle, so the build would still clone" unless call < gradle
  puts "the release step prepares the native trees before gradle"
RUBY
check "the release step prepares native trees before building" 0 $?
sed 's/^/    /' "$WORK/wiring.out"

# --- 11b. The build actually FORWARDS the overrides to cmake. -----------------------------------
#     Preparing trees and exporting a variable is not enough: if the module never passes them to
#     CMake, every ABI still clones and the whole helper is dead code on the release path.
ruby - "$DIR" <<'RUBY' > "$WORK/forward.out" 2>&1
  gradle = File.read(File.join(ARGV[0], "modules/services/voice/build.gradle.kts"))
  step   = File.read(File.join(ARGV[0], ".buildkite/commands/auris-release-aab.sh"))
  var = step[/export\s+(AURIS_NATIVE_CMAKE_ARGS)/, 1]
  abort "the release step exports no cmake-args variable" unless var
  abort "the voice module never reads #{var}" unless gradle.include?(var)
  # It must reach cmake's arguments, not merely be read into a local.
  block = gradle[/externalNativeBuild\s*\{.*?abiFilters/m]
  abort "#{var} is not added to cmake arguments" unless block && block.include?(var) && block.include?("arguments +=")
  # Reading the variable is not forwarding it: appending the raw string, or splitting on the wrong
  # separator, produces one malformed argument instead of two -D flags. Assert the shape.
  fwd = block[/System\.getenv\("#{var}"\)(.*?)(?=\n\s*\}|\n\s*\/\/)/m].to_s
  abort "the forwarding does not split the string into separate arguments" unless fwd.include?('split(" ")')
  abort "the forwarding does not drop blank entries" unless fwd.include?("isNotBlank")
  abort "the forwarding does not append to arguments" unless fwd.include?("arguments +=")
  puts "the release step's overrides reach cmake arguments"
RUBY
check "the prepared trees are actually handed to cmake" 0 $?
sed 's/^/    /' "$WORK/forward.out"

# --- 12. EVERY job that builds native code gets the same treatment. -----------------------------
#     Enumerated from disk, not from a list here: naming one file is how a second copy of a job
#     goes unguarded while the first stays green.
ruby - "$DIR" <<'RUBY' > "$WORK/copies.out" 2>&1
  require "yaml"
  root = ARGV[0]
  native_tasks = /bundleRelease|assembleRelease|externalNativeBuild|configureCMake|assembleDebug/
  offenders = []
  # A pipeline that falls OUT of the queue scope is never examined, so an out-of-date queue name
  # here would make this guard pass vacuously -- exactly the silent skip it exists to catch. The
  # release pipeline must be among the pipelines actually examined, and its steps must be seen.
  examined = { "release" => 0 }
  Dir.glob(File.join(root, ".github/workflows/*.yml")).sort.each do |wf|
    y = YAML.load_file(wf, aliases: true)
    (y["jobs"] || {}).each do |job, spec|
      runs = (spec["steps"] || []).map { |s| s["run"].to_s }.join("\n")
      next unless runs.match?(native_tasks)
      offenders << "#{File.basename(wf)}:#{job}" unless runs.include?("native-deps.sh")
    end
  end
  # Buildkite steps are enumerated from the PIPELINES, not from the commands directory: a script
  # that no pipeline invokes cannot clone anything, and demanding the helper there would be a
  # guard against a build that never happens. Only pipelines running on OUR queues are in scope --
  # the inherited upstream pipeline targets Automattic's agents and secrets, not this runner.
  # linux-la is the PR-test pipeline's queue (docker on la-ci); auris-android-release the mini's.
  Dir.glob(File.join(root, ".buildkite/*.yml")).sort.each do |pl|
    y0 = YAML.load_file(pl, aliases: true)
    queue = (y0["agents"] || {})["queue"].to_s
    next unless %w[auris-android-release linux-la].include?(queue)
    y = YAML.load_file(pl, aliases: true)
    steps = (y["steps"] || []).flat_map { |s| s.is_a?(Hash) ? [s, *(s["group"] && s["steps"] || [])] : [] }
    steps.each do |s|
      cmd = s["command"].to_s
      next if cmd.empty?
      path = File.join(root, cmd.split.first.to_s)
      next unless File.file?(path)
      body = File.read(path)
      next unless body.match?(native_tasks)
      examined["release"] += 1 if File.basename(pl) == "auris-pipeline.yml"
      offenders << "#{File.basename(pl)} -> #{cmd}" unless body.include?("native-deps.sh")
    end
  end
  abort "these build native code without preparing the trees: #{offenders.join(', ')}" unless offenders.empty?
  # The release pipeline is on the mini's queue and its first step builds the AAB. If this guard
  # examined none of it, it proved nothing -- fail rather than report a clean sweep over nothing.
  abort "the release pipeline (auris-pipeline.yml) was not examined: check that its agents.queue is one of the queues in scope here (#{examined})" if examined["release"].zero?
  puts "every native-building job prepares the trees (#{examined['release']} release step(s) examined)"
RUBY
check "no native-building job is left to clone at configure time" 0 $?
sed 's/^/    /' "$WORK/copies.out"

echo
echo "$PASS passed, $FAIL failed"
[ "$FAIL" -eq 0 ]
