@file:Suppress("UNUSED_EXPRESSION")

package au.com.shiftyjelly.pocketcasts.voicecontrol

import android.content.Context
import android.content.Intent
import au.com.shiftyjelly.pocketcasts.account.AccountActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.MockedConstruction
import org.mockito.Mockito
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.stub
import org.mockito.kotlin.whenever

/**
 * Onboarding-spec fix (E review finding 3): asking twice while signed out must not stack a
 * second sign-in screen over the first. The prompt's intent carries CLEAR_TOP | SINGLE_TOP, so
 * a second launch while the account flow is open replaces it in place instead of opening a new
 * one on top.
 *
 * The app module's JVM unit tests run against the framework stub jar, where real Intent methods
 * throw, so the intent is built inside a mockito construction mock: flags are accumulated by
 * the mock's addFlags and the constructor's target class argument is recorded as the component.
 */
class VoiceSignInPromptImplTest {

    @Test
    fun `the sign-in intent never stacks a second screen over the first`() {
        val started = mutableListOf<Intent>()
        val context = mock<Context> {
            on { startActivity(any()) }.doAnswer { started.add(it.getArgument(0)); Unit }
        }

        Mockito.mockConstruction(
            Intent::class.java,
            MockedConstruction.MockInitializer<Intent> { mock, cc ->
                val flags = intArrayOf(0)
                whenever(mock.flags).thenAnswer { flags[0] }
                whenever(mock.addFlags(anyInt())).thenAnswer { inv ->
                    flags[0] = flags[0] or inv.getArgument<Int>(0)
                    mock
                }
                cc.arguments().filterIsInstance<Class<*>>().firstOrNull()?.let { arg ->
                    val component = mock<android.content.ComponentName> {
                        on { className }.thenReturn(arg.name)
                    }
                    whenever(mock.component).thenReturn(component)
                    Unit
                }
                Unit
            },
        ).use { mc ->
            val impl = VoiceSignInPromptImpl(context)
            impl.promptSignIn()
            impl.promptSignIn()

            assertEquals("two asks, two launches (the second reuses, never stacks)", 2, started.size)
            assertEquals("each ask built one sign-in intent", 2, mc.constructed().size)
            for (intent in started) {
                assertTrue("must launch standalone", intent.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
                assertTrue("must not stack: CLEAR_TOP", intent.flags and Intent.FLAG_ACTIVITY_CLEAR_TOP != 0)
                assertTrue("must not stack: SINGLE_TOP", intent.flags and Intent.FLAG_ACTIVITY_SINGLE_TOP != 0)
                assertEquals(
                    "target is the account flow",
                    AccountActivity::class.java.name,
                    intent.component?.className,
                )
            }
        }
    }
}
