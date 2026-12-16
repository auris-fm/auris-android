# The PR-test pipeline's image: the pinned cirruslabs base plus the SDK parts the
# build installs on demand (BK 537: as a non-root user it cannot write into the
# base image's root-owned /opt/android-sdk-linux, so ndk;27 and platforms;android-37
# must already be present). Built on la-ci and tagged locally
# auris-android-sdk:37-ndk27 — the pipeline steps use that tag, never the base.
FROM ghcr.io/cirruslabs/android-sdk:36@sha256:f9b3ea9ed2b5fc9522adae82c7b4622ab7aa54207ef532c8e615a347dca08f31

RUN yes | sdkmanager "ndk;27.0.12077973" "platforms;android-37.0" \
    && chmod -R a+rX /opt/android-sdk-linux
