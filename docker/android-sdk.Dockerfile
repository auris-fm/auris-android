# The PR-test pipeline's image: the digest-pinned cirruslabs base plus the SDK parts the
# build installs on demand (as a non-root user it cannot write into the base image's
# root-owned /opt/android-sdk-linux, so ndk;27 and platforms;android-37 must already be
# present).
#
# Built on every host that runs the pipeline and never pushed. The pipeline names it by a
# tag derived from this file's content: auris-android-sdk:<first 12 hex of sha256(this file)>.
# Its FROM is pinned by digest, so the same file means the same image on every host; edit
# this file and the tag changes with it — rebuild and tag with the new value:
#
#   TAG="auris-android-sdk:$(sha256sum docker/android-sdk.Dockerfile | cut -c1-12)"   # macOS: shasum -a 256
#   DOCKER_BUILDKIT=1 docker build --platform linux/amd64 -f docker/android-sdk.Dockerfile -t "$TAG" .
#
# `merge-queue-routing.test.sh` recomputes the tag and fails the step if the pipeline's
# image does not match this file, so a change here can never leave the steps pointing at
# an image they did not build.
FROM ghcr.io/cirruslabs/android-sdk:36@sha256:f9b3ea9ed2b5fc9522adae82c7b4622ab7aa54207ef532c8e615a347dca08f31

RUN yes | sdkmanager "ndk;27.0.12077973" "platforms;android-37.0" \
    && chmod -R a+rX /opt/android-sdk-linux
