#!/bin/bash
# Definitions only, no side effects: sourced by auris-hosted-tools.sh
# (which then does the installs) and directly by the controls, so a
# control never runs install logic or exports markers into its shell.

# Layout check: the pinned ruby-builder tarball must unpack x64/bin/ruby
# at the toolcache path. Returns 1, naming the path and listing the
# tarball's layout; removal of the tarball is the caller's job.
check_ruby_layout() {
  if [ ! -x "$1/bin/ruby" ]; then
    echo "FAIL: no ruby at $1/bin/ruby after unpack; tarball layout:" >&2
    tar -tzf "$2" 2>/dev/null | head >&2 || true
    return 1
  fi
}
