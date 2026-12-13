package group

import authenticationUtils.SessionKeeper
import authenticationUtils.getAuthenticatedUserUuid
import database.data.local.dao.GroupDao
import database.data.local.entity.GroupEntity
import database.data.local.entity.MembershipChangeKind
import eu.anifantakis.lib.ksafe.KSafe
import eu.anifantakis.lib.ksafe.KSafeEncryptedProtection
import eu.anifantakis.lib.ksafe.KSafeWriteMode
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

/**
 * What a rejoin of one group after a log-out is held to, see [uniffi.lib_duckcount.MlsClient.rejoinGroup],
 * as this device last knew the group: [minEpoch], the last epoch it saw the server take for it,
 * [removedMembers], those it saw a Commit take out of it and not add back, and, from a tree it held,
 * its [members] besides the user and its creator, [ownerUuid], both null when it held none.
 */
@Serializable
class RejoinFloor(
    @SerialName("min_epoch")
    val minEpoch: Long,

    @SerialName("removed_members")
    val removedMembers: Set<String>,

    val members: Set<String>? = null,

    @SerialName("owner_uuid")
    val ownerUuid: String? = null,
)

/**
 * Where [RejoinFloors] keeps each user's floors, by group UUID: on this device, past the end of every
 * session, where the server cannot hand back an older copy.
 */
interface RejoinFloorStore {

    /** The floors kept for the user [userUuid], empty when none are. */
    suspend fun read(userUuid: String): Map<String, RejoinFloor>

    /** Replaces the floors kept for the user [userUuid] with [floors]. */
    suspend fun write(userUuid: String, floors: Map<String, RejoinFloor>)

    /** Forgets the floors kept for the user [userUuid], whose account is gone. */
    fun clear(userUuid: String)
}

/**
 * [RejoinFloorStore] in the vault, one entry per user, sealed under a key the device's keystore holds,
 * so a backup of the device restored on another one brings none back.
 */
class VaultRejoinFloorStore(private val vault: KSafe) : RejoinFloorStore {

    override suspend fun read(userUuid: String): Map<String, RejoinFloor> {
        val stored = vault.get<String?>(keyOf(userUuid), defaultValue = null) ?: return emptyMap()

        return runCatching { json.decodeFromString(floorsSerializer, stored) }.getOrDefault(emptyMap())
    }

    override suspend fun write(userUuid: String, floors: Map<String, RejoinFloor>) {
        vault.put(
            key = keyOf(userUuid),
            value = json.encodeToString(floorsSerializer, floors),
            mode = KSafeWriteMode.Encrypted(
                protection = KSafeEncryptedProtection.DEFAULT,
                requireUnlockedDevice = true,
            ),
        )
    }

    override fun clear(userUuid: String) {
        vault.deleteDirect(key = keyOf(userUuid))
    }

    private fun keyOf(userUuid: String) = "$REJOIN_FLOORS_PREFIX$userUuid"

    private val json = Json { ignoreUnknownKeys = true }

    private val floorsSerializer = MapSerializer(String.serializer(), RejoinFloor.serializer())
}

/** What the vault entry of each user's [VaultRejoinFloorStore] is named after, their UUID following. */
private const val REJOIN_FLOORS_PREFIX = "rejoinFloors."

/**
 * The floor each group the user is in is rejoined above after a log-out, see [RejoinFloor], which the
 * library asks the device to keep where a log-out does not clear it and the server cannot serve an
 * older copy: a log-out empties the MLS store, and with it the record of every group the library
 * kept, so that a GroupInfo of an epoch that ended, replayed by the server, or one a member removed
 * since made of the state they kept, would otherwise be taken, see [GroupRejoiner].
 *
 * Written as the session ends, see [SessionKeeper], from the groups the database holds then:
 * - A group whose MLS state this device holds, with no rejoin of it pending, gives the epoch it is
 *   in, the members its tree holds and its creator, and those the trees it held named and no longer
 *   hold, the members a Commit took out, together with those its floor already held who are not back.
 * - A group brought back after an earlier log-out and not rejoined since, whose members are the
 *   server's word, keeps the floor it had, raised to the generation of the user's own copy of its
 *   key, which only the user's devices seal, see [GroupKeyCopies].
 * - A group the user is no longer in, or no longer on this device, goes.
 *
 * Nothing is kept on a device the user never logged out of: a new phone, or a reinstall, rejoins with
 * the floor of the user's copy of the key, and what the vault records of the group, its creator and
 * the members a Commit took out of it, see [vault.MemberProfileBook.rejoinRecordOf], which the server
 * can hand back as an older version but never forge, and the members confirming the group, see
 * [GroupRejoiner].
 *
 * [store] is [VaultRejoinFloorStore], [userUuid] is [getAuthenticatedUserUuid], [groups],
 * [memberUuidsOf], [signedMemberUuidsOf] and [pendingRejoins] are [GroupDao.getAll],
 * [GroupDao.getMemberUuids], [GroupDao.getSignedMemberUuids] and the groups
 * [GroupDao.getMembershipChanges] holds a rejoin of, or what a test stands in for any of them.
 */
