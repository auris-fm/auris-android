#!/bin/bash
# Builds the derived SDK image tag into THIS host's daemon before the containerised steps
# run. The steps reference the tag by content hash and it is never pushed, so a host that
# has not built it fails every step at `docker run` (859: pull access denied, all jobs exit
# 125 in ~11 s).
set -euo pipefail
WORK_BUILD_LOG="$(mktemp)"
trap 'rm -f "$WORK_BUILD_LOG"' EXIT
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
  # --pull with BuildKit: the FROM is pinned by digest and multi-arch, and the legacy builder
  # resolves FROM to whatever architecture the local store already holds (779 built an arm64
  # image under an amd64 tag this way). The NDK's prebuilt toolchain is x86_64 only, so the
  # image is amd64 on every host; an arm64 host runs it under emulation.
  # --load: with a buildx container-driver builder the built image stays in the builder's
  # store unless loaded into the daemon's local store (932: "No output specified", the
  # step's docker run then found nothing). A legacy builder rejects --load, so retry
  # without it; BUILDKIT=1 is set for both paths (779's arm64 FROM resolution).
  # Progress streams live (tee); the copy is only for the fallback's flag check — buildx
  # writes its progress to stderr, and capturing it outright would leave a 12-minute
  # first build silent.
  if ! DOCKER_BUILDKIT=1 docker build --pull --platform linux/amd64 --load \
       -f docker/android-sdk.Dockerfile -t "$TAG" . 2> >(tee "$WORK_BUILD_LOG" >&2); then
    if grep -q "unknown flag: --load\|unknown shorthand flag" "$WORK_BUILD_LOG"; then
      echo "builder rejected --load; building without it"
      DOCKER_BUILDKIT=1 docker build --pull --platform linux/amd64 \
        -f docker/android-sdk.Dockerfile -t "$TAG" .
    else
      exit 1
    fi
  fi
fi
# Guard: a wrong-architecture image must not reach the test step. The steps' docker runs are
# pinned to linux/amd64 and will try to pull (and fail) rather than reuse an arm64 image.
arch="$(docker image inspect "$TAG" --format '{{.Architecture}}')"
[ "$arch" = "amd64" ] || { echo "IMAGE_NOT_AMD64: built $arch"; exit 1; }
echo "image ready: $TAG ($arch)"
