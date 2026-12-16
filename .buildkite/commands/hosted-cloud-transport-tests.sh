#!/bin/bash
# Plain-JUnit tests that never load an android-all jar: no Robolectric seed, no cache,
# exactly as the Actions job it replaced. Seeding here would only add a way for this
# job to fail on a Maven outage that previously left it green.
#
# The --tests filters are the risk here: a filter that matches nothing still exits 0, so
# the step is only green if the JUnit XML shows the tests actually ran.
# Same shape as the voice and all-module steps: remember whether the suite failed, run the
# guard either way, and fail the step if either did. A test failure must not be laundered into
# a green step by the guard counting the failure's own XML.
set -uo pipefail
TESTS_RAN_SENTINEL="$(mktemp)"
trap 'rm -f "$TESTS_RAN_SENTINEL"' EXIT
# An earlier run's reports are not evidence for this one; on a warm agent a retry runs nothing.
bash .buildkite/commands/clear-test-results.sh .
suite_rc=0
.buildkite/commands/hosted-gradle.sh :modules:services:repositories:testDebugUnitTest --tests '*CloudTurnRouteTest*' --tests '*WebSocketCloudTurnTransport*' || suite_rc=1
.buildkite/commands/assert-tests-ran.sh . "the cloud transport tests" /modules/services/repositories --not-before "$TESTS_RAN_SENTINEL" || suite_rc=1
exit "$suite_rc"
