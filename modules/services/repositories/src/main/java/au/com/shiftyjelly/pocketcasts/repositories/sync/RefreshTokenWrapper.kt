package au.com.shiftyjelly.pocketcasts.repositories.sync

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import java.security.UnrecoverableKeyException
import javax.crypto.AEADBadTagException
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
 * - A value without [PREFIX] is a token stored by a build from before this change: the caller
 *   reads it as-is and rewrites it wrapped on first read (nobody is signed out).
 *
 * FAILURES are of two kinds, on both [wrap] and [unwrap], and the caller treats them differently:
 * - [PermanentFailure] — the value cannot ever be protected or read with this key: a bad GCM tag
 *   ([AEADBadTagException]), a key permanently invalidated, or a malformed value. On a read the
 *   caller returns null and lets the existing expired-token path sign the user out; on a write it
 *   refuses to store anything.
 * - anything else (a busy Keystore, a transient provider error) — [TransientFailure]. A read
 *   returns null for this read only and touches nothing, so the next read retries; a write is
 *   retried and, if it still fails, surfaces as itself so the caller can tell it apart from a
 *   permanent failure.
 */
class RefreshTokenWrapper(
    /** Creates/loads the AES-GCM key on first use. */
    private val keyProvider: () -> SecretKey,
) {
    @Inject
    constructor() : this(KeystoreKey())

    /** A failure that will not go away on retry: the token cannot be protected or read. */
    class PermanentFailure(cause: Throwable? = null) : Exception("Refresh token can no longer be wrapped or unwrapped", cause)

    /**
     * A failure that may pass on the next attempt (Keystore busy, provider error). Unchecked so
     * [au.com.shiftyjelly.pocketcasts.repositories.sync.SyncAccountManager.getRefreshToken] can
     * rethrow it: it must never look like a missing token, which is the sign-out path.
     */
    class TransientFailure(cause: Throwable? = null) : RuntimeException("Refresh token could not be wrapped or unwrapped now", cause)

    /** True when [stored] is a value written by [wrap] (as opposed to a pre-change plaintext token). */
    fun isWrapped(stored: String): Boolean = stored.startsWith(PREFIX)

    /** True for a value stored by a build before wrapping existed: non-empty and not wrapped. */
    fun isLegacyPlaintext(stored: String): Boolean = stored.isNotEmpty() && !isWrapped(stored)

    fun wrap(token: String): String {
        val cipher = try {
            Cipher.getInstance(TRANSFORMATION)
        } catch (e: Exception) {
            throw TransientFailure(e)
        }
        val key = try {
            keyProvider()
        } catch (e: Exception) {
            throw if (isPermanentKeyFailure(e)) PermanentFailure(e) else TransientFailure(e)
        }
        try {
            cipher.init(Cipher.ENCRYPT_MODE, key)
            val iv = cipher.iv
            val sealed = cipher.doFinal(token.toByteArray(Charsets.UTF_8))
            return PREFIX + Base64.encodeToString(iv, Base64.NO_WRAP) + ":" + Base64.encodeToString(sealed, Base64.NO_WRAP)
        } catch (e: KeyPermanentlyInvalidatedException) {
            throw PermanentFailure(e)
        } catch (e: Exception) {
            throw TransientFailure(e)
        }
    }

    fun unwrap(stored: String): String {
        val parts = stored.removePrefix(PREFIX).split(":")
        if (parts.size != 2) throw PermanentFailure()
        val iv: ByteArray
        val sealed: ByteArray
        try {
            iv = Base64.decode(parts[0], Base64.NO_WRAP)
            sealed = Base64.decode(parts[1], Base64.NO_WRAP)
        } catch (e: IllegalArgumentException) {
            throw PermanentFailure(e)
        }
        val cipher = try {
            Cipher.getInstance(TRANSFORMATION)
        } catch (e: Exception) {
            throw TransientFailure(e)
        }
        val key = try {
            keyProvider()
        } catch (e: Exception) {
            throw if (isPermanentKeyFailure(e)) PermanentFailure(e) else TransientFailure(e)
        }
        try {
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
            return String(cipher.doFinal(sealed), Charsets.UTF_8)
        } catch (e: AEADBadTagException) {
            // The ciphertext was sealed with a different key, or it was tampered with: this can
            // never succeed again.
            throw PermanentFailure(e)
        } catch (e: KeyPermanentlyInvalidatedException) {
            throw PermanentFailure(e)
        } catch (e: Exception) {
            throw TransientFailure(e)
        }
    }

    private fun isPermanentKeyFailure(e: Throwable): Boolean = e is UnrecoverableKeyException || e is KeyPermanentlyInvalidatedException

    /**
     * Gets the Keystore key once, under a lock, and keeps it in memory: two threads finding no key
     * and each generating one would replace the alias, and the token wrapped with the first key
     * would stop decrypting.
     */
    internal class KeystoreKey(
        private val loadOrCreate: () -> SecretKey = ::loadOrCreateKeystoreKey,
    ) : () -> SecretKey {
        @Volatile
        private var cached: SecretKey? = null

        override fun invoke(): SecretKey {
            cached?.let { return it }
            synchronized(this) {
                cached?.let { return it }
                val key = loadOrCreate()
                cached = key
                return key
            }
        }

        companion object {
            private fun loadOrCreateKeystoreKey(): SecretKey {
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
