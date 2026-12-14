package au.com.shiftyjelly.pocketcasts.account.onboarding

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The intro flow's step order and skip rules (onboarding spec, Flow section).
 * Steps 1(Launch) → 2(WhatIsAuris) → 3(MicrophonePrivacy) → 5(PickSomething)
 * → 6(Account) → 7(IntoApp); step 4 (voice identification) does not exist yet.
 * A phone whose language has no voice support never sees step 3. A persisted
 * step wins over a fresh start (leaving mid-flow resumes at the same step).
 */
class IntroFlowTest {

    @Test
    fun `fresh start lands on launch`() {
        assertEquals(IntroStep.Launch, IntroFlow.startStep(resumedStep = null, voiceSupported = true))
        assertEquals(IntroStep.Launch, IntroFlow.startStep(resumedStep = null, voiceSupported = false))
    }

    @Test
    fun `resume mid-flow - the persisted step wins`() {
        for (step in IntroStep.entries) {
            assertEquals(step, IntroFlow.startStep(resumedStep = step, voiceSupported = true))
            assertEquals(step, IntroFlow.startStep(resumedStep = step, voiceSupported = false))
        }
    }

    @Test
    fun `supported language - every step in order`() {
        assertEquals(IntroStep.WhatIsAuris, IntroFlow.next(IntroStep.Launch, voiceSupported = true))
        assertEquals(IntroStep.MicrophonePrivacy, IntroFlow.next(IntroStep.WhatIsAuris, voiceSupported = true))
        assertEquals(IntroStep.PickSomething, IntroFlow.next(IntroStep.MicrophonePrivacy, voiceSupported = true))
        assertEquals(IntroStep.Account, IntroFlow.next(IntroStep.PickSomething, voiceSupported = true))
        assertEquals(IntroStep.IntoApp, IntroFlow.next(IntroStep.Account, voiceSupported = true))
    }

    @Test
    fun `unsupported language - step 3 is skipped`() {
        assertEquals(IntroStep.PickSomething, IntroFlow.next(IntroStep.WhatIsAuris, voiceSupported = false))
        // The rest of the flow is the same.
        assertEquals(IntroStep.Account, IntroFlow.next(IntroStep.PickSomething, voiceSupported = false))
        assertEquals(IntroStep.IntoApp, IntroFlow.next(IntroStep.Account, voiceSupported = false))
    }

    @Test
    fun `reaching step 7 - the flow is done`() {
        assertNull(IntroFlow.next(IntroStep.IntoApp, voiceSupported = true))
        assertNull(IntroFlow.next(IntroStep.IntoApp, voiceSupported = false))
        assertEquals(true, IntroFlow.isDone(IntroStep.IntoApp))
        assertEquals(false, IntroFlow.isDone(IntroStep.PickSomething))
    }
}
