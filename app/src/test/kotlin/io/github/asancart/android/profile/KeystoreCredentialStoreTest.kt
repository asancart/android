package io.github.asancart.android.profile

import android.content.Context
import io.github.asancart.android.core.profile.CredentialRead
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.security.GeneralSecurityException
import java.security.ProviderException

/**
 * The store around a cipher. The JVM has no Android Keystore, so a stand-in cipher seals here; the
 * real one runs on a device (androidTest KeystoreCredentialStoreDeviceTest).
 */
@RunWith(RobolectricTestRunner::class)
class KeystoreCredentialStoreTest {
    /** Reverses and tags the bytes: enough to show the stored text is not the credential. */
    private class StandInCipher : SecretCipher {
        var broken = false

        /** Thrown by every call, as the Keystore did with its daemon stopped (qa-43, T4.34). */
        var outage: (() -> Nothing)? = null

        override fun encrypt(plain: ByteArray): ByteArray {
            outage?.invoke()
            return byteArrayOf(42) + plain.reversedArray()
        }

        override fun decrypt(sealed: ByteArray): ByteArray {
            outage?.invoke()
            if (broken || sealed.firstOrNull() != 42.toByte()) throw GeneralSecurityException("can't open")
            return sealed.copyOfRange(1, sealed.size).reversedArray()
        }
    }

    private val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("creds-test", Context.MODE_PRIVATE)
    private val cipher = StandInCipher()
    private val store = KeystoreCredentialStore(prefs, cipher)

    @Test
    fun aCredentialIsStoredSealedPerProfile() {
        store.put("p1", "dvc_secret_one")
        store.put("p2", "dvc_secret_two")
        assertEquals("dvc_secret_one", store.get("p1"))
        assertEquals("dvc_secret_two", KeystoreCredentialStore(prefs, cipher).get("p2"))
        for (v in prefs.all.values) assertFalse(v.toString(), v.toString().contains("dvc_secret"))
        assertNull(store.get("p3"))
    }

    @Test
    fun deleteAndRetainOnly() {
        store.put("p1", "a")
        store.put("p2", "b")
        store.put("p3", "c")
        store.delete("p1")
        store.retainOnly(setOf("p2"))
        assertNull(store.get("p1"))
        assertEquals("b", store.get("p2"))
        assertNull(store.get("p3"))
    }

    @Test
    fun aCredentialThatCannotBeOpenedReadsAsNone() {
        store.put("p1", "a")
        cipher.broken = true
        assertNull(store.get("p1"))
        prefs.edit().putString("credential:p2", "%%% not base64").commit()
        cipher.broken = false
        assertNull(store.get("p2"))
    }

    @Test
    fun itNeverPrintsACredential() {
        store.put("p1", "dvc_secret")
        assertFalse(store.toString().contains("dvc_secret"))
    }

    @Test
    fun aKeystoreOutageIsUnavailableNotLostAndNothingThrows() {
        assertTrue(store.put("p1", "dvc_one"))
        assertTrue(store.writable())
        for (outage in listOf<() -> Nothing>(
            { throw NullPointerException("Attempt to invoke interface method on a null object reference") },
            { throw ProviderException("Keystore operation failed") },
            { throw KeystoreUnavailableException(IllegalStateException("binder died")) },
        )) {
            cipher.outage = outage
            assertEquals(CredentialRead.Unavailable, store.read("p1"))
            assertNull(store.get("p1"))
            assertFalse(store.writable())
            assertFalse(store.put("p2", "dvc_two"))
            assertEquals(CredentialRead.None, store.read("p3"))
        }
        // Deleting needs no Keystore, so a Profile can be removed during the outage.
        store.delete("p2")
        store.retainOnly(setOf("p1"))
        cipher.outage = null
        assertEquals(CredentialRead.Present("dvc_one"), store.read("p1"))
        assertNull(store.get("p2"))
    }

    @Test
    fun aKeyThatIsGoneReadsAsNoneNotUnavailable() {
        store.put("p1", "a")
        cipher.broken = true
        assertEquals(CredentialRead.None, store.read("p1"))
        assertFalse(CredentialRead.Present("dvc_secret").toString().contains("dvc_secret"))
    }
}
