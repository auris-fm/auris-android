#!/bin/bash
# Controls for the R2 publish step's identity + atomicity rules:
#  - versioned object is create-only (If-None-Match: *); a failed lookup is
#    NOT treated as absence
#  - retry resumes only when the existing object is byte-identical
#  - an older run finishing late never moves latest.* backwards
#  - the Play step records the BUILT version carried with the artifact,
#    not its own checkout's base version
set -u
DIR="$(cd "$(dirname "$0")/../.." && pwd)"
PASS=0; FAIL=0
check() {
  if [ "$2" = "$3" ]; then PASS=$((PASS+1)); echo "ok: $1";
  else FAIL=$((FAIL+1)); echo "FAIL: $1 (got '$3' want '$2')"; fi
}

# Real JDK for the producer fixture: CI sets its own JAVA_HOME and the release
# gate correctly prefers it, so the fixture must pin one with a working keytool.
PAIR_JAVA_HOME="$(dirname "$(dirname "$(command -v keytool)")")"
export PAIR_JAVA_HOME

WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT
mkdir -p "$WORK/bin" "$WORK/store" "$WORK/meta" "$WORK/secrets" "$WORK/repo/.buildkite/commands" "$WORK/repo/.buildkite/scripts"
cp "$DIR/.buildkite/commands/auris-r2-apk.sh" "$WORK/repo/.buildkite/commands/"
# Buildkite runs these as EXECUTABLES, so their `#!/bin/bash -eu` shebang applies.
# Invoking them as `bash script` silently drops those flags and the fixture would
# then test a laxer script than production runs.
chmod +x "$WORK/repo/.buildkite/commands/"*.sh
cp "$DIR/.buildkite/scripts/verify-play-apk.sh" "$WORK/repo/.buildkite/scripts/"
# The step sources auris-hosted-tools.sh (which sources the interpreter
# gate) before anything else, so the fixture carries those from the start.
cp "$DIR/.buildkite/commands/auris-hosted-tools.sh" "$WORK/repo/.buildkite/commands/"
cp "$DIR/.buildkite/commands/auris-hosted-tools-lib.sh" "$WORK/repo/.buildkite/commands/"
cp "$DIR/.buildkite/commands/auris-require-interpreter.sh" "$WORK/repo/.buildkite/commands/"
cp "$DIR/.ruby-version" "$DIR/Gemfile.lock" "$WORK/repo/"
# this machine's PATH resolves -- the interpreter gate has its own suite. Without this the producer
# fails at that gate and every case below reads as a hand-off defect.
cp "$DIR/.buildkite/commands/auris-require-interpreter.sh" "$WORK/repo/.buildkite/commands/"
cp "$DIR/.ruby-version" "$DIR/Gemfile.lock" "$WORK/repo/"
mkdir -p "$WORK/repo/pin-bin"
cat > "$WORK/repo/pin-bin/ruby" <<'PINSTUB'
#!/bin/bash
if [ "$1" = "-v" ] || [ "$1" = "--version" ]; then
  echo "ruby $(cat .ruby-version) (fixture) [arm64-darwin]"
  exit 0
fi
exec REAL_RUBY_PLACEHOLDER "$@"
PINSTUB
sed -i.bak "s|REAL_RUBY_PLACEHOLDER|$(command -v ruby)|" "$WORK/repo/pin-bin/ruby" && rm -f "$WORK/repo/pin-bin/ruby.bak"
cat > "$WORK/repo/pin-bin/bundle" <<'PINSTUB'
#!/bin/bash
if [ "$1" = "-v" ] || [ "$1" = "--version" ]; then
  echo "Bundler version $(awk '/^BUNDLED WITH/{getline; gsub(/[ \t]/,""); print}' Gemfile.lock)"
  exit 0
fi
exit 0
PINSTUB
chmod +x "$WORK/repo/pin-bin/ruby" "$WORK/repo/pin-bin/bundle"

printf 'versionName=8.20\nversionCode=9452\n' > "$WORK/repo/version.properties"
printf 'dummy-apk-bytes-v1' > "$WORK/apk.bin"

# Mock rclone: cat preserves the real exit status (missing object => 4,
# like rclone's "not found"); lsf lists a prefix or a single object and can
# be made to FAIL via MOCK_RCLONE_FAIL to prove read failures stay fatal.
cat > "$WORK/bin/rclone" <<'MOCK'
#!/bin/bash
echo "rclone $*" >> "$MOCK_LOG"
[ -n "${MOCK_RCLONE_FAIL:-}" ] && exit 7
[ -n "${MOCK_RCLONE_LSF_FAIL:-}" ] && [ "$1" = lsf ] && exit 7
key_of() { printf '%s' "${1#r2:}"; }
case "$1" in
  copyto)
    dst="$MOCK_STORE/$(key_of "$3")"
    mkdir -p "$(dirname "$dst")"; cp "$2" "$dst" ;;
  cat)
    src="$MOCK_STORE/$(key_of "$2")"
    if [ -f "$src" ]; then cat "$src"; else exit 4; fi ;;
  lsf)
    target="$MOCK_STORE/$(key_of "$2")"
    inc=""
    for a in "$@"; do case "$prev" in --include) inc="$a";; esac; prev="$a"; done
    if [ -d "$target" ]; then
      if [ -n "$inc" ]; then [ -f "$target/$inc" ] && echo "$inc"; else ls "$target" 2>/dev/null; fi
    else
      [ -f "$target" ] && basename "$target"
    fi
    exit 0 ;;
esac
exit 0
MOCK
chmod +x "$WORK/bin/rclone"

# Mock curl: the create-only SigV4 PUT. Honors If-None-Match: * against the
# store (412 when the object exists), records the header so the control can
# assert the condition rides the committing request.
# pkg-config stub: the real hosted image has NO libffi headers, so the
# tools script must install libffi-dev+pkg-config; the stub lets the
# default controls pass through while the header rows exercise the
# install/fail-closed branches.
export MOCK_APT_DONE="$WORK/apt-installed"
cat > "$WORK/bin/pkg-config" <<'MOCK'
#!/bin/bash
# MOCK_PKG_CONFIG_LIBFFI=absent simulates the image before the install;
# once the apt stub has "installed" (marker file), libffi exists.
if [ "${MOCK_PKG_CONFIG_LIBFFI:-present}" = absent ]; then
  [ -f "$MOCK_APT_DONE" ] && exit 0
  exit 1
