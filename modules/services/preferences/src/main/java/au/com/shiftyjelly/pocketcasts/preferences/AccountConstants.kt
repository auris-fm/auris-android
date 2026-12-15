package au.com.shiftyjelly.pocketcasts.preferences

import com.squareup.moshi.JsonAdapter
import com.squareup.moshi.JsonReader
import com.squareup.moshi.JsonWriter

object AccountConstants {
    val ACCOUNT_TYPE = (if (BuildConfig.DEBUG) "fm.auris.debug" else "fm.auris") + ".pocketcasts"
    const val TOKEN_TYPE = "sync"
    const val UUID = "uuid"
    const val SIGN_IN_TYPE_KEY = "sign_in"
    const val LOGIN_IDENTITY = "login_identity"

    /**
     * Marks an account whose session was issued by the Auris account service.
     *
     * The account type cannot tell the two apart — Pocket Casts and Auris accounts share it — so the
     * distinction has to be written on the account when it is created. Without it there is no way to
     * remove a Pocket Casts session without also removing a live Auris one, and the app would sign
     * every user out on every launch.
     */
    const val AURIS_SESSION_KEY = "auris_session"

    // Legacy key value
    const val ANON_ID_KEY = "nosara_tracks_anon_id"

    sealed class SignInType(val value: String) {
        object Password : SignInType("Password")
        object Tokens : SignInType("Tokens")

        override fun toString() = value

        companion object {
            fun fromString(value: String?): SignInType {
                return if (value != null && value == Tokens.value) Tokens else Password
            }
        }
    }
}

data class AccessToken(val value: String) {
    object Adapter : JsonAdapter<AccessToken>() {
        override fun fromJson(reader: JsonReader) = AccessToken(reader.nextString())

        override fun toJson(writer: JsonWriter, accessToken: AccessToken?) {
            writer.value(accessToken?.value)
        }
    }
}

data class RefreshToken(val value: String) {
    object Adapter : JsonAdapter<RefreshToken>() {
        override fun fromJson(reader: JsonReader) = RefreshToken(reader.nextString())

        override fun toJson(writer: JsonWriter, refreshToken: RefreshToken?) {
            writer.value(refreshToken?.value)
        }
    }
}
