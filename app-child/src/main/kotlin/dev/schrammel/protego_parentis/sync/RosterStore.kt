package dev.schrammel.protego_parentis.sync

import android.content.Context
import androidx.core.content.edit
import dev.schrammel.protego_parentis.decodeJsonObjects
import dev.schrammel.protego_parentis.sync.core.DeviceId
import dev.schrammel.protego_parentis.sync.core.KnownDevice
import dev.schrammel.protego_parentis.sync.core.PendingDevice
import dev.schrammel.protego_parentis.sync.core.SyncRole
import dev.schrammel.protego_parentis.sync.core.Vouch
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import dev.schrammel.protego_parentis.sync.core.Enrolment

/**
 * Which devices this phone trusts, and which have asked to be trusted.
 *
 * The roster is what turns a shared passphrase into a set of identifiable family
 * members. Enrolment is deliberately manual: a device announces itself, it appears
 * here as pending with its fingerprint, and a person compares that fingerprint
 * against the one shown on the device itself before approving.
 *
 * Trust-on-first-use would be easier and would give most of the protection away,
 * because the attacker this defends against is inside the house and can wait for
 * the right moment to announce.
 */
class RosterStore(context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE)

    val devices: List<KnownDevice>
        get() = decodeKnown(prefs.getString(KEY_KNOWN, null))

    val pending: List<PendingDevice>
        get() = decodePending(prefs.getString(KEY_PENDING, null))

    fun parents(): List<KnownDevice> = devices.filter { it.role == SyncRole.PARENT }

    fun child(): KnownDevice? = devices.firstOrNull { it.role == SyncRole.CHILD }

    /** Every managed phone this family has. #43: more than one is when a picker appears. */
    fun children(): List<KnownDevice> = devices.filter { it.role == SyncRole.CHILD }

    /**
     * Records a device that signed correctly but nobody has vouched for.
     *
     * Capped, because the pending list is the one thing on this screen an outsider
     * can influence: anyone who learns the topic *and* the passphrase could
     * otherwise fill it with invented devices until the real one is impossible to
     * find. Newest wins, so a genuine device announcing now is always visible.
     */
    /**
     * Returns true only when this device was not already waiting.
     *
     * A stranger announces itself about once a minute for as long as it is trying
     * to join, so every poll passes the same device through here again. The caller
     * uses this to tell a first appearance from the fortieth — a notification that
     * fired on each one would be switched off before the family got round to
     * approving anything.
     */
    fun notice(device: PendingDevice): Boolean = synchronized(LOCK) {
        if (devices.any { it.id == device.id }) return@synchronized false
        // Turned away already. Without this, "not mine" lasted until the device
        // announced again — about a minute — and a phone that kept announcing
        // could push the one the family was waiting for out of a capped list.
        if (device.id.value in refused) return@synchronized false

        val existing = pending.filterNot { it.id == device.id }
        val isNew = existing.size == pending.size
        writePending((existing + device).takeLast(MAX_PENDING))
        return@synchronized isNew
    }

    /**
     * Enrols a pending device, with the role and key it last announced.
     *
     * [expectedRole] is for callers that approved a device *as* something —
     * a parent approving a second managed phone, say. A pending entry's role
     * is whatever the device most recently claimed ([notice] replaces it), so
     * without this a candidate shown as a child could announce itself as a
     * parent while the dialog was open and be enrolled as one.
     */
    fun approve(
        id: DeviceId,
        name: String,
        now: Instant = Instant.now(),
        expectedRole: SyncRole? = null,
    ): KnownDevice? =
        synchronized(LOCK) {
            val candidate = pending.firstOrNull { it.id == id } ?: return@synchronized null
            if (expectedRole != null && candidate.role != expectedRole) return@synchronized null
            val device = KnownDevice(
                id = candidate.id,
                name = name.ifBlank { candidate.name }.ifBlank { candidate.id.value },
                role = candidate.role,
                publicKey = candidate.publicKey,
                approvedAt = now,
                lastHeardAt = now,
            )
            writeKnown(devices.filterNot { it.id == id } + device)
            writePending(pending.filterNot { it.id == id })
            // Human approval lifts any earlier explicit revocation record.
            prefs.edit(commit = true) {
                putStringSet(KEY_REVOKED_PARENTS, HashSet(revokedParentIds() - id.value))
            }
            device
        }

    /** Turns a device away and remembers doing so, until [unrefuse]. */
    /**
     * Enrols a device on a trusted parent's word, with no pending entry.
     *
     * The other path through this class asks a person to compare a fingerprint;
     * this one has already had that done, on the phone that vouched. Everything
     * that made it safe there — the comparison, the PIN — happened once, and this
     * is the family being told the outcome.
     */
    fun enrol(vouch: Vouch, now: Instant = Instant.now()) = synchronized(LOCK) {
        if (devices.any { it.id == vouch.id }) return@synchronized

        writeKnown(
            devices + KnownDevice(
                id = vouch.id,
                name = vouch.name.ifBlank { vouch.id.value },
                role = vouch.role,
                publicKey = vouch.publicKey,
                approvedAt = now,
                lastHeardAt = null,
            ),
        )
        // No longer waiting for anybody, and no longer turned away either: the
        // family has spoken, and a stale row in either list would only confuse
        // whoever opens the screen next.
        writePending(pending.filterNot { it.id == vouch.id })
        prefs.edit { putStringSet(KEY_REFUSED, refused - vouch.id.value) }
    }

    fun reject(id: DeviceId) = synchronized(LOCK) {
        writePending(pending.filterNot { it.id == id })
        prefs.edit { putStringSet(KEY_REFUSED, refused + id.value) }
    }

    /** Forgets every device, approved, pending and refused. */
    fun forgetAll() = synchronized(LOCK) {
        prefs.edit { clear() }
    }

    /** Devices this family has turned away. */
    val refused: Set<String>
        get() = prefs.getStringSet(KEY_REFUSED, emptySet()).orEmpty()

    /**
     * Lets a device ask again.
     *
     * Rejecting is the right default for a phone nobody recognises, and it has to
     * be reversible: the commonest reason for a stranger in the list is a family
     * member reinstalling, and a mistake there would otherwise be permanent.
     */
    fun unrefuse(id: DeviceId) = synchronized(LOCK) {
        prefs.edit { putStringSet(KEY_REFUSED, refused - id.value) }
    }

    /**
     * Removes a device's trust. It can ask again, and be looked at again.
     *
     * For a PARENT target also records the id in the persisted revocation ledger
     * ([revokedParentIds]): local `known` removal alone used to let `pullIntoRoster`
     * silently re-enrol the just-revoked parent from live replica rows on the very
     * next ROSTER message before `push()` had run. The ledger is consulted on every
     * pull and cleared only on an explicit approval, trusted vouch, or leave.
     */
    fun revoke(id: DeviceId) = synchronized(LOCK) {
        val targetRole = devices.firstOrNull { it.id == id }?.role
            ?: pending.firstOrNull { it.id == id }?.role
        writeKnown(devices.filterNot { it.id == id })
        writePending(pending.filterNot { it.id == id })
        // Not added to the refused list: removing a device is usually a prelude to
        // adding it back, and a removal that also made it invisible would look
        // like the app had broken. Background pulls are still barred by the
        // revocation ledger so only an explicit re-approval can bring it back.
        if (targetRole == SyncRole.PARENT) {
            prefs.edit(commit = true) {
                putStringSet(KEY_REVOKED_PARENTS, HashSet(revokedParentIds() + id.value))
            }
        }
    }

    /** Device ids of parents this phone has explicitly revoked or seen tombstoned. */
    fun revokedParentIds(): Set<String> =
        prefs.getStringSet(KEY_REVOKED_PARENTS, emptySet()).orEmpty().toSet()

    /** Records a parent revocation learned from replica tombstones even if not locally held. */
    internal fun markRevokedParentId(id: String) = synchronized(LOCK) {
        prefs.edit(commit = true) {
            putStringSet(KEY_REVOKED_PARENTS, HashSet(revokedParentIds() + id))
        }
    }

    /** Clears the revocation mark for a device a trusted parent vouched for. */
    internal fun clearRevocationRecord(id: DeviceId) = synchronized(LOCK) {
        prefs.edit(commit = true) {
            putStringSet(KEY_REVOKED_PARENTS, HashSet(revokedParentIds() - id.value))
        }
    }

    /**
     * Notes that a trusted device is still talking, and what it now calls itself.
     *
     * The name travels on every message, so a phone renamed on its own settings
     * screen shows up renamed everywhere without a separate exchange. Only an
     * already-approved device can do this, and it could already say anything its
     * role permits — a confusing name is not a new power.
     */
    fun observed(
        id: DeviceId,
        name: String?,
        at: Instant,
        appVersion: String? = null,
    ) = synchronized(LOCK) {
        val current = devices
        if (current.none { it.id == id }) return@synchronized
        val chosen = name?.trim()?.takeIf(String::isNotEmpty)
        // Only DEVICE_ANNOUNCE carries the version, so most messages arrive with
        // null here. Keeping the last one we were told beats forgetting it on
        // every heartbeat in between.
        val version = appVersion?.trim()?.takeIf(String::isNotEmpty)

        writeKnown(
            current.map { device ->
                if (device.id != id) {
                    device
                } else {
                    device.copy(
                        lastHeardAt = at,
                        name = chosen ?: device.name,
                        appVersion = version ?: device.appVersion,
                    )
                }
            },
        )
    }

    fun rename(id: DeviceId, name: String) = synchronized(LOCK) {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return@synchronized
        writeKnown(devices.map { if (it.id == id) it.copy(name = trimmed) else it })
    }

    // ---------- storage ----------

    private fun writeKnown(devices: List<KnownDevice>) {
        prefs.edit {
            putString(
                KEY_KNOWN,
                JSONArray(
                    devices.map { device ->
                        JSONObject().apply {
                            put(KEY_ID, device.id.value)
                            put(KEY_NAME, device.name)
                            put(KEY_ROLE, device.role.name)
                            put(KEY_PUBLIC_KEY, device.publicKey)
                            put(KEY_APPROVED_AT, device.approvedAt.toEpochMilli())
                            device.lastHeardAt?.let { put(KEY_LAST_HEARD, it.toEpochMilli()) }
                            device.appVersion?.let { put(KEY_APP_VERSION, it) }
                        }
                    },
                ).toString(),
            )
        }
    }

    private fun writePending(devices: List<PendingDevice>) {
        prefs.edit {
            putString(
                KEY_PENDING,
                JSONArray(
                    devices.map { device ->
                        JSONObject().apply {
                            put(KEY_ID, device.id.value)
                            put(KEY_NAME, device.name)
                            put(KEY_ROLE, device.role.name)
                            put(KEY_PUBLIC_KEY, device.publicKey)
                            put(KEY_FIRST_HEARD, device.firstHeardAt.toEpochMilli())
                        }
                    },
                ).toString(),
            )
        }
    }

    private fun decodeKnown(raw: String?): List<KnownDevice> = rows(raw).mapNotNull { json ->
        val id = json.optString(KEY_ID).takeIf(String::isNotBlank) ?: return@mapNotNull null
        val role = SyncRole.parse(json.optString(KEY_ROLE)) ?: return@mapNotNull null
        val publicKey = json.optString(KEY_PUBLIC_KEY).takeIf(String::isNotBlank)
            ?: return@mapNotNull null

        KnownDevice(
            id = DeviceId(id),
            name = json.optString(KEY_NAME).ifBlank { id },
            role = role,
            publicKey = publicKey,
            approvedAt = Instant.ofEpochMilli(json.optLong(KEY_APPROVED_AT, 0L)),
            lastHeardAt = json.optLong(KEY_LAST_HEARD, 0L)
                .takeIf { it > 0L }
                ?.let(Instant::ofEpochMilli),
            appVersion = json.optString(KEY_APP_VERSION).takeIf(String::isNotBlank),
        )
    }

    private fun decodePending(raw: String?): List<PendingDevice> = rows(raw).mapNotNull { json ->
        val id = json.optString(KEY_ID).takeIf(String::isNotBlank) ?: return@mapNotNull null
        val role = SyncRole.parse(json.optString(KEY_ROLE)) ?: return@mapNotNull null
        val publicKey = json.optString(KEY_PUBLIC_KEY).takeIf(String::isNotBlank)
            ?: return@mapNotNull null

        PendingDevice(
            id = DeviceId(id),
            name = json.optString(KEY_NAME),
            role = role,
            publicKey = publicKey,
            firstHeardAt = Instant.ofEpochMilli(json.optLong(KEY_FIRST_HEARD, 0L)),
        )
    }

    private fun rows(raw: String?): List<JSONObject> = decodeJsonObjects(raw)

    private companion object {
        /** Shared across instances: several screens construct their own store. */
        val LOCK = Any()

        const val FILE_NAME = "roster"
        const val KEY_KNOWN = "known"
        const val KEY_PENDING = "pending"
        const val KEY_REFUSED = "refused"
        const val KEY_REVOKED_PARENTS = "revoked_parents"

        /** Enough for a large family plus a few reinstalls; not enough to flood. */
        const val MAX_PENDING = 10

        const val KEY_ID = "id"
        const val KEY_NAME = "name"
        const val KEY_ROLE = "role"
        const val KEY_PUBLIC_KEY = "publicKey"
        const val KEY_APPROVED_AT = "approvedAt"
        const val KEY_LAST_HEARD = "lastHeardAt"
        const val KEY_APP_VERSION = "appVersion"
        const val KEY_FIRST_HEARD = "firstHeardAt"
    }
}
