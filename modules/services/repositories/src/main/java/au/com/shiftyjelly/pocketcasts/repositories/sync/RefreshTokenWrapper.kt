package au.com.shiftyjelly.pocketcasts.repositories.sync

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.inject.Inject

/**
 * Wraps the account's refresh token with a non-exportable Android Keystore AES-GCM key before it
 * is written into AccountManager's password field, and unwraps it on read.
 *
 * VERSIONED MARKERS:
 * - A wrapped value starts with [PREFIX] and carries `base64(iv):base64(ciphertext)`.
 * - A value without [PREFIX] is a token stored by a build from before this change: read as-is,
 *   and [RefreshTokenWrapper.wrap] re-writes it wrapped on first read (nobody is signed out).
 *
 * Failures never crash and never fall back to plaintext: a missing key or a value that cannot
 * be unwrapped raises [UnwrapFailure] so the caller can clear the account and ask to sign in.
 */
class RefreshTokenWrapper(
    /** Creates/loads the AES-GCM key on first use. */
    private val keyProvider: () -> SecretKey,
) {
    @Inject
    constructor() : this(KeystoreKey())

    class UnwrapFailure(cause: Throwable? = null) : Exception("Refresh token could not be unwrapped", cause)

    /** True when [stored] is a value written by [wrap] (as opposed to a pre-change plaintext token). */
    fun isWrapped(stored: String): Boolean = stored.startsWith(PREFIX)

    /** True for a value stored by a build before wrapping existed: non-empty and not wrapped. */
    fun isLegacyPlaintext(stored: String): Boolean = stored.isNotEmpty() && !isWrapped(stored)

    fun wrap(token: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, keyProvider())
        val iv = cipher.iv
        val sealed = cipher.doFinal(token.toByteArray(Charsets.UTF_8))
        return PREFIX + Base64.encodeToString(iv, Base64.NO_WRAP) + ":" + Base64.encodeToString(sealed, Base64.NO_WRAP)
    }

    fun unwrap(stored: String): String {
        val parts = stored.removePrefix(PREFIX).split(":")
        if (parts.size != 2) throw UnwrapFailure()
        return try {
            val iv = Base64.decode(parts[0], Base64.NO_WRAP)
            val sealed = Base64.decode(parts[1], Base64.NO_WRAP)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, keyProvider(), GCMParameterSpec(GCM_TAG_BITS, iv))
            String(cipher.doFinal(sealed), Charsets.UTF_8)
        } catch (e: Exception) {
            throw UnwrapFailure(e)
        }
    }

    private class KeystoreKey : () -> SecretKey {
        override fun invoke(): SecretKey {
            val keyStore = KeyStore.getInstance(KEYSTORE).apply { load(null) }
            (keyStore.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
            val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
            generator.init(
                KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(KEY_BITS)
                    .build(),
            )
            return generator.generateKey()
        }
    }

    companion object {
        const val PREFIX = "keystore:v1:"
        private const val KEYSTORE = "AndroidKeyStore"
        private const val ALIAS = "auris_refresh_token_wrap"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_TAG_BITS = 128
        private const val KEY_BITS = 256
    }
}
