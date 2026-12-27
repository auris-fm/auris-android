package au.com.shiftyjelly.pocketcasts.servers.sync

import com.automattic.eventhorizon.LoginIdentityType
import com.squareup.moshi.FromJson
import com.squareup.moshi.ToJson

sealed class LoginIdentity(
    val key: String,
    val analyticsValue: LoginIdentityType,
) {
    object PocketCasts : LoginIdentity(
        key = "PocketCasts",
        analyticsValue = LoginIdentityType.Password,
    )

    object Google : LoginIdentity(
        key = "Google",
        analyticsValue = LoginIdentityType.Google,
    )

    object QrCode : LoginIdentity(
        key = "QrCode",
        analyticsValue = LoginIdentityType.QrCode,
    )

    /**
     * An emailed sign-in code. Not the same thing as [PocketCasts], which is a password: reporting
     * one as the other would put a password sign-in in the analytics that never happened.
     *
     * The analytics schema this build compiles against has no code identity, so it maps to
     * [LoginIdentityType.Unknown] rather than borrowing another value's meaning.
     */
    object EmailCode : LoginIdentity(
        key = "EmailCode",
        analyticsValue = LoginIdentityType.Unknown,
    )

    companion object {
        fun valueOf(value: String?): LoginIdentity? {
            return when (value) {
                PocketCasts.key -> PocketCasts
                Google.key -> Google
                QrCode.key -> QrCode
                EmailCode.key -> EmailCode
                else -> null
            }
        }
    }

    object Adapter {
        @ToJson
        fun toJson(loginIdentity: LoginIdentity): String = loginIdentity.key

        @FromJson
        fun fromJson(value: String): LoginIdentity? = valueOf(value)
    }
}
