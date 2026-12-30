package io.github.asancart.android.profile

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import io.github.asancart.android.core.profile.CredentialRead
import io.github.asancart.android.core.profile.CredentialStore
import java.security.GeneralSecurityException
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Device credentials (REQ-DEV-030) encrypted with AES-GCM under a key that never leaves the Android
 * Keystore (no Google services, REQ-APP-041), stored per Profile id in app-private preferences,
 * which backups never copy (`data_extraction_rules.xml`). A credential that can't be decrypted (the
 * key is gone) reads as [CredentialRead.None]: `ProfileConnections` then treats the Profile as
 * credential lost, not as revoked, and it is paired again (T4.3 QA, qa-40 (d)). The address and the
 * Device it was issued for are sealed in with it (qa-91 S4). Written with
 * `commit()`, so a pairing is on disk before the app says it worked; ACRA's crash sender reads it
 * from its own process (REQ-OPS-013).
 *
 * Nothing here throws (T4.34): with the Keystore out of service (its daemon restarting; seen as a
 * NullPointerException from its binder on API 24 and 34) a read is [CredentialRead.Unavailable], a
 * write is false, and deleting works all the same, as it only touches the preferences.
 */
// commit(), not apply(): see above.
@SuppressLint("ApplySharedPref")
class KeystoreCredentialStore(private val prefs: SharedPreferences, private val cipher: SecretCipher) : CredentialStore {
    override fun read(profileId: String, baseUrl: String, deviceId: String?): CredentialRead {
        val sealed = try {
            prefs.getString(KEY_PREFIX + profileId, null)
        } catch (e: Exception) {
            return CredentialRead.Unavailable
        } ?: return CredentialRead.None
        return try {
            // Address, credential, Device id: neither an address nor a credential has a line break in it.
            val issued = cipher.decrypt(Base64.decode(sealed, Base64.NO_WRAP)).toString(Charsets.UTF_8).split('\n', limit = 3)
            if (issued.size == 3 && issued[0] == baseUrl && (deviceId == null || issued[2] == deviceId)) CredentialRead.Present(issued[1]) else CredentialRead.None
        } catch (e: GeneralSecurityException) {
            CredentialRead.None
        } catch (e: IllegalArgumentException) {
            CredentialRead.None
        } catch (e: Exception) {
            CredentialRead.Unavailable
        }
    }

    override fun put(profileId: String, baseUrl: String, deviceId: String, credential: String): Boolean = try {
        val sealed = Base64.encodeToString(cipher.encrypt("$baseUrl\n$credential\n$deviceId".toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)
        prefs.edit().putString(KEY_PREFIX + profileId, sealed).commit()
    } catch (e: Exception) {
        false
    }

    /** Seals a byte with the Keystore key (making the key if there is none yet): the Keystore works now. */
    override fun writable(): Boolean = try {
        cipher.encrypt(ByteArray(1))
        true
    } catch (e: Exception) {
        false
    }

    override fun delete(profileId: String) {
        runCatching { prefs.edit().remove(KEY_PREFIX + profileId).commit() }
    }

    override fun retainOnly(profileIds: Set<String>) {
        runCatching {
            val stale = prefs.all.keys.filter { it.startsWith(KEY_PREFIX) && it.removePrefix(KEY_PREFIX) !in profileIds }
            if (stale.isEmpty()) return
            val e = prefs.edit()
            stale.forEach(e::remove)
            e.commit()
        }
    }

    override fun toString(): String = "KeystoreCredentialStore"

    companion object {
        private const val KEY_PREFIX = "credential:"

        fun of(context: Context) = KeystoreCredentialStore(
            context.getSharedPreferences("device_credentials", Context.MODE_PRIVATE),
            AndroidKeystoreCipher(),
        )
    }
}

/** Seals and opens small secrets. */
interface SecretCipher {
    /** Throws when the key store can't be used. */
    fun encrypt(plain: ByteArray): ByteArray

    /**
     * Throws [GeneralSecurityException] when [sealed] can never be opened (no key, or not sealed with
     * it), and anything else, [KeystoreUnavailableException] included, when the key store can't be used
     * right now.
     */
    fun decrypt(sealed: ByteArray): ByteArray
}

/** The Android Keystore can't be reached or used right now; the key may well still be there (T4.34). */
class KeystoreUnavailableException(cause: Throwable) : RuntimeException("Android Keystore out of service", cause)

/**
 * AES-256-GCM with a key generated in, and kept by, the Android Keystore. Output: IV length (1 byte),
 * IV, ciphertext with its 128-bit tag. [keyStore] opens the Android Keystore; tests replace it (T4.37).
 */
class AndroidKeystoreCipher(
    private val alias: String = "asancart-device-credentials",
    private val keyStore: () -> KeyStore = { KeyStore.getInstance(KEYSTORE).apply { load(null) } },
) : SecretCipher {
    override fun encrypt(plain: ByteArray): ByteArray {
        val c = Cipher.getInstance(TRANSFORMATION)
        c.init(Cipher.ENCRYPT_MODE, existingKey() ?: newKey())
        val iv = c.iv
        return byteArrayOf(iv.size.toByte()) + iv + c.doFinal(plain)
    }

    override fun decrypt(sealed: ByteArray): ByteArray {
        // Looking the key up talks to the Keystore daemon: a failure there is not a lost key.
        val key = try {
            existingKey()
        } catch (e: Exception) {
            throw KeystoreUnavailableException(e)
        } ?: throw GeneralSecurityException("no key")
        if (sealed.isEmpty()) throw GeneralSecurityException("empty")
        val ivLength = sealed[0].toInt()
        if (ivLength <= 0 || sealed.size < 1 + ivLength + TAG_BITS / 8) throw GeneralSecurityException("too short")
        val c = Cipher.getInstance(TRANSFORMATION)
        c.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, sealed, 1, ivLength))
        return c.doFinal(sealed, 1 + ivLength, sealed.size - 1 - ivLength)
    }

    private fun existingKey(): SecretKey? =
        (keyStore().getEntry(alias, null) as? KeyStore.SecretKeyEntry)?.secretKey

    private fun newKey(): SecretKey = synchronized(LOCK) {
        existingKey() ?: KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE).run {
            init(
                KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build(),
            )
            generateKey()
        }
    }

    private companion object {
        const val KEYSTORE = "AndroidKeyStore"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val TAG_BITS = 128
        val LOCK = Any()
    }
}
