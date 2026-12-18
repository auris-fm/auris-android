package au.com.shiftyjelly.pocketcasts.account.onboarding

/**
 * The intro flow's steps (onboarding spec, Flow section): launch, what Auris
 * is, microphone & privacy, pick something to listen to, account, into the
 * app. Voice identification (step 4) does not exist yet, so there is no step
 * for it. The order and the skip rules live in the navigation routes
 * (`OnboardingFlowRoutes`), which persist the step through [IntroStepTracker].
 */
enum class IntroStep {
    /** Step 1. Logo only; the model download starts here. */
    Launch,

    /** Step 2. The conversation card under the Ask/Jump/Find tabs. */
    WhatIsAuris,

    /** Step 3. Microphone & privacy, then the system microphone prompt. */
    MicrophonePrivacy,

    /** Step 5. Interests and recommendations, or import. */
    PickSomething,

    /** Step 6. "Sign in to ask": Google, then email; "Not now" signs out. */
    Account,

    /** Step 7. Into the app; reaching it marks the flow done. */
    IntoApp,
}
