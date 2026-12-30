package io.github.asancart.android.core.profile

import java.util.concurrent.ConcurrentHashMap

/**
 * Device credentials (REQ-DEV-001, REQ-DEV-030) by Profile id, kept apart from the Profile so a
 * Profile can be stored, shown and logged without one (REQ-OPS-003). The app keeps them encrypted
 * with a key in the Android Keystore; nothing here logs or prints a credential.
 *
 * A credential is stored together with what it was issued for: the address of the target and the
 * Device. Asked for another address or Device there is none, whatever happened to the Profile
 * meanwhile, so a credential can't reach a service that didn't issue it (qa-91 S4).
 *
 * No call throws (T4.34): the Keystore can be out of service for a while (its daemon restarting), and
 * a Profile must still be removable then. [ProfileConnections] guards every call all the same.
 */
interface CredentialStore {
    /**
     * The credential of [profileId] that the target at [baseUrl] issued for [deviceId] (null: any Device
     * of it), or why there is none (see [CredentialRead]).
     */
    fun read(profileId: String, baseUrl: String, deviceId: String? = null): CredentialRead

    /** As [read]: the credential, or null when there is none or it can't be read now. */
    fun get(profileId: String, baseUrl: String): String? = (read(profileId, baseUrl) as? CredentialRead.Present)?.value

    /**
     * Stores [credential], which the target at [baseUrl] issued for [deviceId], in place of any other of
     * [profileId]. False when it couldn't be stored (the Keystore out of service).
     */
    fun put(profileId: String, baseUrl: String, deviceId: String, credential: String): Boolean

    /** True when [put] can store a credential now; checked before Pair, so no Device is paired for nothing. */
    fun writable(): Boolean = true

    fun delete(profileId: String)

    /** Deletes every credential whose Profile id is not in [profileIds]. */
    fun retainOnly(profileIds: Set<String>)
}

/** What [CredentialStore.read] found. */
sealed interface CredentialRead {
    /** [toString] leaves the credential out (REQ-OPS-003). */
    class Present(val value: String) : CredentialRead {
        override fun equals(other: Any?): Boolean = other is Present && other.value == value

        override fun hashCode(): Int = value.hashCode()

        override fun toString(): String = "Present(<redacted>)"
    }

    /**
     * None stored for this target and Device, or one that can never be opened again (its Keystore key is
     * gone): the Profile is paired again.
     */
    data object None : CredentialRead

    /** The store can't be read right now (the Keystore out of service): nothing is lost, try again later. */
    data object Unavailable : CredentialRead
}

/** For tests and demos. */
class InMemoryCredentialStore : CredentialStore {
    private class Issued(val baseUrl: String, val deviceId: String, val credential: String)

    private val map = ConcurrentHashMap<String, Issued>()

    override fun read(profileId: String, baseUrl: String, deviceId: String?): CredentialRead =
        map[profileId]?.takeIf { it.baseUrl == baseUrl && (deviceId == null || it.deviceId == deviceId) }?.let { CredentialRead.Present(it.credential) } ?: CredentialRead.None

    override fun put(profileId: String, baseUrl: String, deviceId: String, credential: String): Boolean {
        map[profileId] = Issued(baseUrl, deviceId, credential)
        return true
    }

    /** What is stored for [profileId], whoever issued it. */
    fun stored(profileId: String): String? = map[profileId]?.credential

    override fun delete(profileId: String) {
        map.remove(profileId)
    }

    override fun retainOnly(profileIds: Set<String>) {
        map.keys.retainAll(profileIds)
    }

    override fun toString(): String = "InMemoryCredentialStore(${map.size} credentials)"
}
