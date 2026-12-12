package vault

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlin.io.encoding.Base64

/** The field of a member holding the key to their profile. */
private const val PROFILE_ENCRYPTION_KEY = "profile_encryption_key"

/** The field of a member saying whether that key came from its owner. */
private const val FROM_OWNER = "from_owner"

/** The field of a member holding the name read with it. */
private const val FULL_NAME = "full_name"

/** The entry holding the signature keys of each group's members, which is nobody's, see [MemberProfileBook.memberKeysOf]. */
private const val GROUP_MEMBER_KEYS = "group_member_keys"

/** The entry holding what a rejoin of each group is held to, which is nobody's, see [MemberProfileBook.rejoinRecordOf]. */
private const val GROUP_REJOIN_RECORDS = "group_rejoin_records"

/** The field of a group's rejoin record naming its creator. */
private const val OWNER_UUID = "owner_uuid"

/** The field of a group's rejoin record naming the members a Commit took out of it. */
private const val REMOVED_MEMBERS = "removed_members"

/**
 * The plaintext of [VaultEntryKey.MEMBER_PROFILE_KEYS]. Every member of the user's groups this
 * device learned the profile key of through a group, keyed by their user UUID, each an object whose
 * `profile_encryption_key` is that key, Base64 encoded, whose `from_owner` says whether it came from
 * its owner rather than relayed by the creator of a group, and whose `full_name`, when there is one,
 * is the name read with it, see
 * [MemberProfileEntity][database.data.local.entity.MemberProfileEntity].
 *
 * The name is here because the key may no longer open anything by the time a device comes back
 * from a log-out: a member who deleted their account takes every version of their profile with
 * it, as does one whose key rotated ten times since, and the name would be lost with it.
 *
 * It does not say when a key from its owner came in, which a device ranks two of theirs by, see
 * [MemberProfileEntity.ownerKeySentAt][database.data.local.entity.MemberProfileEntity.ownerKeySentAt]:
 * the book is read back only after a log-in, onto a device holding no MLS state, and no message
 * that device reads from then on is older than those the book's keys came in.
 *
 * Beside the members, two entries of no member's, see [memberKeysOf] and [rejoinRecordOf]: per group,
 * the signature key each member signs with, and what a rejoin of the group is held to, both written
 * from the tree of a device holding the group, for a device coming back from a log-out or a
 * reinstall, which holds none.
 *
 * Merged rather than overwritten, see [with], for the same reason the contacts are: another device
 * of the user's may have written a member this one never met, or a better key for one it did.
 *
 * Follows the first of [KeyRing]'s rules, as the contacts do, see [ContactBook]: a newer app
 * version may add a member field, or a new kind of entry, that an older one still running
 * somewhere must not drop. So this holds the [JsonObject] it was read from, and writing a member
 * rewrites the fields of that member this build knows, and nothing else.
 */
class MemberProfileBook private constructor(private val entries: JsonObject) {

    /**
     * Each member, keyed by their user UUID.
     *
     * An entry that does not carry a Base64 profile key is left out, which only a newer build
     * could have written: nothing here can read that member's profile anyway. One with no owner
     * flag is taken for a relayed key, the weaker of the two, and one whose name is not text has
     * none.
     */
    val members: Map<String, VaultMemberProfile>
        get() = entries.mapNotNull { (userUuid, entry) ->
            entry.key()?.let { profileEncryptionKey ->
                userUuid to VaultMemberProfile(
                    profileEncryptionKey = profileEncryptionKey,
                    isFromOwner = entry.isFromOwner(),
                    fullName = entry.fullName(),
                )
            }
        }.toMap()

    /**
     * This book with [member] as the member [userUuid], adding them when they are not in it yet.
     *
     * A key from its owner is never replaced by a relayed one, which the creator of a group may
     * have held since before its owner replaced it: the book stays as it is. Any other key replaces
     * the one the book holds: from a source as good, the one this device holds now is the later.
     *
     * The name goes with the key. One [member] carries none of is left as the book held it: a
     * device that read no name knows nothing about it, and knowing nothing is not grounds for
     * erasing what another device read. The other fields of a member already in it are carried
     * over as they were read.
     */
    fun with(userUuid: String, member: VaultMemberProfile): MemberProfileBook {
        val stored = entries[userUuid] as? JsonObject ?: JsonObject(emptyMap())

        if (stored.key() != null && stored.isFromOwner() && !member.isFromOwner) return this

        val fields = mutableMapOf<String, JsonElement>()

        fields += stored

        fields[PROFILE_ENCRYPTION_KEY] = JsonPrimitive(Base64.Default.encode(member.profileEncryptionKey))
        fields[FROM_OWNER] = JsonPrimitive(member.isFromOwner)

        member.fullName?.let { fields[FULL_NAME] = JsonPrimitive(it) }

        return MemberProfileBook(JsonObject(entries + (userUuid to JsonObject(fields))))
    }

