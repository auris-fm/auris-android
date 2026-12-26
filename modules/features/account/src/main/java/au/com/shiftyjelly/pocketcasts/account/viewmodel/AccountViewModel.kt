package au.com.shiftyjelly.pocketcasts.account.viewmodel

import android.util.Patterns
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers

abstract class AccountViewModel :
    ViewModel(),
    CoroutineScope {

    // `value =`, not `postValue`: these are read synchronously by the actions that use them, and a
    // posted initial value is not there yet on the thread that reads it.
    val email = MutableLiveData<String>().apply { value = "" }
    val password = MutableLiveData<String>().apply { value = "" }

    /** The emailed sign-in code. Unused by the password screens. */
    val code = MutableLiveData<String>().apply { value = "" }

    val confirmationMessages = MutableLiveData<Pair<String, String>>().apply { postValue(Pair("", "")) }

    override val coroutineContext: CoroutineContext
        get() = Dispatchers.Default

    companion object {
        fun isEmailValid(value: String?): Boolean {
            return value != null && Patterns.EMAIL_ADDRESS.matcher(value).matches()
        }

        fun isPasswordValid(value: String?): Boolean {
            return value != null && value.length >= 6
        }
    }
}
