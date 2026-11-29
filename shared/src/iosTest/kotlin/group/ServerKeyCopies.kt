package group

import database.data.local.entity.GroupEntity
import database.data.remote.EncryptedFieldDto
import uniffi.lidory_crypto_core.generateSymmetricEncryptionKey
import util.EmptyResult
import util.NetworkError
import util.Result
import vault.VaultError

/** What KSafe throws as anything stored with a key a locked device cannot use is read. */
private const val DEVICE_LOCKED = "KSafe: Cannot access Keystore key - device is locked"

/**
 * The user's copies of the keys of their groups as the server keeps them for the length of a test,
 * see [GroupKeyCopies], with the key their key ring holds for
 * [vault.VaultEntryKey.GROUP_MASTER_KEY], which seals them.
 *
 * Every copy the server takes, with a creation, a Commit or as `PUT
 * /groups/{group_uuid}/key-copy`, lands in [copies] as the API stores it, with the generation it
 * holds in [generations], for a test to read back with [keyOf], and to list with [listing].
 */
internal class ServerKeyCopies {

    /** The key the key ring holds for the copies. */
    val sealingKey: ByteArray = generateSymmetricEncryptionKey()

    /** The copy the server holds for the user, by group. */
    val copies = mutableMapOf<String, EncryptedFieldDto>()

    /**
     * The generation of the group's keys each copy in [copies] holds, as the server lists it, by
     * group: [FIRST_KEY_GENERATION] for a copy a test puts there with no generation of its own.
     */
    val generations = mutableMapOf<String, Long>()

    /** The groups a copy was put up for, in order, and how many times the key ring was read. */
    val putUp = mutableListOf<String>()
    var keyRingReads = 0

    /** Whether the key ring answers, and whether the device is locked, which has reading it throw. */
    var isKeyRingAnswering = true
    var isDeviceLocked = false

    /** What the server answers a copy put up, which it stores unless a test says otherwise. */
    var saveAnswer: EmptyResult<NetworkError> = Result.Success(Unit)

    /**
     * The groups the server no longer holds the user as a current member of, removed since it
     * listed them say, which it answers a copy put up for with a `404`, storing nothing.
     */
    val notMemberOf = mutableSetOf<String>()

    /** What seals copies under the key ring's key, as [GroupKeyCopies.sealer] reads it. */
    fun readSealer(): Result<KeyCopySealer, VaultError> =
        when (val read = readSealingKey()) {
            is Result.Success -> Result.Success(KeyCopySealer(sealingKey = read.data))
            is Result.Error -> read
        }

    /** The key ring's key, as `VaultRepository.getOrCreatePartKey` reads it. */
    fun readSealingKey(): Result<ByteArray, VaultError> {
        check(!isDeviceLocked) { DEVICE_LOCKED }

        keyRingReads++

        return if (isKeyRingAnswering) {
            Result.Success(sealingKey)
        } else {
            Result.Error(VaultError.Network(NetworkError.UNREACHABLE))
        }
    }

    /**
     * What the server makes of [keyCopy], of the generation [keyGeneration], put up for the group
     * [groupUuid], see [GroupApi.saveKeyCopy].
     */
    fun save(groupUuid: String, keyCopy: EncryptedFieldDto, keyGeneration: Long): EmptyResult<NetworkError> {
        putUp += groupUuid

        if (groupUuid in notMemberOf) return Result.Error(NetworkError.NOT_FOUND)

        if (saveAnswer is Result.Success) {
            copies[groupUuid] = keyCopy
            generations[groupUuid] = keyGeneration
        }

        return saveAnswer
    }

    /** The generation the server lists its copy for the group [groupUuid] as, see [generations]. */
    fun generationOf(groupUuid: String): Long = generations[groupUuid] ?: FIRST_KEY_GENERATION

    /** The generation the server lists with its copy for the group [groupUuid], null when it holds none. */
    fun listedGenerationOf(groupUuid: String): Long? = copies[groupUuid]?.let { generationOf(groupUuid) }

    /**
     * The key the server's copy for the group [groupUuid] holds, or null when it holds none, or one
     * that does not open as that group's key of the generation it lists it as.
     */
    fun keyOf(groupUuid: String): ByteArray? =
        copies[groupUuid]?.openKeyCopy(
            sealingKey = sealingKey,
            groupUuid = groupUuid,
            keyGeneration = generationOf(groupUuid),
        )

    /**
     * [groupKey], the generation [keyGeneration] of the keys of the group [sealedFor], sealed as the
     * user's copy of its key, as their device seals it.
     */
    fun copyOf(groupKey: ByteArray, sealedFor: String, keyGeneration: Long = FIRST_KEY_GENERATION): EncryptedFieldDto =
        checkNotNull(
            sealKeyCopy(
                sealingKey = sealingKey,
                groupUuid = sealedFor,
                groupKey = groupKey,
                keyGeneration = keyGeneration,
            ),
        )

    /** [group] as the server lists it to the user, with the copy it holds for them, if any, and its generation. */
    fun listing(group: GroupDto): GroupDto = group.copy(
        keyCopy = copies[group.uuid],
        keyCopyGeneration = listedGenerationOf(group.uuid),
    )

    /**
     * A [GroupKeyCopies] sealing under [sealingKey] and putting copies up here, for the groups this
     * device holds in [groups], each recorded as `GroupDao.markBackedUp` records it.
     */
    fun groupKeyCopies(groups: MutableMap<String, GroupEntity>) = GroupKeyCopies(
        sealingKey = ::readSealingKey,
        saveCopy = ::save,
        storedGroups = { groups.values.toList() },
        markBackedUp = { groupUuid -> groups[groupUuid]?.let { groups[groupUuid] = it.markedBackedUp() } },
    )
}

/** [this] as `GroupDao.markBackedUp` leaves it once the server took the copy of its key. */
internal fun GroupEntity.markedBackedUp() = GroupEntity(
    uuid = uuid,
    title = title,
    description = description,
    currency = currency,
    infoRevision = infoRevision,
    ownerUuid = ownerUuid,
    mlsGroupId = mlsGroupId,
    groupKey = groupKey,
    keyGeneration = keyGeneration,
    isBackedUp = true,
    isLeft = isLeft,
    handedProfileKeyHash = handedProfileKeyHash,
    hasTakenInExpenses = hasTakenInExpenses,
    isAwaitingOwner = isAwaitingOwner,
)
