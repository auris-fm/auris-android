#!/bin/bash
# BRANCH-ONLY MEASUREMENT (canary queue): builds the derived SDK image tag into THIS host's
# daemon before the containerised steps run. The steps reference the tag by content hash and
# it is never pushed, so a host that has not built it fails every step at `docker run` (859:
# pull access denied, all jobs exit 125 in ~11 s). For main, the hosts' agent hooks build it
# instead, and this step leaves with the rest of the measurement diagnostics.
set -euo pipefail
# The step runs on the HOST as the agent user (no docker plugin: a step cannot run inside the
# image it builds). The agent hook does not export DOCKER_HOST since the cleanup, so point the
# CLI at this host's colima daemon unless the environment already names one.
export DOCKER_HOST="${DOCKER_HOST:-unix:///Users/bklinuxla/.colima/default/docker.sock}"
# The tag is derived, not hard-coded: the same sha256 the pipeline header and the routing
# control compute. A Dockerfile edit changes the tag and this step builds THAT tag.
TAG="auris-android-sdk:$(shasum -a 256 docker/android-sdk.Dockerfile | cut -c1-12)"
echo "image tag: $TAG"
if docker image inspect "$TAG" > /dev/null 2>&1; then
  echo "image exists; skipping the build"
else
  # --pull with BuildKit: the FROM is pinned by digest and multi-arch, and the legacy builder
  # resolves FROM to whatever architecture the local store already holds (779 built an arm64
  # image under an amd64 tag this way). The NDK's prebuilt toolchain is x86_64 only, so the
  # image is amd64 on every host; an arm64 host runs it under emulation.
  DOCKER_BUILDKIT=1 docker build --pull --platform linux/amd64 -f docker/android-sdk.Dockerfile -t "$TAG" .
fi
# Guard: a wrong-architecture image must not reach the test step. The steps' docker runs are
# pinned to linux/amd64 and will try to pull (and fail) rather than reuse an arm64 image.
arch="$(docker image inspect "$TAG" --format '{{.Architecture}}')"
[ "$arch" = "amd64" ] || { echo "IMAGE_NOT_AMD64: built $arch"; exit 1; }
echo "image ready: $TAG ($arch)"
