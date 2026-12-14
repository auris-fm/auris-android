package au.com.shiftyjelly.pocketcasts.account.onboarding

/**
 * The intro flow's steps (onboarding spec, Flow section): launch, what Auris
 * is, microphone & privacy, pick something to listen to, account, into the
 * app. Voice identification (step 4) does not exist yet, so there is no step
 * for it. The order and the skip rules live in [IntroFlow]; the screens own
 * nothing about ordering.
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

/**
 * The intro flow's step order and skip rules. One source of truth for which
 * step follows which; the onboarding UI navigates only through [IntroFlow.next].
 */
object IntroFlow {

    /**
     * The step the flow opens on: the persisted step when the user left the
     * app mid-flow (the flow resumes where it stopped), otherwise step 1.
     */
    fun startStep(resumedStep: IntroStep?, voiceSupported: Boolean): IntroStep =
        resumedStep ?: IntroStep.Launch

    /**
     * The step after [step], or `null` when the flow is done. On a phone
     * whose language has no voice support, step 3 is skipped — voice is of
     * no use without a recognition model.
     */
    fun next(step: IntroStep, voiceSupported: Boolean): IntroStep? = when (step) {
        IntroStep.Launch -> IntroStep.WhatIsAuris
        IntroStep.WhatIsAuris ->
            if (voiceSupported) IntroStep.MicrophonePrivacy else IntroStep.PickSomething
        IntroStep.MicrophonePrivacy -> IntroStep.PickSomething
        IntroStep.PickSomething -> IntroStep.Account
        IntroStep.Account -> IntroStep.IntoApp
        IntroStep.IntoApp -> null
    }

    /** True once the user has reached step 7; reaching it marks the flow done. */
    fun isDone(step: IntroStep): Boolean = step == IntroStep.IntoApp
}