class RejoinFloors internal constructor(
    private val store: RejoinFloorStore,
    private val userUuid: () -> String?,
    private val groups: suspend () -> List<GroupEntity>,
    private val memberUuidsOf: suspend (groupUuid: String) -> List<String>,
    private val signedMemberUuidsOf: suspend (groupUuid: String) -> List<String>,
    private val pendingRejoins: suspend () -> Set<String>,
) : SessionKeeper {
    constructor(store: RejoinFloorStore, groupDao: GroupDao) : this(
        store = store,
        userUuid = ::getAuthenticatedUserUuid,
        groups = groupDao::getAll,
        memberUuidsOf = groupDao::getMemberUuids,
        signedMemberUuidsOf = groupDao::getSignedMemberUuids,
        pendingRejoins = {
            groupDao.getMembershipChanges()
                .filter { it.kind == MembershipChangeKind.REJOIN }
                .mapTo(HashSet()) { it.groupUuid }
        },
    )

    /**
     * The floor kept for the group [groupUuid] of the user signed in, or null when none is.
     *
     * Throws [IllegalStateException] when the device is locked, as every read of the vault does.
     */
    suspend fun of(groupUuid: String): RejoinFloor? {
        val selfUuid = userUuid() ?: return null

        return store.read(userUuid = selfUuid)[groupUuid]
    }

    override suspend fun keep() {
        try {
            val selfUuid = userUuid() ?: return
            val kept = store.read(userUuid = selfUuid)
            val pending = pendingRejoins()

            val floors = groups().filterNot { it.isLeft }.associate { group ->
                val isHeld = group.mlsGroupId != null && group.uuid !in pending

                group.uuid to floorOf(group = group, kept = kept[group.uuid], selfUuid = selfUuid, isHeld = isHeld)
            }

            store.write(userUuid = selfUuid, floors = floors)
        } catch (exception: CancellationException) {
            throw exception
        } catch (_: Exception) {
            // A device locked, or a store failing: the next log-in goes without, see SessionKeeper.
        }
    }

    /**
     * Keeps the floor of the group [groupUuid], still held, as the session's end would, see
     * [RejoinFloors], raised to [minEpoch], for its MLS state to be deleted and the group rejoined
     * without a log-out: once the user pinned anew the key a Commit for the epoch before [minEpoch]
     * was refused for, see [GroupKeyAlerts], or the server replaced the Commit this device took
     * there, see [GroupSync]. Nothing for a group the database no longer holds.
     *
     * [readmitted], the member whose key the user pinned anew, is no longer among those the rejoin is
     * held against, see [RejoinFloor.removedMembers]: the refused Commit may be the one adding them
     * back, which this device never took, its tree holding them as removed still. Every GroupInfo
     * holding them under another key than the one pinned now is refused all the same.
     *
     * Throws [IllegalStateException] when the device is locked, as every read of the vault does.
     */
    suspend fun keepFor(groupUuid: String, minEpoch: Long, readmitted: String? = null) {
        val selfUuid = userUuid() ?: return
        val group = groups().firstOrNull { it.uuid == groupUuid } ?: return
        val kept = store.read(userUuid = selfUuid)

        val floor = floorOf(group = group, kept = kept[groupUuid], selfUuid = selfUuid, isHeld = true)

        val raised = RejoinFloor(
            minEpoch = maxOf(floor.minEpoch, minEpoch),
            removedMembers = floor.removedMembers - setOfNotNull(readmitted),
            members = floor.members,
            ownerUuid = floor.ownerUuid,
        )

        store.write(userUuid = selfUuid, floors = kept + (groupUuid to raised))
    }

    override fun forget(userUuid: String) {
        try {
            store.clear(userUuid = userUuid)
        } catch (_: IllegalStateException) {
            // Never throws, see SessionKeeper.
        }
    }

    /** The floor of [group] as the session ends, see [RejoinFloors], [kept] being the one it had. */
    private suspend fun floorOf(group: GroupEntity, kept: RejoinFloor?, selfUuid: String, isHeld: Boolean): RejoinFloor {
        val minEpoch = maxOf(group.keyGeneration, kept?.minEpoch ?: 0)

        if (!isHeld) {
            return RejoinFloor(
                minEpoch = minEpoch,
                removedMembers = kept?.removedMembers.orEmpty(),
                members = kept?.members,
                ownerUuid = kept?.ownerUuid,
            )
        }

        val members = memberUuidsOf(group.uuid).toSet() - selfUuid
        val named = signedMemberUuidsOf(group.uuid).toSet() + kept?.removedMembers.orEmpty()

        return RejoinFloor(
            minEpoch = minEpoch,
            removedMembers = named - members - selfUuid,
            members = members,
            ownerUuid = group.ownerUuid,
        )
    }
}