fi
exit 0
MOCK
# apt-get stub: records its argv; MOCK_APT_GET_EXIT sets its rc; a
# successful `install` writes the marker the pkg-config stub honours.
cat > "$WORK/bin/apt-get" <<'MOCK'
#!/bin/bash
echo "apt-get $*" >> "$MOCK_LOG"
if [ "$1" = install ] && [ "${MOCK_APT_GET_EXIT:-0}" = 0 ]; then touch "$MOCK_APT_DONE"; fi
exit "${MOCK_APT_GET_EXIT:-0}"
MOCK
chmod +x "$WORK/bin/pkg-config" "$WORK/bin/apt-get"
cat > "$WORK/bin/curl" <<'MOCK'
#!/bin/bash
echo "curl $*" >> "$MOCK_LOG"
# Record the exact argv for the ps-exposure control; optionally sleep so a
# concurrent ps sample can observe the live process arguments.
printf '%s\n' "$@" > "$MOCK_CURL_ARGV"
# Read the -K - config from stdin and record it: the control asserts the
# expected dummy credential arrives THERE (and nowhere in argv).
if printf '%s\n' "$@" | grep -q '^-K$'; then cat > "$MOCK_CURL_STDIN"; fi
[ -n "${MOCK_CURL_SLEEP:-}" ] && sleep "$MOCK_CURL_SLEEP"
url=""; data=""; cond=0; out=""
prev=""
for a in "$@"; do
  case "$prev" in -o) out="$a";; --data-binary) data="${a#@}";; esac
  case "$a" in https://*) url="$a";; "If-None-Match: *") cond=1;; esac
  prev="$a"
done
# Release downloads (rclone zip, ruby tarball) get TAMPERED bytes: the
# checksum controls below prove the step fails closed on a wrong digest,
# so the mock must hand out bytes that do not match the pinned digests.
case "$*" in
  *releases/download/*)
    [ -n "$out" ] || exit 0
    # MOCK_RELEASE_BODY_FILE: serve this exact file instead of tampered
    # bytes, so the wrong-layout control can ship a digest-pinned fixture.
    if [ -n "${MOCK_RELEASE_BODY_FILE:-}" ]; then cp "$MOCK_RELEASE_BODY_FILE" "$out"
    else printf 'tampered-bytes' > "$out"; fi
    exit 0 ;;
esac
if [ -n "${MOCK_CURL_FAIL_BODY:-}" ]; then
  # Like curl -o: the error body goes to the output file on ANY status.
  [ -n "$out" ] && printf '%s' "$MOCK_CURL_FAIL_BODY" > "$out"
  printf '500'
  exit 0
fi
key="${url#*://*/}"
dst="$MOCK_STORE/${key%%/*}/${key#*/}"
if [ "$cond" = 1 ] && [ -f "$dst" ]; then
  printf '412'
  exit 0
fi
mkdir -p "$(dirname "$dst")"; cp "$data" "$dst"
printf '200'
MOCK
chmod +x "$WORK/bin/curl"

# Mock buildkite-agent: secrets/meta from files; artifact download serves the
# carried built-version-code.txt.
cat > "$WORK/bin/buildkite-agent" <<'MOCK'
#!/bin/bash
case "$1 $2" in
  "secret get") cat "$MOCK_SECRETS/$3" 2>/dev/null ;;
  "meta-data get") cat "$MOCK_META/$3" 2>/dev/null ;;
  "meta-data set")
    # MOCK_META_SET_FAILS reproduces a Buildkite meta-data write failure.
    [ -n "${MOCK_META_SET_FAILS:-}" ] && { echo "mock: meta-data write failed" >&2; exit 1; }
    printf '%s' "$4" > "$MOCK_META/$3" ;;
  "artifact download")
    [ -n "${MOCK_DOWNLOAD_FAILS:-}" ] && { echo "mock: download failed" >&2; exit 1; }
    cp "$MOCK_ARTIFACTS/$3" . ;;
  "artifact upload")
    [ -n "${MOCK_UPLOAD_FAILS:-}" ] && { echo "mock: upload failed" >&2; exit 1; }
    cp "$3" "$MOCK_ARTIFACTS/" ;;
esac
MOCK
chmod +x "$WORK/bin/buildkite-agent"

# Mock bundle exec ruby fetcher: copies the fixture APK into place.
# ruby stub: PATH already resolving the pinned interpreter is the
# skip-install path the step takes when the image carries the right ruby
cat > "$WORK/bin/ruby" <<'RUBYMOCK'
#!/bin/bash
# MOCK_RUBY_VERSION simulates an image whose system ruby is too old, which
# is what sends the step into the install branch.
[ "$1" = "-v" ] && { echo "ruby ${MOCK_RUBY_VERSION:-3.4.9} (stub) [x86_64-linux]"; exit 0; }
exec "$(command -v real-ruby || command -v ruby3 || echo /usr/bin/ruby)" "$@"
RUBYMOCK
chmod +x "$WORK/bin/ruby"

cat > "$WORK/bin/bundle" <<'MOCK'
#!/bin/bash
echo "bundle $*" >> "$MOCK_LOG"
# Require `bundle install` before any `bundle exec` (checkout-local
# vendor/bundle must be prepared in THIS step, like the Play step).
if [ "$1" = "-v" ]; then
  # relative path: the stub runs at the fixture repo root and $DIR is not
  # exported (it would be empty in the child and print a bare version)
  echo "Bundler version $(awk '/^BUNDLED WITH/{getline; gsub(/[ 	]/,""); print}' Gemfile.lock)"
  exit 0
fi
# Order gate: the tools script exports AURIS_TOOLS_READY; if it were sourced
# AFTER the bundle block (the regression that ran bundle on system 3.2.3),
# install would run without the marker and the step must fail here.
if [ "$1" = install ]; then
  if [ "${AURIS_TOOLS_READY:-}" != 1 ]; then
    echo "FAIL: bundle install ran before auris-hosted-tools.sh (system ruby, not pinned)" >&2
    exit 1
  fi
  touch "$MOCK_BUNDLE_INSTALLED"; exit 0
fi
if [ "$1 $2" = "exec ruby" ]; then
  if [ ! -f "$MOCK_BUNDLE_INSTALLED" ]; then
    echo "FAIL: bundle exec without bundle install" >&2
    exit 1
  fi
  cp "$MOCK_APK" "$6"
  # the step's EXIT cleanup removes the credentials file; capture what the
  # upload stage actually saw
  cp google-upload-credentials.json "$MOCK_SA_CAPTURE" 2>/dev/null
fi
exit 0
MOCK
chmod +x "$WORK/bin/bundle"

# Stub verifier (signature pin logic has its own controls elsewhere).
cat > "$WORK/repo/.buildkite/scripts/verify-play-apk.sh" <<'MOCK'
#!/bin/bash
exit 0
MOCK

