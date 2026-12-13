#!/bin/bash -eu
# Definitions-only functions live in the lib; this script does the work.
. "$(dirname "${BASH_SOURCE[0]}")/auris-hosted-tools-lib.sh"

# Sourced by the R2 release step. Installs what the
# pinned android-sdk image lacks: rclone and the pinned Ruby interpreter.
# Expects the caller's cwd to be the repository root.

# --- native gem headers ---------------------------------------------------
# fiddle (gettext -> locale, pulled in by the release toolkit's fastlane
# plugin) builds a native extension and needs libffi headers, which the
# pinned android-sdk image does not ship. Install them at run time
# (spec's call; a failing apt fetch fails a release run and we move to a
# derived pinned image then), before any bundle install, with no
# recommends, failing closed if they are still unavailable.
if ! pkg-config --exists libffi 2>/dev/null; then
  command -v apt-get >/dev/null 2>&1 || { echo "FAIL: libffi development headers unavailable; native gems (fiddle) cannot build" >&2; exit 1; }
  apt-get update -qq \
    && apt-get install -y --no-install-recommends libffi-dev pkg-config \
    || { echo "FAIL: libffi-dev/pkg-config install failed; native gems cannot build" >&2; exit 1; }
  pkg-config --exists libffi 2>/dev/null \
    || { echo "FAIL: libffi headers still unavailable after install" >&2; exit 1; }
fi

# --- pinned rclone -------------------------------------------------------
# The hosted image does not ship rclone. Install the pinned release from
# rclone's own GitHub releases; the checksum is the linux-amd64 line of
# that release's PGP-signed SHA256SUMS asset, so the zip is verified
# against the publisher's manifest, not against this file. (The release
# API's digest field is empty for these assets.)
RCLONE_VERSION="1.68.2"
RCLONE_SHA256="0e6fa18051e67fc600d803a2dcb10ddedb092247fc6eee61be97f64ec080a13c"
if ! command -v rclone >/dev/null 2>&1; then
  command -v unzip >/dev/null 2>&1 || { echo "FAIL: unzip missing; cannot install rclone" >&2; exit 1; }
  ZIP="rclone-v${RCLONE_VERSION}-linux-amd64.zip"
  curl --fail --silent --show-error --retry 3 --retry-delay 5 \
    --location -o "$ZIP" \
    "https://github.com/rclone/rclone/releases/download/v${RCLONE_VERSION}/${ZIP}"
  GOT_SHA="$( (command -v sha256sum >/dev/null 2>&1 && sha256sum || shasum -a 256) < "$ZIP" | awk '{print $1}')"
  if [ "$GOT_SHA" != "$RCLONE_SHA256" ]; then
    echo "FAIL: rclone zip failed the checksum; nothing published" >&2
    rm -f "$ZIP"; exit 1
  fi
  echo "--- tools: rclone zip checksum ok"
  unzip -q -o "$ZIP"
  echo "--- tools: rclone ${RCLONE_VERSION} extracted"
  # the container runs as root; /usr/local/bin is writable. No fallback:
  # a binary dropped in the checkout is not on PATH and would only fail later.
  install -m 0755 "rclone-v${RCLONE_VERSION}-linux-amd64/rclone" /usr/local/bin/rclone
  rm -rf "$ZIP" "rclone-v${RCLONE_VERSION}-linux-amd64"
  command -v rclone >/dev/null 2>&1 || { echo "FAIL: rclone not usable after install" >&2; exit 1; }
  echo "--- tools: rclone ${RCLONE_VERSION} installed"
fi

# --- pinned Ruby ---------------------------------------------------------
# One interpreter for all release steps. When PATH does not already resolve
# .ruby-version's interpreter (the hosted image's system ruby is older),
# install the ruby-builder prebuilt. Prebuilts are not relocatable: extract
# to the exact toolcache path they were built for, then put that bin first
# on PATH. Digest is GitHub's own release-API asset digest (computed on
# GitHub's servers; this repo's link cannot pull 41 MB untruncated).
# Verify BEFORE unpacking; fail closed on mismatch.
# RUBY_DIR, the tarball name/URL and this digest (3.4.9), plus bundler
# 4.0.17 below, are ONE pin: a deliberate .ruby-version/BUNDLED WITH bump
# must change all of them together, or the step fails at the interpreter
# gate.
RUBY_DIR="/opt/hostedtoolcache/Ruby/3.4.9/x64"
WANT_RUBY="$(cat .ruby-version)"
HAVE_RUBY="$(ruby -v 2>/dev/null | awk '{print $2}' | sed 's/p[0-9]*$//')" || HAVE_RUBY=""
if [ "$HAVE_RUBY" != "$WANT_RUBY" ] && [ ! -x "$RUBY_DIR/bin/ruby" ]; then
  RTGZ="ruby-3.4.9-ubuntu-24.04-x64.tar.gz"
  RUBY_SHA256="5d6d6e1d9aa3834492de19dc29ae2c872e28989906b9ecf301824cf1c6b2093f"
  curl --fail --silent --show-error --retry 3 --retry-delay 5 --location \
    -o "$RTGZ" \
    "https://github.com/ruby/ruby-builder/releases/download/ruby-3.4.9/${RTGZ}"
  GOT_SHA="$( (command -v sha256sum >/dev/null 2>&1 && sha256sum || shasum -a 256) < "$RTGZ" | awk '{print $1}')"
  if [ "$GOT_SHA" != "$RUBY_SHA256" ]; then
    echo "FAIL: ruby tarball failed the checksum; nothing published" >&2
    rm -f "$RTGZ"; exit 1
  fi
  echo "--- tools: ruby tarball checksum ok"
  # ruby-builder tarballs unpack as x64/bin/ruby for this platform, into
  # exactly the toolcache path they were built for (prebuilts are not
  # relocatable). Known layout; no search.
  mkdir -p "$(dirname "$RUBY_DIR")"
  tar -xzf "$RTGZ" -C "$(dirname "$RUBY_DIR")"
  check_ruby_layout "$RUBY_DIR" "$RTGZ" || { rm -f "$RTGZ"; exit 1; }
  rm -f "$RTGZ"
  echo "--- tools: ruby 3.4.9 extracted"
  "$RUBY_DIR/bin/gem" install bundler -v 4.0.17 --no-document \
    || { echo "FAIL: bundler install failed" >&2; exit 1; }
fi
export PATH="$RUBY_DIR/bin:$PATH"

# Marker for the suites: provisioning ran (and PATH ordering held).
export AURIS_TOOLS_READY=1
