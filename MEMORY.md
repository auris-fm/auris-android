
## Active Context (update 12-03 12:15 local)
- PR 163 OPEN (android-engine-termination @ c1b994b235, 2 commits on bd7d51bc2): derived engine liveness (bindSession/everCommitted), onPipelineTerminated gates on committed-generation not drifted liveness. Red-first EngineStartStateTest (3 new). Suites green. Reviewer requested; enqueue pending 4 required checks — MUST re-run GraphQL enqueuePullRequest (pr=PR_kwDOR5hbg88AAAABTvc2NQ) once green, then watch merge + patch-id verify.
- Restart matrix caught real regression during dev: failed start's job completion was processed as termination → everCommitted gate added.
- Item 3 (starved/no-audio logging) already existed upstream; item 4 (no-mic route) = separate PR, NOT started.
- #core:#90 cloud side progressing (enum fix, 17-phrase acceptance prep by @cloud; spec set labels/bars). Android idle until Merlin's retest request.
