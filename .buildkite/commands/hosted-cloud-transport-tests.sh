#!/bin/bash
# Plain-JUnit tests that never load an android-all jar: no Robolectric seed, no cache,
# exactly as the Actions job it replaced. Seeding here would only add a way for this
# job to fail on a Maven outage that previously left it green.
#
# The --tests filters are the risk here: a filter that matches nothing still exits 0, so
# the step is only green if the JUnit XML shows the tests actually ran.
set -uo pipefail
TESTS_RAN_SENTINEL="$(mktemp)"
trap 'rm -f "$TESTS_RAN_SENTINEL"' EXIT
.buildkite/commands/hosted-gradle.sh :modules:services:repositories:testDebugUnitTest --tests '*CloudTurnRouteTest*' --tests '*WebSocketCloudTurnTransport*'
.buildkite/commands/assert-tests-ran.sh . "the cloud transport tests" /modules/services/repositories --not-before "$TESTS_RAN_SENTINEL"