export PATH="$WORK/bin:$PATH"
export MOCK_STORE="$WORK/store" MOCK_META="$WORK/meta" MOCK_SECRETS="$WORK/secrets"
export MOCK_LOG="$WORK/rclone.log" MOCK_APK="$WORK/apk.bin" MOCK_ARTIFACTS="$WORK/artifacts"
export MOCK_CURL_ARGV="$WORK/curl-argv" MOCK_CURL_STDIN="$WORK/curl-stdin"
export MOCK_BUNDLE_INSTALLED="$WORK/bundle-installed" MOCK_SA_CAPTURE="$WORK/sa-captured"
mkdir -p "$MOCK_ARTIFACTS"
printf 'id' > "$MOCK_SECRETS/R2_APK_ACCESS_KEY_ID"
printf 'secret' > "$MOCK_SECRETS/R2_APK_SECRET_ACCESS_KEY"
# The store also carries the Play service account: the hosted-queue path
# reads it from here (the mini supplies it as env instead).
printf '{"type":"service_account"}' > "$MOCK_SECRETS/PLAY_SERVICE_ACCOUNT_JSON"
# The step passes the job's CA bundle to rclone explicitly (Go ignores SSL_CERT_FILE on macOS)
# and fails closed without one. These controls are about identity and atomicity, so give the
# fixture a readable bundle; the CA rule has its own suite.
printf 'fixture-ca-bundle\n' > "$WORK/ca.pem"
export SSL_CERT_FILE="$WORK/ca.pem"
printf '9522' > "$MOCK_META/uploaded-version-code"

run_r2() { (cd "$WORK/repo" && ./.buildkite/commands/auris-r2-apk.sh >/dev/null 2>&1); }

# 1. Fresh publish: versioned + aliases exist, conditional header used.
run_r2; check "fresh publish succeeds" 0 "$?"
[ -f "$MOCK_STORE/auris-download/apk/auris-8.20-9522.apk" ] && r=ok || r=missing
check "versioned object created" ok "$r"

grep -q 'If-None-Match: \*' "$MOCK_LOG" && r=ok || r=missing
check "create-only header sent" ok "$r"
grep -q '"versionCode": 9522' "$MOCK_STORE/auris-download/apk/latest.json" && r=ok || r=missing
check "latest.json at 9522" ok "$r"

# 1a. WRITE ORDER, not just existence. latest.apk must be published LAST: it is
# the pointer users download, so writing it before latest.json (or before the
# versioned object) exposes a half-published set. Asserting the three objects
# exist cannot see a reordering; read the recorded order of the actual writes.
ORDER="$(grep -oE 'apk/(auris-[0-9.]+-[0-9]+\.apk|latest\.json|latest\.apk)' "$MOCK_LOG" \
  | awk '!seen[$0]++' | tr '\n' ' ')"
case "$ORDER" in
  *"latest.json "*"latest.apk "*) r=ok ;;
  *) r="wrong: $ORDER" ;;
esac
check "latest.json written before latest.apk" ok "$r"
case "$ORDER" in
  apk/auris-*"latest.apk "*) r=ok ;;
  *) r="wrong: $ORDER" ;;
esac
check "versioned object written before latest.apk" ok "$r"
# latest.apk must be the FINAL write of the three, not merely after one of them.
LAST_PUBLISH="$(printf '%s' "$ORDER" | awk '{print $NF}')"
check "latest.apk is the last publish" "apk/latest.apk" "$LAST_PUBLISH"

# 1b. Credential exposure: the R2 secret must never appear in curl's argv
# (what ps shows). The mock records its exact argv; assert absence.
grep -q 'secret' "$MOCK_CURL_ARGV" && r=leaked || r=clean
check "R2 secret absent from curl process arguments" clean "$r"
grep -q 'If-None-Match' "$MOCK_CURL_ARGV" && r=ok || r=missing
check "condition still passed as header arg" ok "$r"
grep -q 'user = "id:secret"' "$MOCK_CURL_STDIN" && r=ok || r=missing
check "expected credential arrives via stdin config" ok "$r"

# 2. HOSTED MOVE, ONE CREDENTIAL PATH: the store is the only source (the
# mini's file gate does not exist on hosted agents, and two paths means
# two policies). The store value must reach the upload stage, and a
# secret-get DENIAL (non-zero exit, like the policy gives a PR build) must
# fail the step closed, naming the credential -- no fallback may turn a
# denial into a green build.
rm -f "$MOCK_CURL_ARGV" "$MOCK_CURL_STDIN" "$MOCK_LOG"
run_r2; check "store-only path publishes" 0 "$?"
[ "$(cat "$MOCK_SA_CAPTURE" 2>/dev/null)" = '{"type":"service_account"}' ] && r=ok || r="wrong: $(cat "$MOCK_SA_CAPTURE" 2>/dev/null)"
check "store SA reached the upload stage" ok "$r"
rm -f "$MOCK_SECRETS/PLAY_SERVICE_ACCOUNT_JSON" "$MOCK_LOG"
# a leftover mini-gate env value must NOT rescue the step once the store
# denies: one source means one policy
OUTS="$(cd "$WORK/repo" && PLAY_SERVICE_ACCOUNT_JSON='{"type":"legacy-mini-gate"}' ./.buildkite/commands/auris-r2-apk.sh 2>&1 >/dev/null)"; RCS=$?
check "secret-get denial fails the step" 1 "$RCS"
echo "$OUTS" | grep -q "PLAY_SERVICE_ACCOUNT_JSON missing" && r=ok || r="wrong: $OUTS"
check "denial names the missing credential" ok "$r"
printf '{"type":"service_account"}' > "$MOCK_SECRETS/PLAY_SERVICE_ACCOUNT_JSON"

