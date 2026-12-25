#!/bin/bash
# Builds the derived SDK image tag into THIS host's daemon before the containerised steps
# run. The steps reference the tag by content hash and it is never pushed, so a host that
# has not built it fails every step at `docker run` (859: pull access denied, all jobs exit
# 125 in ~11 s).
set -euo pipefail
# Runs on the HOST as the agent user, from the repo hook .buildkite/hooks/pre-command (a
# container cannot build the image it runs in, and a host must build its own copy of an
# image that is never pushed). The hook gates this on the hosted pipeline's slug; this
# script is agnostic to who calls it.
# DOCKER_HOST must come from the host's agent environment hook (it names the docker daemon
# this host's jobs run against). No default: guessing a socket would point one host's build
# at another host's daemon.
# The tag is derived, not hard-coded: the same sha256 the pipeline header and the routing
# control compute. A Dockerfile edit changes the tag and this step builds THAT tag.
# sha256sum first (Linux hosts); shasum -a 256 as the macOS fallback (perl Digest::SHA).
TAG="auris-android-sdk:$({ command -v sha256sum >/dev/null && sha256sum || shasum -a 256; } < docker/android-sdk.Dockerfile | cut -c1-12)"
echo "image tag: $TAG"
if docker image inspect "$TAG" > /dev/null 2>&1; then
  echo "image exists; skipping the build"
else
  # --pull --load, with BUILDKIT=1 for both builder shapes:
  # - BUILDKIT=1: the legacy builder resolves the digest-pinned, multi-arch FROM to whatever
  #   architecture the local store already holds (779 built an arm64 image under an amd64 tag
  #   that way). The NDK's prebuilt toolchain is x86_64 only, so the image is amd64 on every
  #   host; an arm64 host runs it under emulation.
  # - --load: a buildx container-driver builder keeps the built image in its own store unless
  #   it is loaded into the daemon's local one (932: "No output specified", the step's docker
  #   run then found nothing). A legacy builder rejects --load as an unknown flag, so support
  #   is checked up front and the flag omitted there.
  # grep -q can exit before the producer finishes, and under pipefail the pipe's
  # failure would be read as "no --load". Capture first, then match.
  LOAD_FLAG=""
  if [ "$(docker build --help 2>/dev/null | grep -c -- --load || true)" -gt 0 ]; then
    LOAD_FLAG="--load"
  else
    echo "builder has no --load; building without it"
  fi
  DOCKER_BUILDKIT=1 docker build --pull --platform linux/amd64 $LOAD_FLAG \
    -f docker/android-sdk.Dockerfile -t "$TAG" .
fi
# Guard: a wrong-architecture image must not reach the test step. The steps' docker runs are
# pinned to linux/amd64 and will try to pull (and fail) rather than reuse an arm64 image.
arch="$(docker image inspect "$TAG" --format '{{.Architecture}}')"
[ "$arch" = "amd64" ] || { echo "IMAGE_NOT_AMD64: built $arch"; exit 1; }
echo "image ready: $TAG ($arch)"