    /**
     * The signature key each member of the group [groupUuid] signs with, keyed by their user UUID,
     * as the group's tree held them on a device of the user's that held the group: who may vouch
     * for that group to a device coming back from a log-out, see [group.GroupRejoiner].
     *
     * Group by group, and never read for any other group: a tree is its creator's word for who is
     * in it, and only for that group, see [database.data.local.dao.GroupDao.getMemberSignatureKey].
     * A member can read their own group anyway, and the library holds every other leaf of the tree
     * they sign to what this says, so taking a GroupInfo from them there gives them nothing they did
     * not have but the word on who joined since, where a key good for every group would let anybody
     * the user ever shared a group with, helped by the server, stand in for any of them.
     *
     * Kept apart from the pins, for the same reason: the user never checked who these keys are.
     *
     * Empty for a group nothing was recorded of. A key that is not Base64 is left out, which only
     * a newer build could have written.
     */
    fun memberKeysOf(groupUuid: String): Map<String, ByteArray> =
        ((entries[GROUP_MEMBER_KEYS] as? JsonObject)?.get(groupUuid) as? JsonObject)
            .orEmpty()
            .mapNotNull { (userUuid, encoded) -> encoded.decoded()?.let { userUuid to it } }
            .toMap()

    /**
     * What a rejoin of the group [groupUuid] is held to, as devices of the user's that held the group
     * recorded it, see [VaultRejoinRecord], or null when none did: what a device that kept nothing of
     * the group itself, a new phone or a reinstall, rejoins it with, see [group.GroupRejoiner].
     *
     * Its members are recorded by [memberKeysOf]. Kept apart from them all the same, a member there
     * vouching for the group where a member here is one it holds the rejoin against.
     *
     * A UUID that is not text, which only a newer build could have written, is left out.
     */
    fun rejoinRecordOf(groupUuid: String): VaultRejoinRecord? {
        val record = ((entries[GROUP_REJOIN_RECORDS] as? JsonObject)?.get(groupUuid) as? JsonObject) ?: return null

        return VaultRejoinRecord(
            ownerUuid = (record[OWNER_UUID] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull,
            removedMembers = (record[REMOVED_MEMBERS] as? JsonArray).orEmpty()
                .mapNotNull { (it as? JsonPrimitive)?.takeIf { uuid -> uuid.isString }?.contentOrNull }
                .toSet(),
        )
    }

    /**
     * This book with the members of each group in [changed] as it maps them, in place of those it
     * held, the members a device read from the group's tree being all there is to say of who is in
     * it, and those of each group in [forgotten] gone: an entry of their own, which is nobody's and
     * which [members] leaves out as it does any entry with no profile key, and every other left as
     * it was read.
     *
     * So with the rejoin record of each group in [records], see [rejoinRecordOf], merged with the one
     * the book held: its creator as the book named them first, a group's creator being who they were
     * as it was created, and the members a Commit took out of it, those the book held and those the
     * device saw, but for those the group holds again, [RejoinRecordUpdate.memberUuids]: a member
     * added back is no longer one to hold the rejoin against. The record of each group in [forgotten]
     * goes too.
     */
    fun withMemberKeys(
        changed: Map<String, Map<String, ByteArray>>,
        forgotten: Set<String>,
        records: Map<String, RejoinRecordUpdate> = emptyMap(),
    ): MemberProfileBook {
        val groups = (entries[GROUP_MEMBER_KEYS] as? JsonObject).orEmpty() - forgotten + changed.mapValues { (_, members) ->
            JsonObject(members.mapValues { (_, key) -> JsonPrimitive(Base64.Default.encode(key)) })
        }

        val recorded = (entries[GROUP_REJOIN_RECORDS] as? JsonObject).orEmpty() - forgotten + records.mapValues { (groupUuid, update) ->
            val held = rejoinRecordOf(groupUuid)
            val removed = (held?.removedMembers.orEmpty() + update.removedMemberUuids) - update.memberUuids

            JsonObject(
                mapOf(
                    OWNER_UUID to JsonPrimitive(held?.ownerUuid ?: update.ownerUuid),
                    REMOVED_MEMBERS to JsonArray(removed.sorted().map { JsonPrimitive(it) }),
                ),
            )
        }

        val updated = entries
            .let { if (groups.isEmpty()) it - GROUP_MEMBER_KEYS else it + (GROUP_MEMBER_KEYS to JsonObject(groups)) }
            .let { if (recorded.isEmpty()) it - GROUP_REJOIN_RECORDS else it + (GROUP_REJOIN_RECORDS to JsonObject(recorded)) }

        return MemberProfileBook(JsonObject(updated))
    }

    /** Whether this book says exactly what [other] does. */
    fun holdsSameAs(other: MemberProfileBook): Boolean = entries == other.entries

    /** This book with each member in [added] written, see [with]. */
    fun withChanges(added: Map<String, VaultMemberProfile>): MemberProfileBook =
        added.entries.fold(this) { book, (userUuid, member) -> book.with(userUuid = userUuid, member = member) }

    /** The bytes to seal under the key ring, padded so that their length says little of how many there are, see [paddedToBookSize]. */
    fun serialize(): ByteArray =
        Json.encodeToString(JsonObject.serializer(), entries).encodeToByteArray().paddedToBookSize()

    companion object {
        /** The book of a user who never learned a member's key from a group. */
        val EMPTY = MemberProfileBook(JsonObject(emptyMap()))

        /**
         * Reads a book back from the plaintext of [VaultEntryKey.MEMBER_PROFILE_KEYS], or returns
         * null when those bytes are not a JSON object. At whatever size it comes, see
         * [paddedToBookSize]: refusing one would put the names and keys it holds out of reach, some
         * of them nowhere else any more, and no member could be written from then on.
         */
        fun parse(plaintext: ByteArray): MemberProfileBook? =
            runCatching {
                MemberProfileBook(Json.decodeFromString(JsonObject.serializer(), plaintext.decodeToString()))
            }.getOrNull()
    }
}

/**
 * What a rejoin of one group is held to, as the vault holds it, see [MemberProfileBook.rejoinRecordOf]:
 * its creator, [ownerUuid], null when no device recorded them, and the members a Commit took out of
 * it and did not add back, [removedMembers].
 */
class VaultRejoinRecord(val ownerUuid: String?, val removedMembers: Set<String>)

/**
 * What a device holding a group saw of it, for its rejoin record, see [MemberProfileBook.withMemberKeys]:
 * its creator, [ownerUuid], the members its trees named and no longer hold, [removedMemberUuids], and
 * those its tree holds, [memberUuids], the user aside.
 */
class RejoinRecordUpdate(
    val ownerUuid: String,
    val removedMemberUuids: Set<String>,
    val memberUuids: Set<String>,
)

/**
 * One member as the vault holds them, see [MemberProfileBook].
 *
 * A plain class rather than a data class: its byte array would compare by identity.
 */
class VaultMemberProfile(
    val profileEncryptionKey: ByteArray,

    /**
     * See [MemberProfileEntity.isFromOwner][database.data.local.entity.MemberProfileEntity.isFromOwner].
     */
    val isFromOwner: Boolean,

    /** The name read with the key, or null when none was. */
    val fullName: String?,
)

private fun JsonElement.key(): ByteArray? = (this as? JsonObject)?.get(PROFILE_ENCRYPTION_KEY)?.decoded()

private fun JsonElement.decoded(): ByteArray? {
    val encoded = (this as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull ?: return null

    return runCatching { Base64.Default.decode(encoded) }.getOrNull()
}

private fun JsonElement.isFromOwner(): Boolean =
    ((this as? JsonObject)?.get(FROM_OWNER) as? JsonPrimitive)?.booleanOrNull == true

private fun JsonElement.fullName(): String? =
    ((this as? JsonObject)?.get(FULL_NAME) as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