# 2b. CHECKSUM FAIL-CLOSED: the install branches are the security gates.
# The curl mock serves tampered bytes for release downloads, so:
# (a) an interpreter too old sends the step into the ruby install, whose
#     digest check must fail the step BEFORE any tar unpacks; and
# (b) rclone missing from PATH sends it into the rclone install, whose
#     digest check must fail the step. Neither may publish anything.
# a PATH without apt-get (pkg-config stays in $WORK/bin)
rm -rf "$WORK/bin-noapt"; mkdir -p "$WORK/bin-noapt"
for f in "$WORK/bin"/*; do b="$(basename "$f")"; [ "$b" = apt-get ] || ln -s "$f" "$WORK/bin-noapt/$b"; done
rm -f "$MOCK_CURL_ARGV" "$MOCK_CURL_STDIN" "$MOCK_LOG"
# a clean slate, so "nothing published" is checkable after the failure
rm -rf "$MOCK_STORE/auris-download" "$WORK/repo"/*.apk* "$WORK/repo"/latest.*
OUTC="$(cd "$WORK/repo" && MOCK_RUBY_VERSION=3.2.3 ./.buildkite/commands/auris-r2-apk.sh 2>&1 >/dev/null)"; RCC=$?
check "old interpreter + tampered tarball fails the step" 1 "$RCC"
echo "$OUTC" | grep -q "ruby tarball failed the checksum" && r=ok || r="wrong: $OUTC"
check "ruby checksum failure names itself" ok "$r"
find "$WORK/repo" "$WORK/store" -name '*.apk' 2>/dev/null | grep -q . && r=published || r=ok
check "nothing published after the ruby checksum failure" ok "$r"
[ -f "$WORK/repo/ruby-3.4.9-ubuntu-24.04-x64.tar.gz" ] && r=kept || r=ok
check "tampered ruby tarball removed" ok "$r"
# (b) rclone not on PATH: same PATH minus the rclone stub
rm -rf "$WORK/bin2"; mkdir -p "$WORK/bin2"
for f in "$WORK/bin"/*; do b="$(basename "$f")"; [ "$b" = rclone ] || ln -s "$f" "$WORK/bin2/$b"; done
# The host may carry a REAL rclone (e.g. /usr/local/bin) that `command -v`
# would find and use to skip the install branch; strip every PATH dir that
# has one, so PATH resolves NO rclone anywhere.
BASE_PATH="$(printf '%s' "$PATH" | tr ':' '\n' | while IFS= read -r d; do [ -x "$d/rclone" ] || printf '%s\n' "$d"; done | paste -sd: -)"
rm -rf "$MOCK_STORE/auris-download" "$WORK/repo"/*.apk* "$WORK/repo"/latest.*
rm -f "$MOCK_LOG"
OUTR="$(cd "$WORK/repo" && PATH="$WORK/bin2:$BASE_PATH" ./.buildkite/commands/auris-r2-apk.sh 2>&1 >/dev/null)"; RCR=$?
check "rclone missing + tampered zip fails the step" 1 "$RCR"
echo "$OUTR" | grep -q "rclone zip failed the checksum" && r=ok || r="wrong: $OUTR"
check "rclone checksum failure names itself" ok "$r"
find "$WORK/repo" "$WORK/store" -name '*.apk' 2>/dev/null | grep -q . && r=published || r=ok
check "nothing published after the rclone checksum failure" ok "$r"

# (b2) NATIVE GEM HEADERS: the pinned image has no libffi headers, so
# the tools script must install libffi-dev+pkg-config BEFORE bundle
# install, and fail closed when they are still unavailable.
# (i) install fails -> fail closed, message names the install
rm -f "$MOCK_LOG"
OUTH="$(cd "$WORK/repo" && MOCK_PKG_CONFIG_LIBFFI=absent MOCK_APT_GET_EXIT=100 ./.buildkite/commands/auris-r2-apk.sh 2>&1 >/dev/null)"; RCH=$?
check "apt install failure fails the step" 1 "$RCH"
echo "$OUTH" | grep -q "libffi-dev/pkg-config install failed" && r=ok || r="wrong: $OUTH"
check "apt failure names the install" ok "$r"
# (ii) success path: absent -> apt ok -> headers afterwards -> step goes on
rm -f "$MOCK_LOG" "$MOCK_APT_DONE"
rm -rf "$MOCK_STORE/auris-download" "$WORK/repo"/*.apk* "$WORK/repo"/latest.*
OUTS="$(cd "$WORK/repo" && MOCK_PKG_CONFIG_LIBFFI=absent ./.buildkite/commands/auris-r2-apk.sh 2>&1 >/dev/null)"; RCS=$?
check "absent headers + successful install completes the step" 0 "$RCS"
[ -f "$MOCK_APT_DONE" ] && r=ok || r="apt marker missing"
check "success path ran the apt install" ok "$r"
grep -q -- "--no-install-recommends" "$MOCK_LOG" && r=ok || r="missing --no-install-recommends"
check "header install uses --no-install-recommends" ok "$r"
FIRST_APT="$(grep -n 'apt-get' "$MOCK_LOG" | head -1 | cut -d: -f1)"
FIRST_BUNDLE="$(grep -n 'bundle' "$MOCK_LOG" | head -1 | cut -d: -f1)"
[ -n "$FIRST_APT" ] && [ -n "$FIRST_BUNDLE" ] && [ "$FIRST_APT" -lt "$FIRST_BUNDLE" ] && r=ok || r="apt=$FIRST_APT bundle=$FIRST_BUNDLE"
check "headers installed BEFORE any bundle call" ok "$r"
# (iii) headers already present -> apt never called
rm -f "$MOCK_LOG" "$MOCK_APT_DONE"
OUTP="$(cd "$WORK/repo" && ./.buildkite/commands/auris-r2-apk.sh 2>&1 >/dev/null)"; RCP=$?
check "headers present completes the step" 0 "$RCP"
grep -q "apt-get" "$MOCK_LOG" && r="apt ran: $(grep apt-get "$MOCK_LOG" | head -1)" || r=ok
check "headers present skips apt entirely" ok "$r"
# (iv) apt-get reachable but broken -> the install-failed branch
rm -rf "$WORK/bin-noapt"; mkdir -p "$WORK/bin-noapt"
for f in "$WORK/bin"/*; do b="$(basename "$f")"; [ "$b" = apt-get ] || ln -s "$f" "$WORK/bin-noapt/$b"; done
printf '#!/bin/bash\nexit 127\n' > "$WORK/bin-noapt/apt-get"; chmod +x "$WORK/bin-noapt/apt-get"
rm -f "$MOCK_LOG"
OUTN="$(cd "$WORK/repo" && MOCK_PKG_CONFIG_LIBFFI=absent PATH="$WORK/bin-noapt:$BASE_PATH" ./.buildkite/commands/auris-r2-apk.sh 2>&1 >/dev/null)"; RCN=$?
check "broken apt-get + no headers fails closed" 1 "$RCN"
echo "$OUTN" | grep -q "libffi-dev/pkg-config install failed" && r=ok || r="wrong: $OUTN"
check "broken-apt failure names the install" ok "$r"
# (v) NO apt-get reachable anywhere -> the command -v branch, whose
# message only that branch prints. PATH points ONLY at a directory of
# symlinks to the system tools the step needs (none of them apt-get)
# plus the stubs; works on the Linux runner, where /usr/bin has apt-get.
rm -rf "$WORK/bin-noapt2"; mkdir -p "$WORK/bin-noapt2"
for f in "$WORK/bin"/*; do b="$(basename "$f")"; [ "$b" = apt-get ] || ln -s "$f" "$WORK/bin-noapt2/$b"; done
for d in /usr/bin /bin /usr/local/bin; do
  [ -d "$d" ] || continue
  for b in dirname mkdir cat sed awk grep tar find head xargs mv chmod tr shasum sha256sum uname cp rm basename install ruby bundle gem; do
    [ -e "$WORK/bin-noapt2/$b" ] || [ -x "$d/$b" ] && ln -s "$d/$b" "$WORK/bin-noapt2/$b" 2>/dev/null
  done
done
[ -x "$WORK/bin-noapt2/dirname" ] || { echo "test setup: no dirname on this host"; exit 1; }
rm -f "$MOCK_LOG"
OUTV="$(cd "$WORK/repo" && MOCK_PKG_CONFIG_LIBFFI=absent PATH="$WORK/bin-noapt2" ./.buildkite/commands/auris-r2-apk.sh 2>&1 >/dev/null)"; RCV=$?
check "no apt-get reachable + no headers fails closed" 1 "$RCV"
echo "$OUTV" | grep -q "libffi development headers unavailable" && r=ok || r="wrong: $OUTV"
check "no-apt failure names the unavailable headers" ok "$r"

# (c) WRONG LAYOUT: the layout check is its own function, tested directly
# on a fixture (no env override on the digest: the pin is a constant, and
# the end-to-end rows above already prove the checksum gate fails the
# step and publishes nothing).
FIXDIR="$WORK/badlayout"; rm -rf "$FIXDIR"; mkdir -p "$FIXDIR/bin"
printf '#!/bin/sh\necho ruby 3.4.9 wrong-layout\n' > "$FIXDIR/bin/ruby"
chmod +x "$FIXDIR/bin/ruby"
FIXTGZ="$WORK/badlayout.tgz"
tar -czf "$FIXTGZ" -C "$FIXDIR" bin
BAD_RUBY_DIR="$WORK/toolcache/Ruby/3.4.9/x64"
OUTF="$(. .buildkite/commands/auris-hosted-tools-lib.sh; check_ruby_layout "$BAD_RUBY_DIR" "$FIXTGZ" 2>&1)"; RCF=$?
check "wrong-layout check fails" 1 "$RCF"
echo "$OUTF" | grep -q "no ruby at ${BAD_RUBY_DIR}/bin/ruby" && r=ok || r="wrong: $OUTF"
check "wrong-layout failure names the expected path" ok "$r"
# exact line: a tar listing entry, not the failure message that mentions the path
echo "$OUTF" | grep -qx "bin/ruby" && r=ok || r="no tar listing in: $OUTF"
check "wrong-layout failure prints the tar listing" ok "$r"
[ -f "$FIXTGZ" ] && r=ok || r=gone
check "wrong-layout fixture kept for the diagnostic (removal is the caller's)" ok "$r"
# good layout passes: a dir with x64/bin/ruby returns 0
GOODDIR="$WORK/goodlayout"; mkdir -p "$GOODDIR/x64/bin"
printf '#!/bin/sh\n' > "$GOODDIR/x64/bin/ruby"; chmod +x "$GOODDIR/x64/bin/ruby"
. .buildkite/commands/auris-hosted-tools-lib.sh
check_ruby_layout "$GOODDIR/x64" "$FIXTGZ"; RCG=$?
check "good layout passes the check" 0 "$RCG"
# sourcing the lib only must NOT arm the order gate (definitions, no side effects)
[ "${AURIS_TOOLS_READY:-UNSET}" = UNSET ] && r=ok || r="set to ${AURIS_TOOLS_READY}"
check "lib sourcing sets no AURIS_TOOLS_READY" ok "$r"

printf '{"type":"service_account"}' > "$MOCK_SECRETS/PLAY_SERVICE_ACCOUNT_JSON"

# 1c. PUT failure with a canary in the R2 error body: fixed diagnostic only.
# Remove the versioned object first so the PUT actually runs (an existing
# identical object would take the 412 resume path and never exercise it).
rm -f "$MOCK_STORE/auris-download/apk/auris-8.20-9522.apk"
OUTC="$(cd "$WORK/repo" && MOCK_CURL_FAIL_BODY='<Error>canary-r2-secret-77</Error>' ./.buildkite/commands/auris-r2-apk.sh 2>&1)"; RCC=$?
check "PUT 500 fails the step" 1 "$RCC"
printf '%s' "$OUTC" | grep -q "HTTP 500" && r=ok || r=missing
check "PUT failure prints status" ok "$r"
printf '%s' "$OUTC" | grep -q "canary-r2-secret" && r=leaked || r=clean
check "R2 error-body canary stays out of logs" clean "$r"

# 2. Retry with identical bytes: resumes, aliases refreshed, no overwrite.
run_r2; check "identical-byte retry resumes" 0 "$?"

# 3. Existing versioned object with DIFFERENT bytes: refuse.
printf 'different-bytes' > "$MOCK_STORE/auris-download/apk/auris-8.20-9522.apk"
run_r2; check "different-byte collision refused" 1 "$?"

# 4. Older run finishing late: INCOMING 9522 vs EXISTING 9600 -- the skip
# must actually trigger, and BOTH aliases stay at the newer version.
printf 'dummy-apk-bytes-v1' > "$MOCK_STORE/auris-download/apk/auris-8.20-9522.apk"
printf '9522' > "$MOCK_META/uploaded-version-code"
printf '{"versionCode": 9600}' > "$MOCK_STORE/auris-download/apk/latest.json"
printf 'newer-apk-bytes' > "$MOCK_STORE/auris-download/apk/latest.apk"
OUT4="$(cd "$WORK/repo" && ./.buildkite/commands/auris-r2-apk.sh 2>&1)"; RC4=$?
check "older run exits cleanly" 0 "$RC4"
printf '%s' "$OUT4" | grep -q "leaving aliases untouched" && r=ok || r=noskip
check "skip path actually taken" ok "$r"
grep -q '"versionCode": 9600' "$MOCK_STORE/auris-download/apk/latest.json" && r=ok || r=moved
check "latest.json NOT moved backwards" ok "$r"
[ "$(cat "$MOCK_STORE/auris-download/apk/latest.apk")" = "newer-apk-bytes" ] && r=ok || r=moved
check "latest.apk NOT moved backwards" ok "$r"

# 4c. Malformed latest.json (listed + readable, but not valid JSON with an
# integer versionCode): fail closed, aliases untouched. Distinct from absent.
printf '{"versionCode": "not-a-number"}' > "$MOCK_STORE/auris-download/apk/latest.json"
run_r2; check "malformed latest.json fails closed" 1 "$?"
grep -q '"versionCode": "not-a-number"' "$MOCK_STORE/auris-download/apk/latest.json" && r=ok || r=overwritten
check "malformed case leaves aliases untouched" ok "$r"
printf 'not json at all' > "$MOCK_STORE/auris-download/apk/latest.json"
run_r2; check "non-JSON latest.json fails closed" 1 "$?"
printf '{"versionCode": true}' > "$MOCK_STORE/auris-download/apk/latest.json"
run_r2; check "boolean versionCode fails closed" 1 "$?"
printf '{"versionCode": 99999999999999999999}' > "$MOCK_STORE/auris-download/apk/latest.json"
run_r2; check "out-of-range versionCode fails closed" 1 "$?"
printf '{"versionCode": 0}' > "$MOCK_STORE/auris-download/apk/latest.json"
run_r2; check "zero versionCode fails closed" 1 "$?"
# restore sane state for later controls
printf '{"versionCode": 9522}' > "$MOCK_STORE/auris-download/apk/latest.json"

# 4b. A failed alias READ (not absence) must be fatal, never publish blind.
# Fail ONLY the listing (the retry byte-check cat must still work), and
# assert the listing-specific diagnostic.
OUTL="$(cd "$WORK/repo" && MOCK_RCLONE_LSF_FAIL=1 ./.buildkite/commands/auris-r2-apk.sh 2>&1)"; RCL=$?
check "failed alias listing is fatal" 1 "$RCL"
printf '%s' "$OUTL" | grep -q "could not list apk/" && r=ok || r=missing
check "listing failure prints its own diagnostic" ok "$r"

# 5. Play step records the CARRIED built version, not its checkout's base.
cp "$DIR/.buildkite/commands/auris-play-upload.sh" "$WORK/repo/.buildkite/commands/"
chmod +x "$WORK/repo/.buildkite/commands/"*.sh
cp "$DIR/.buildkite/commands/auris-verify-bundle-signature.sh" "$WORK/repo/.buildkite/commands/" 2>/dev/null || true
cat > "$WORK/repo/.buildkite/commands/auris-verify-bundle-signature.sh" <<'MOCK'
#!/bin/bash
exit 0
MOCK
mkdir -p "$WORK/repo/app/build/outputs/bundle/release"
printf 'aab' > "$WORK/repo/app/build/outputs/bundle/release/app-release.aab"
mkdir -p "$MOCK_ARTIFACTS/app/build/outputs/bundle/release"
printf 'aab' > "$MOCK_ARTIFACTS/app/build/outputs/bundle/release/app-release.aab"
# The carried version must come from the PRODUCER, not a hand-seeded fixture:
# seeding it here would prove only that the consumer reads a file, and would
# stay green if the release step stopped uploading it. Run the real release
# script into the same artifact store the consumer downloads from.
cp "$DIR/.buildkite/commands/auris-release-aab.sh" "$WORK/repo/.buildkite/commands/"
# The variant guards run against a real AAB, which this fixture does not build:
# carry stubs that record the call (their behavior lives in their own control tests).
cat > "$WORK/repo/.buildkite/scripts/debuglog-release-guard.sh" <<'GUARDSTUB'
#!/bin/bash
echo "guard called: $@" >> .buildkite/scripts/variant-guards-called.log
GUARDSTUB
cat > "$WORK/repo/.buildkite/scripts/release-variant-check.sh" <<'CHECKSTUB'
#!/bin/bash
echo "variant-check called: $@" >> .buildkite/scripts/variant-guards-called.log
CHECKSTUB
chmod +x "$WORK/repo/.buildkite/scripts/debuglog-release-guard.sh" "$WORK/repo/.buildkite/scripts/release-variant-check.sh"
# The release step runs the sentry-upload-proof gate on gradle's captured log.
cp "$DIR/.buildkite/scripts/sentry-upload-proof.rb" "$WORK/repo/.buildkite/scripts/"
# The release step exports the native FetchContent dirs through this helper.
cp "$DIR/.buildkite/scripts/native-deps.sh" "$WORK/repo/.buildkite/scripts/"
# The release step sources the JVM-caps helper; carry it so the step survives the source line.
cp "$DIR/.buildkite/commands/auris-release-jvm-caps.sh" "$WORK/repo/.buildkite/commands/"
chmod +x "$WORK/repo/.buildkite/commands/"*.sh
# Both release steps now assert the repo's pinned ruby and bundler before doing any work. This
# control targets the artifact hand-off, so give the fixture the pinned pair rather than whatever

# The release step prepares native dependency trees before building; this control targets the
# artifact hand-off, so stub that preparation with two already-present trees. No clone, no network.
mkdir -p "$WORK/repo/.buildkite/scripts" "$WORK/repo/native-trees/llama" "$WORK/repo/native-trees/oboe"
cat > "$WORK/repo/.buildkite/scripts/native-deps.sh" <<'NATIVESTUB'
#!/bin/bash
printf 'FETCHCONTENT_SOURCE_DIR_LLAMA=%s/native-trees/llama\n' "$PWD"
printf 'FETCHCONTENT_SOURCE_DIR_OBOE=%s/native-trees/oboe\n' "$PWD"
NATIVESTUB
chmod +x "$WORK/repo/.buildkite/scripts/native-deps.sh"
(
  cd "$WORK/repo"
  # The fixture's environment carries proxy variables (the agent daemon exports
  # all_proxy on the runner), so the gradle proxy strip is proven, not assumed.
  # Producer fixture: the signing gate needs a real keystore; Gradle and the
  # signature verifier are stubbed because this control targets the artifact
  # hand-off, not signing (keystore-decode.test.sh owns that gate).
  keytool -genkeypair -keystore producer.keystore -alias upload -storepass testpass \
    -keypass testpass -dname "CN=PairControl" -keyalg RSA -keysize 2048 -validity 1 >/dev/null 2>&1
  printf 'org.gradle.jvmargs=-Xmx1g\n' > gradle.properties
  printf 'rootProject.name="x"\n' > settings.gradle.kts
  mkdir -p app
  cat > gradlew <<'PRODSTUB'
#!/bin/bash
printf '%s\n' "$*" > gradlew-args.txt
# Record which proxy variables the Gradle invocation inherited: the lane must
# strip them for this command (sentry-cli cannot traverse the runner's proxy).
: > gradlew-env.txt
for v in all_proxy ALL_PROXY http_proxy HTTP_PROXY https_proxy HTTPS_PROXY; do
  val="${!v:-}"
  [ -n "$val" ] && printf '%s=%s\n' "$v" "$val" >> gradlew-env.txt
done
# The sentry-upload-proof gate audits this log; a realistic stub carries the
# proven-upload lines.
echo '> Task :app:sentryUploadSourceBundleRelease'
echo 'Nothing to upload, all files are on the server'
echo '> Task :app:uploadSentryProguardMappingsRelease'
echo 'Nothing to upload, all files are on the server'
echo 'BUILD SUCCESSFUL in 1m'
exit 0
PRODSTUB
  chmod +x gradlew
  cat > .buildkite/commands/auris-verify-bundle-signature.sh <<'PRODSTUB'
#!/bin/bash
exit 0
PRODSTUB
  chmod +x .buildkite/commands/auris-verify-bundle-signature.sh
  # A DIFFERENT base from the consumer's checkout, so a consumer reading its
  # own version.properties cannot coincidentally produce the right answer.
  printf 'versionName=8.20\nversionCode=1000\n' > version.properties
  PATH="$WORK/repo/pin-bin:$PATH" \
  JAVA_HOME="$PAIR_JAVA_HOME" \
  ANDROID_UPLOAD_KEYSTORE_B64="$(openssl base64 -A < producer.keystore)" \
  ANDROID_UPLOAD_KEYSTORE_PASSWORD=testpass \
  ANDROID_UPLOAD_KEY_ALIAS=upload \
  ANDROID_UPLOAD_KEY_PASSWORD=testpass \
  AURIS_GOOGLE_SERVICES_JSON_B64="$(printf '{"package":"fm.auris"}' | openssl base64 -A)" \
  AURIS_SECRET_PROPERTIES="measureBuildsEnabled=false
sentryAuthToken=dummy-token-for-fixture
sentryOrg=dummy-org
sentryAndroidProject=dummy-project" \
  all_proxy=http://localhost:7897 \
  https_proxy=http://localhost:7897 \
  BUILDKITE_BUILD_NUMBER=8522 AURIS_RELEASE_AGENT_RAM_GB=8 \
    ./.buildkite/commands/auris-release-aab.sh > /tmp/r2-prod.out 2>&1
)
check "producer runs and carries its built version" 0 "$?"

# The whitespace value is GENERATED (printf tabs), never literal trailing
# spaces in this file: the diff check strips those, silently un-blanking the
# case. A comment cannot sit inside the env-prefix continuation either.
# A whitespace-only value is EMPTY to Java Properties: the release lane's
# Sentry gate must abort on it, or a secrets hook emitting "sentryAuthToken=   "
# silently disables the mapping upload again. Rerun the producer in the SAME
# fixture repo with the token blanked to whitespace and require exit 1.
(
  cd "$WORK/repo"
  # The token must arrive IN the secrets payload as whitespace-only: the gate
  # reads what the hook delivered, and Java Properties will parse that value
  # as empty.
  PATH="$WORK/repo/pin-bin:$PATH" \
  JAVA_HOME="$PAIR_JAVA_HOME" \
  ANDROID_UPLOAD_KEYSTORE_B64="$(openssl base64 -A < producer.keystore)" \
  ANDROID_UPLOAD_KEYSTORE_PASSWORD=testpass \
  ANDROID_UPLOAD_KEY_ALIAS=upload \
  ANDROID_UPLOAD_KEY_PASSWORD=testpass \
  AURIS_GOOGLE_SERVICES_JSON_B64="$(printf '{"package":"fm.auris"}' | openssl base64 -A)" \
  AURIS_SECRET_PROPERTIES="measureBuildsEnabled=false
sentryAuthToken=$(printf '\t\t')
sentryOrg=dummy-org
sentryAndroidProject=dummy-project" \
  BUILDKITE_BUILD_NUMBER=8522 AURIS_RELEASE_AGENT_RAM_GB=8 \
    ./.buildkite/commands/auris-release-aab.sh > "$WORK/ws.out" 2>&1
)
# Exit 1 alone is not the evidence: any later failure would give the same code.
# The lane must have aborted AT THE GATE, saying which key was unusable.
WS_RC=$?
grep -q "no usable sentryAuthToken" "$WORK/ws.out" && [ "$WS_RC" = 1 ]
check "a whitespace-only Sentry token aborts the lane at the gate" 0 "$?"
grep "no usable sentryAuthToken" "$WORK/ws.out" | sed "s/^/    /"
# The release build must UPLOAD the ProGuard mapping: the Sentry gradle plugin
# uploads when CI=true and the token/org/project properties are present, and
# the release secrets carry them. An explicit skip flag (added when the
# secrets had no token) silently turns crash reports into unsymbolicated
# stack traces, so its presence fails this row. But a skip-flag scan of a
# MISSING or WRONG args file would fail to read as evidence: if the stub
# stopped recording, this row would pass on absence. So the row first
# requires the file to exist and to carry the release task itself.
[ -s "$WORK/repo/gradlew-args.txt" ] \
  && grep -q ':app:bundleRelease' "$WORK/repo/gradlew-args.txt" \
  || { FAIL=$((FAIL+1)); echo "FAIL: gradlew-args.txt missing or does not name :app:bundleRelease (stub stopped recording the invocation?)"; }
grep -q 'skipSentryProguardMappingUpload' "$WORK/repo/gradlew-args.txt" \
  && { FAIL=$((FAIL+1)); echo "FAIL: release build skips the Sentry mapping upload"; } \
  || { PASS=$((PASS+1)); echo "ok: release build uploads the Sentry mapping (no skip flag)"; }
# The Gradle invocation must NOT inherit proxy variables: sentry-cli gets
# SSL_ERROR_SYSCALL through the runner's proxy while direct works (#116). The
# fixture's environment sets all_proxy/https_proxy; the stub records whatever
# survived, and any survivor fails this row.
if [ -s "$WORK/repo/gradlew-env.txt" ]; then
  FAIL=$((FAIL+1)); echo "FAIL: gradle inherited proxy variables: $(tr '\n' ' ' < "$WORK/repo/gradlew-env.txt")"
else
  PASS=$((PASS+1)); echo "ok: gradle runs with proxy variables stripped"
fi
# 1000 base + 8522 build number = 9522, produced by the real script.
check "producer uploaded built-version-code.txt to the artifact store" 9522 "$(cat "$MOCK_ARTIFACTS/built-version-code.txt" 2>/dev/null)"
# fastlane stub: success without touching anything.
cat > "$WORK/bin/fastlane-stub" <<'MOCK'
#!/bin/bash
exit 0
MOCK
# The play script calls `bundle exec fastlane supply`; our bundle mock handles
# ruby fetches -- extend it to succeed for fastlane too.
cat > "$WORK/bin/bundle" <<'MOCK'
#!/bin/bash
# Answer the interpreter gate's probe with the version the fixture's lockfile pins.
if [ "$1" = "-v" ] || [ "$1" = "--version" ]; then
  echo "Bundler version $(awk '/^BUNDLED WITH/{getline; gsub(/[ \t]/,""); print}' Gemfile.lock)"
  exit 0
fi
if [ "$1" = install ]; then touch "$MOCK_BUNDLE_INSTALLED"; exit 0; fi
if [ "$1 $2" = "exec ruby" ]; then
  [ -f "$MOCK_BUNDLE_INSTALLED" ] || { echo "FAIL: exec without install" >&2; exit 1; }
  cp "$MOCK_APK" "$6"
fi
exit 0
MOCK
chmod +x "$WORK/bin/bundle"
# Same for ruby: a version-reporting WRAPPER, so the real interpreter still runs everything else.
cat > "$WORK/bin/ruby" <<'MOCK'
#!/bin/bash
if [ "$1" = "-v" ] || [ "$1" = "--version" ]; then
  echo "ruby $(cat .ruby-version) (fixture) [arm64-darwin]"
  exit 0
fi
exec REAL_RUBY_PLACEHOLDER "$@"
MOCK
sed -i.bak "s|REAL_RUBY_PLACEHOLDER|$(command -v ruby)|" "$WORK/bin/ruby" && rm -f "$WORK/bin/ruby.bak"
chmod +x "$WORK/bin/ruby"
rm -f "$MOCK_META/uploaded-version-code"
# The consumer checks out its OWN copy: restore the base version so reading
# its own file would give 9452, not the carried 9522.
printf 'versionName=8.20\nversionCode=9452\n' > "$WORK/repo/version.properties"
rm -f "$WORK/repo/built-version-code.txt"
(cd "$WORK/repo" && PLAY_SERVICE_ACCOUNT_JSON='{"type":"service_account"}' \
  ./.buildkite/commands/auris-play-upload.sh >/dev/null 2>&1)
check "play step succeeds with carried version" 0 "$?"
check "recorded version is the BUILT one (9522), not checkout base (9452)" 9522 "$(cat "$MOCK_META/uploaded-version-code" 2>/dev/null)"

# 6. A missing/corrupt carried version must fail BEFORE the upload, not after.
# Play rejects a duplicate versionCode, so "upload then discover the version is
# bad" is unrecoverable: the release is live and every re-run fails on the
# duplicate. The fastlane stub records that it ran, so the assertion is on the
# irreversible ACTION, not on the exit code alone.
cat > "$WORK/bin/bundle" <<'MOCK'
#!/bin/bash
# The upload step asserts the pinned pair before any gem work; answer that probe with the
# version the fixture's lockfile pins, so this control is not coupled to the host's bundler.
if [ "$1" = "-v" ] || [ "$1" = "--version" ]; then
  echo "Bundler version $(awk '/^BUNDLED WITH/{getline; gsub(/[ \t]/,""); print}' Gemfile.lock)"
  exit 0
fi
if [ "$1" = install ]; then touch "$MOCK_BUNDLE_INSTALLED"; exit 0; fi
if [ "$1 $2" = "exec fastlane" ]; then touch "$MOCK_FASTLANE_RAN"; exit 0; fi
if [ "$1 $2" = "exec ruby" ]; then
  [ -f "$MOCK_BUNDLE_INSTALLED" ] || { echo "FAIL: exec without install" >&2; exit 1; }
  cp "$MOCK_APK" "$6"
fi
exit 0
MOCK
chmod +x "$WORK/bin/bundle"
export MOCK_FASTLANE_RAN="$WORK/fastlane-ran"

for BAD in missing corrupt; do
  rm -f "$MOCK_FASTLANE_RAN" "$MOCK_META/uploaded-version-code"
  # A fresh checkout per case: the script downloads into its own cwd, so a
  # leftover file from the previous run would satisfy `head` and hide the defect.
  rm -f "$WORK/repo/built-version-code.txt"
  if [ "$BAD" = missing ]; then
    rm -f "$MOCK_ARTIFACTS/built-version-code.txt"
  else
    printf 'not-a-number\n' > "$MOCK_ARTIFACTS/built-version-code.txt"
  fi
(cd "$WORK/repo" && PLAY_SERVICE_ACCOUNT_JSON='{"type":"service_account"}' \
    ./.buildkite/commands/auris-play-upload.sh >/dev/null 2>&1)
  check "$BAD carried version fails the step" 1 "$?"
  [ ! -f "$MOCK_FASTLANE_RAN" ] \
    && { PASS=$((PASS+1)); echo "ok: $BAD carried version never reaches fastlane (no irreversible upload)"; } \
    || { FAIL=$((FAIL+1)); echo "FAIL: $BAD carried version UPLOADED before failing"; }
done
# Restore a good carried version for any later case.
printf '9522\n' > "$MOCK_ARTIFACTS/built-version-code.txt"

# 7. A meta-data write failure AFTER a successful upload strands the release:
# Play has the bundle, R2 never runs (it needs uploaded-version-code), and a
# re-run cannot recover because Play rejects the duplicate versionCode. So the
# already-validated version must be recorded BEFORE the irreversible upload.
rm -f "$MOCK_FASTLANE_RAN" "$WORK/repo/built-version-code.txt"
printf '9522\n' > "$MOCK_ARTIFACTS/built-version-code.txt"
rm -f "$MOCK_META/uploaded-version-code"
(cd "$WORK/repo" && PLAY_SERVICE_ACCOUNT_JSON='{"type":"service_account"}' \
  MOCK_META_SET_FAILS=1 ./.buildkite/commands/auris-play-upload.sh >/dev/null 2>&1)
check "meta-data write failure fails the step" 1 "$?"
[ ! -f "$MOCK_FASTLANE_RAN" ] \
  && { PASS=$((PASS+1)); echo "ok: meta-data failure happens BEFORE any upload (release not stranded)"; } \
  || { FAIL=$((FAIL+1)); echo "FAIL: uploaded to Play then failed to record the version -- unrecoverable"; }

# 9. Auto-upload on main: a plain run takes the upload path end to end --
# records the version, reaches fastlane. This pins the default:
rm -f "$MOCK_FASTLANE_RAN" "$MOCK_META/uploaded-version-code" "$WORK/repo/built-version-code.txt"
printf '9522\n' > "$MOCK_ARTIFACTS/built-version-code.txt"
(cd "$WORK/repo" && PLAY_SERVICE_ACCOUNT_JSON='{"type":"service_account"}' \
  ./.buildkite/commands/auris-play-upload.sh >/dev/null 2>&1)
check "flagless play step uploads" 0 "$?"
[ -f "$MOCK_FASTLANE_RAN" ] \
  && { PASS=$((PASS+1)); echo "ok: flagless play step reaches fastlane"; } \
  || { FAIL=$((FAIL+1)); echo "FAIL: flagless play step dry-ran (no fastlane)"; }
check "flagless play step records the version" 9522 "$(cat "$MOCK_META/uploaded-version-code" 2>/dev/null)"

# 9b. The R2 publish likewise publishes (versioned object + aliases) on
# a plain run, no flag needed. Exit 0 alone is not evidence: the old
# no-op path also exited 0 without a flag. Assert the objects.
rm -f "$MOCK_ARTIFACTS"/*.apk 2>/dev/null
rm -rf "$MOCK_STORE/auris-download"
(cd "$WORK/repo" && PLAY_SERVICE_ACCOUNT_JSON='{"type":"service_account"}' \
  ./.buildkite/commands/auris-r2-apk.sh >/dev/null 2>&1)
check "flagless R2 publish publishes" 0 "$?"
[ -f "$MOCK_STORE/auris-download/apk/auris-8.20-9522.apk" ] && r=ok || r=missing
check "flagless R2 versioned object created" ok "$r"
grep -q '"versionCode": 9522' "$MOCK_STORE/auris-download/apk/latest.json" && r=ok || r=missing
check "flagless R2 latest.json at 9522" ok "$r"
[ -f "$MOCK_STORE/auris-download/apk/latest.apk" ] && r=ok || r=missing
check "flagless R2 latest.apk published" ok "$r"

# 10. A buildkite-agent failure must FAIL the step, not be walked past: a dropped
# artifact strands the NEXT step just as a dropped meta-data write strands this
# one. The scripts rely on their `#!/bin/bash -eu` shebang for this, which is why
# every invocation here runs them as EXECUTABLES -- `bash script` drops those
# flags and would test a laxer script than Buildkite runs.
rm -f "$MOCK_FASTLANE_RAN" "$WORK/repo/built-version-code.txt"
printf '9522\n' > "$MOCK_ARTIFACTS/built-version-code.txt"
(cd "$WORK/repo" && PLAY_SERVICE_ACCOUNT_JSON='{"type":"service_account"}' \
  MOCK_DOWNLOAD_FAILS=1 ./.buildkite/commands/auris-play-upload.sh >/dev/null 2>&1)
check "artifact download failure fails the Play step" 1 "$?"
[ ! -f "$MOCK_FASTLANE_RAN" ] \
  && { PASS=$((PASS+1)); echo "ok: download failure never reaches fastlane"; } \
  || { FAIL=$((FAIL+1)); echo "FAIL: uploaded despite a failed artifact download"; }

echo "$PASS passed, $FAIL failed"
[ "$FAIL" = 0 ]
