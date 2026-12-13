package group

import database.data.local.entity.GroupEntity
import database.data.local.entity.GroupKeyAlertEntity
import database.data.local.entity.GroupKeyEntity
import database.data.local.entity.GroupMemberEntity
import database.data.local.entity.GroupMemberSignatureKeyEntity
import database.data.local.entity.MembershipChangeKind
import database.data.local.entity.PendingMembershipChangeEntity
import database.data.local.entity.RejoinConfirmationEntity
import database.data.remote.EncryptedFieldDto
import database.domain.CurrencyCatalog
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import message.ResendsBooked
import mls.InMemoryMlsStore
import mls.addMembersTo
import mls.applyPendingCommitIn
import mls.commitEpochOf
import mls.encryptApplicationMessage
import mls.inviteeKeyPackage
import mls.rosterOf
import uniffi.lib_duckcount.MlsClient
import util.EmptyResult
import util.NetworkError
import util.Result
import vault.MemberProfileBook
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val ALICE = "11111111-1111-1111-1111-111111111111"
private const val BOB = "22222222-2222-2222-2222-222222222222"
private const val CAROL = "33333333-3333-3333-3333-333333333333"
private const val DAVE = "44444444-4444-4444-4444-444444444444"
private const val MALLORY = "77777777-7777-7777-7777-777777777777"

private const val GROUP = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"

/** What the group is created with. */
private val FIELDS = GroupFields(
    title = "Ski trip",
    description = "Chalet and lift passes",
    currency = CurrencyCatalog.defaultCurrency,
)

/**
 * What the members of Alice's group make of a Commit holding a member under another key than the
 * one their device pinned for them, see [GroupKeyAlertEntity]: a key-change alert naming them, the
 * group read no further, and how the user settles it, see [GroupKeyAlerts]: the key read from the
 * tree, or from a GroupInfo another member signed of the epoch the Commit makes, found genuine and
 * pinned anew before the group is rejoined, or found not, the user leaving the group, its creator
 * removing the member, the members who took the Commit replaced rejoining it, see [GroupSync].
 *
 * Alice created the group with Bob and Carol, each of whom pinned her. Where a test pins another
 * key for a member, Mallory's, on a device, that device refuses the Commits holding the member's
 * real one. Every change is built and sent by [GroupMembershipChanger] and [GroupMembershipSender],
 * the rejoins by [GroupRejoiner], every MLS client is the library itself, the database stood in for
 * on each device, and the server by [Server], which holds to one Commit per epoch as the API does,
 * and undoes those the owner replaces.
 */
class GroupKeyAlertTest {

    private val alice = MlsClient(userUuid = ALICE, secret = ByteArray(32) { 1 }, store = InMemoryMlsStore())
    private val bob = MlsClient(userUuid = BOB, secret = ByteArray(32) { 2 }, store = InMemoryMlsStore())
    private val carol = MlsClient(userUuid = CAROL, secret = ByteArray(32) { 3 }, store = InMemoryMlsStore())
    private val dave = MlsClient(userUuid = DAVE, secret = ByteArray(32) { 4 }, store = InMemoryMlsStore())
    private val mallory = MlsClient(userUuid = MALLORY, secret = ByteArray(32) { 7 }, store = InMemoryMlsStore())

    private val creation = alice.createGroup(
        groupUuid = GROUP,
        invitees = listOf(bob.inviteeKeyPackage(), carol.inviteeKeyPackage()),
        welcomePayload = welcomePayloadOf(profileKeys = emptyMap()),
    )

    private val firstKey = alice.contentKeyIn(mlsGroupId = creation.mlsGroupId, groupUuid = GROUP)

    private val version = FIELDS.sealedAs(creator = alice, groupKey = firstKey, groupUuid = GROUP)

    init {
        alice.pinIdentity(userUuid = BOB, signatureKey = bob.signaturePublicKey())
        alice.pinIdentity(userUuid = CAROL, signatureKey = carol.signaturePublicKey())
    }

    private val server = Server()

    private val aliceDevice = Device(client = alice, userUuid = ALICE, mlsGroupId = creation.mlsGroupId)
    private val bobDevice = Device(client = bob, userUuid = BOB, mlsGroupId = joined(bob))
    private val carolDevice = Device(client = carol, userUuid = CAROL, mlsGroupId = joined(carol))

    /**
     * Bob's update, held to his leaf, is refused by Alice, who pinned Mallory's key for him: an alert
     * naming him, which fails no pass, and the group read no further than it, nothing written in it.
     */
    @Test
    fun `a Commit refused for a member's key raises an alert naming them and the group is read no further`() =
        runBlocking<Unit> {
            alice.pinInstead(userUuid = BOB, signatureKey = mallory.signaturePublicKey())

            bobDevice.renew()

            val update = server.messagesTo(ALICE).single()

            val pass = aliceDevice.sync()

            assertNull(pass.failure)

            val alert = assertNotNull(aliceDevice.alerts[GROUP])

            assertEquals(BOB, alert.memberUuid)
            assertEquals(FIRST_KEY_GENERATION, alert.epoch)
            assertEquals(FIRST_KEY_GENERATION, aliceDevice.group().keyGeneration)
            assertEquals(FIRST_KEY_GENERATION, alice.rosterOf(mlsGroupId = creation.mlsGroupId).epoch)
            assertTrue(update.uuid in server.messagesTo(ALICE).map { it.uuid })

            // Carol takes it, having pinned nobody for Bob.
            assertNull(carolDevice.sync().failure)
            assertEquals(2L, carolDevice.group().keyGeneration)
            assertTrue(carolDevice.alerts.isEmpty())

            carolDevice.post(text = "after Bob's update")

            // Read no further, again and again, and nothing acknowledged.
            assertNull(aliceDevice.sync().failure)
            assertEquals(2, server.messagesTo(ALICE).size)
            assertEquals(FIRST_KEY_GENERATION, aliceDevice.group().keyGeneration)
            assertEquals(1, aliceDevice.alerts.size)

            assertEquals(
                Result.Error(GroupMembershipError.KeyChanged),
                aliceDevice.remove(userUuid = CAROL),
            )
        }

    /**
     * The key Alice's tree holds for Bob is the one his safety number is made of: the digits his
     * device shows for her under his own key match those hers shows for that key.
     */
    @Test
    fun `the key a member's Commit holds is read from the tree and shows the safety number their device does`() =
        runBlocking<Unit> {
            alice.pinInstead(userUuid = BOB, signatureKey = mallory.signaturePublicKey())

            bobDevice.renew()
            aliceDevice.sync()

            val found = assertIs<KeyToVerify.Found>(aliceDevice.keyToVerify())

            assertEquals(BOB, found.memberUuid)
            assertEquals(bob.safetyNumberForKey(peerUserUuid = ALICE, peerSignatureKey = alice.signaturePublicKey()), found.safetyNumber)
            assertFalse(found.safetyNumber == alice.safetyNumber(peerUserUuid = BOB))
            assertFalse(found.wasVerified)

            // Nobody was asked for a GroupInfo: the tree held the key.
            assertTrue(server.requested.isEmpty())
        }

    /**
     * Alice found Bob's key genuine: she pins it anew, deletes the group and rejoins it from Carol's
     * GroupInfo of the epoch his update made, which every member takes, and the group reads on, Bob's
     * next update taken.
     */
    @Test
    fun `a key found genuine is pinned anew and the group rejoined which reads on`() = runBlocking<Unit> {
        alice.pinInstead(userUuid = BOB, signatureKey = mallory.signaturePublicKey())

        bobDevice.renew()
        aliceDevice.sync()
        carolDevice.sync()

        val found = assertIs<KeyToVerify.Found>(aliceDevice.keyToVerify())

        assertEquals(Result.Success(Unit), aliceDevice.confirm(safetyNumber = found.safetyNumber))

        assertContentEquals(bob.signaturePublicKey(), alice.pinnedSignatureKey(userUuid = BOB))
        assertEquals(listOf(BOB), aliceDevice.repinned.map { it.first })
        assertContentEquals(mallory.signaturePublicKey(), aliceDevice.vaultRepins.single().second)
        assertTrue(aliceDevice.alerts.isEmpty())
        assertNull(aliceDevice.group().mlsGroupId)
        assertEquals(2L, aliceDevice.floors.read(userUuid = ALICE).getValue(GROUP).minEpoch)
        assertTrue(ALICE in server.requests)

        // Carol publishes the GroupInfo asked for, and Alice rejoins from it.
        carolDevice.sync()
        assertNull(aliceDevice.sync().failure)

        val rejoined = assertNotNull(aliceDevice.group().mlsGroupId)

        assertEquals(3L, aliceDevice.group().keyGeneration)
        assertEquals(3L, alice.rosterOf(mlsGroupId = rejoined).epoch)

        assertNull(carolDevice.sync().failure)
        assertNull(bobDevice.sync().failure)
        assertEquals(3L, carolDevice.group().keyGeneration)
        assertEquals(3L, bobDevice.group().keyGeneration)

        // Confirmed by a member other than the GroupInfo's signer, see RejoinConfirmationEntity.
        bobDevice.post(text = "after Alice's rejoin")
        assertNull(aliceDevice.sync().failure)
        assertTrue(aliceDevice.confirmations.isEmpty())

        bobDevice.renew()

        assertNull(aliceDevice.sync().failure)
        assertTrue(aliceDevice.alerts.isEmpty())
        assertEquals(4L, aliceDevice.group().keyGeneration)
        assertContentEquals(bobDevice.group().groupKey, aliceDevice.group().groupKey)
    }

    /** A confirmation of digits other than those of the key the group holds settles nothing. */
    @Test
    fun `a key whose digits were not the ones compared is not pinned`() = runBlocking<Unit> {
        alice.pinInstead(userUuid = BOB, signatureKey = mallory.signaturePublicKey())

        bobDevice.renew()
        aliceDevice.sync()

        assertEquals(
            Result.Error(KeyAlertError.KeyChanged),
            aliceDevice.confirm(safetyNumber = alice.safetyNumberForKey(peerUserUuid = BOB, peerSignatureKey = mallory.signaturePublicKey())),
        )

        assertContentEquals(mallory.signaturePublicKey(), alice.pinnedSignatureKey(userUuid = BOB))
        assertNotNull(aliceDevice.alerts[GROUP])
        assertNotNull(aliceDevice.group().mlsGroupId)
    }

    /**
     * Carol pinned Mallory's key for Dave, whom Alice seats: Dave's key is in no tree Carol holds, and
     * is read from a GroupInfo of the epoch Alice's Commit makes, which Bob publishes once Carol asks.
     */
    @Test
    fun `the key of a member a Commit seats is read from a GroupInfo another member signed of its epoch`() =
        runBlocking<Unit> {
            carol.pinInstead(userUuid = DAVE, signatureKey = mallory.signaturePublicKey())

            aliceSeatsDave()

            assertNull(carolDevice.sync().failure)

            val alert = assertNotNull(carolDevice.alerts[GROUP])

            assertEquals(DAVE, alert.memberUuid)

            // Nothing published yet: Carol's device asks for a GroupInfo, and waits.
            assertEquals(KeyToVerify.Waiting, carolDevice.keyToVerify())
            assertTrue(CAROL in server.requests)

            assertNull(bobDevice.sync().failure)
            assertEquals(2L, bobDevice.group().keyGeneration)
            assertTrue(BOB in server.groupInfos)

            val found = assertIs<KeyToVerify.Found>(carolDevice.keyToVerify())

            assertEquals(DAVE, found.memberUuid)
            assertEquals(dave.safetyNumberForKey(peerUserUuid = CAROL, peerSignatureKey = carol.signaturePublicKey()), found.safetyNumber)
        }

    /** Once the group moved past the epoch the Commit makes, no GroupInfo ties a key to it. */
    @Test
    fun `there is nothing to verify once the group moved past the epoch a seating Commit makes`() = runBlocking<Unit> {
        carol.pinInstead(userUuid = DAVE, signatureKey = mallory.signaturePublicKey())

        aliceSeatsDave()
        carolDevice.sync()
        bobDevice.sync()
        bobDevice.renew()

        assertEquals(KeyToVerify.NothingToVerify, carolDevice.keyToVerify())
    }

    /** Carol found Bob's key not genuine: the pin stays, and she leaves the group. */
    @Test
    fun `a member who found the key not genuine leaves the group`() = runBlocking<Unit> {
        carol.pinInstead(userUuid = BOB, signatureKey = mallory.signaturePublicKey())

        bobDevice.renew()
        carolDevice.sync()

        assertNotNull(carolDevice.alerts[GROUP])

        assertEquals(Result.Success(Unit), carolDevice.reject())

        assertTrue(carolDevice.group().isLeft)
        assertTrue(carolDevice.alerts.isEmpty())
        assertTrue(GROUP in carolDevice.owedLeaves)
        assertTrue(CAROL !in server.members)
        assertTrue(server.departed.any { it.userUuid == CAROL })
        assertContentEquals(mallory.signaturePublicKey(), carol.pinnedSignatureKey(userUuid = BOB))
    }

    /**
     * Alice found Bob's key not genuine: she removes him with a Commit for the epoch her device stayed
     * in, which the server stores in place of his update. Carol, who took that update, finds Alice's
     * Commit for an epoch her device left and rejoins the group, and reads on with Alice; Bob's device,
     * removed, leaves the group behind.
     */
    @Test
    fun `the creator removes a member whose key they found not genuine and the members who took the reverted Commit rejoin`() =
        runBlocking<Unit> {
            alice.pinInstead(userUuid = BOB, signatureKey = mallory.signaturePublicKey())

            bobDevice.renew()
            aliceDevice.sync()
            carolDevice.sync()

            assertEquals(2L, carolDevice.group().keyGeneration)

            assertEquals(Result.Success(Unit), aliceDevice.reject())

            val replacement = server.replacements.single()

            assertEquals(FIRST_KEY_GENERATION, replacement.replacesEpoch)
            assertEquals(listOf(BOB), replacement.removedMemberUuids)
            assertTrue(aliceDevice.alerts.isEmpty())
            assertEquals(2L, aliceDevice.group().keyGeneration)
            assertEquals(listOf(ALICE, CAROL), server.members)
            assertContentEquals(mallory.signaturePublicKey(), alice.pinnedSignatureKey(userUuid = BOB))

            // Carol's device took the update the server reverted: it rejoins.
            assertNull(carolDevice.sync().failure)
            assertNull(carolDevice.group().mlsGroupId)
            assertEquals(FIRST_KEY_GENERATION, carolDevice.group().keyGeneration)
            assertTrue(carolDevice.keys.keys.all { it <= FIRST_KEY_GENERATION })
            assertTrue(CAROL in server.requests)

            assertNull(aliceDevice.sync().failure)
            assertNull(carolDevice.sync().failure)

            val rejoined = assertNotNull(carolDevice.group().mlsGroupId)

            assertEquals(3L, carol.rosterOf(mlsGroupId = rejoined).epoch)
            assertEquals(setOf(ALICE, CAROL), carol.rosterOf(mlsGroupId = rejoined).memberUuids.toSet())

            assertNull(aliceDevice.sync().failure)
            assertEquals(3L, aliceDevice.group().keyGeneration)
            assertContentEquals(aliceDevice.group().groupKey, carolDevice.group().groupKey)

            aliceDevice.post(text = "after Bob's removal")
            assertNull(carolDevice.sync().failure)
            assertTrue(server.messagesTo(CAROL).isEmpty())

            // Bob's device applied his own update, and is told of his removal no other way.
            val bobPass = bobDevice.sync()

            assertTrue(bobDevice.group().isLeft)
            assertEquals(listOf(GROUP), bobPass.removed.map { it.groupUuid })
        }

    /** A Commit this device took, handed back as its acknowledgement was lost, is no replacement. */
    @Test
    fun `a Commit handed back after its acknowledgement was lost is not taken for a replacement`() = runBlocking<Unit> {
        bobDevice.renew()

        val update = server.messagesTo(CAROL).single()

        carolDevice.losesAcknowledgements = true
        carolDevice.sync()
        carolDevice.losesAcknowledgements = false

        assertEquals(listOf(update.uuid), server.messagesTo(CAROL).map { it.uuid })

        assertNull(carolDevice.sync().failure)
        assertNotNull(carolDevice.group().mlsGroupId)
        assertEquals(2L, carolDevice.group().keyGeneration)
        assertTrue(server.messagesTo(CAROL).isEmpty())
        assertTrue(server.requests.isEmpty())
    }

    /** Alice adds Dave to the group, apart from her device's sync, his device standing nowhere. */
    private suspend fun aliceSeatsDave() {
        val added = alice.addMembersTo(
            mlsGroupId = creation.mlsGroupId,
            invitees = listOf(dave.inviteeKeyPackage()),
            welcomePayload = welcomePayloadOf(profileKeys = emptyMap()),
        )

        alice.applyPendingCommitIn(mlsGroupId = creation.mlsGroupId, groupUuid = GROUP)

        server.seats(userUuid = DAVE, commit = added.commit)
    }

    /** Has [client] join Alice's group from its Welcome, pinning her, and returns their copy of it. */
    private fun joined(client: MlsClient): ByteArray {
        client.pinIdentity(userUuid = ALICE, signatureKey = alice.signaturePublicKey())

        return client.joinGroup(
            welcome = creation.welcome,
            expectedGroupUuid = GROUP,
            expectedMembers = listOf(ALICE, BOB, CAROL) - client.userUuid(),
            pinMembers = false,
        ).mlsGroupId
    }

    /**
     * The server as the API holds a group: its current members, those departed, its epoch, the
     * messages it stores for each member, every Commit for the epoch it is at alone, those the owner
     * replaced undone, the requests for a GroupInfo and the GroupInfos of the epoch it is in.
     */
    private inner class Server {
        val members = mutableListOf(ALICE, BOB, CAROL)
        val departed = mutableListOf<DepartedMemberDto>()
        var generation = FIRST_KEY_GENERATION

        /** Who asks for a GroupInfo now, and every request taken, in order. */
        val requests = mutableSetOf<String>()
        val requested = mutableListOf<String>()

        /** The GroupInfos of the epoch the group is in, by who published them. */
        val groupInfos = linkedMapOf<String, ByteArray>()

        val replacements = mutableListOf<ReplaceGroupCommitBody>()
        val links = mutableListOf<GroupKeyLinkDto>()

        private val nonces = mutableSetOf<String>()
        private val queues = mutableMapOf<String, MutableList<GroupMessageDto>>()
        private val keyCopies = mutableMapOf<String, ServerKeyCopies>()

        /** Every Commit stored, by the epoch it was built in, and the message holding it. */
        private val commits = mutableListOf<Pair<Long, String>>()
        private var messageCount = 0

        fun keyCopiesOf(userUuid: String) = keyCopies.getOrPut(userUuid) { ServerKeyCopies() }

        fun waitingFor(userUuid: String) = queues.getOrPut(userUuid) { mutableListOf() }

        fun messagesTo(userUuid: String): List<GroupMessageDto> = waitingFor(userUuid).toList()

        /** Stores [message], an application message from [senderUuid], for every current member but them. */
        fun posts(message: ByteArray, senderUuid: String) {
            val uuid = "m${++messageCount}"

            (members - senderUuid).forEach { userUuid ->
                waitingFor(userUuid) += groupMessageOf(uuid = uuid, senderUuid = senderUuid, message = message)
            }
        }

        /** Stores [commit] from [senderUuid] for every current member but them, one epoch further. */
        fun stores(commit: ByteArray, senderUuid: String, departedMemberUuids: List<String>) {
            val uuid = "m${++messageCount}"

            commits += generation to uuid
            generation += 1
            groupInfos.clear()

            (members - senderUuid).forEach { userUuid ->
                waitingFor(userUuid) += groupMessageOf(
                    uuid = uuid,
                    senderUuid = senderUuid,
                    message = commit,
                    departedMemberUuids = departedMemberUuids,
                )
            }
        }

        /** Alice's Commit adding [userUuid], stored for the members it finds, as an addition is. */
        fun seats(userUuid: String, commit: ByteArray) {
            stores(commit = commit, senderUuid = ALICE, departedMemberUuids = emptyList())
            members += userUuid
        }

        fun selfUpdate(senderUuid: String, body: SelfUpdateBody): GroupMembershipAnswer =
            taken(senderUuid, body.nonce, body.commitMessage, body.previousKey, body.keyCopy) {
                stores(commit = Base64.Default.decode(body.commitMessage), senderUuid = senderUuid, departedMemberUuids = emptyList())

                GroupMembershipAnswer.Made
            }

        fun rejoin(senderUuid: String, body: RejoinGroupBody): GroupMembershipAnswer =
            taken(senderUuid, body.nonce, body.commitMessage, body.previousKey, body.keyCopy) {
                waitingFor(senderUuid).clear()
                stores(commit = Base64.Default.decode(body.commitMessage), senderUuid = senderUuid, departedMemberUuids = emptyList())
                requests -= senderUuid

                GroupMembershipAnswer.Made
            }

        fun removeDeparted(senderUuid: String, body: RemoveDepartedMembersBody): GroupMembershipAnswer =
            taken(senderUuid, body.nonce, body.commitMessage, body.previousKey, body.keyCopy) {
                stores(
                    commit = Base64.Default.decode(body.commitMessage),
                    senderUuid = senderUuid,
                    departedMemberUuids = body.removedMemberUuids,
                )
                departed.removeAll { it.userUuid in body.removedMemberUuids }

                GroupMembershipAnswer.Made
            }

        /**
         * The owner's replacement: every Commit from the epoch it names on undone, its message dropped
         * for whoever has yet to fetch it, the group back at that epoch, and the owner's stored in
         * their place, for every current member, those it removes included.
         */
        fun replace(senderUuid: String, body: ReplaceGroupCommitBody): GroupMembershipAnswer {
            replacements += body

            val reverted = commits.filter { it.first >= body.replacesEpoch }.map { it.second }.toSet()

            queues.values.forEach { queue -> queue.removeAll { it.uuid in reverted } }
            commits.removeAll { it.second in reverted }
            generation = body.replacesEpoch
            groupInfos.clear()

            return taken(senderUuid, body.nonce, body.commitMessage, body.previousKey, body.keyCopy) {
                stores(commit = Base64.Default.decode(body.commitMessage), senderUuid = senderUuid, departedMemberUuids = emptyList())
                members -= body.removedMemberUuids.toSet()
                requests -= body.removedMemberUuids.toSet()

                GroupMembershipAnswer.Made
            }
        }

        /** `DELETE /groups/{group_uuid}/membership`: [userUuid] departs. */
        fun leave(userUuid: String): GroupLeaveAnswer {
            members -= userUuid
            departed += DepartedMemberDto(userUuid = userUuid, leftAt = "2027-01-15T08:00:00.000Z")
            requests -= userUuid
            groupInfos -= userUuid

            return GroupLeaveAnswer.Left
        }

        private fun taken(
            senderUuid: String,
            nonce: String,
            commitMessage: String,
            previousKey: EncryptedFieldDto?,
            keyCopy: EncryptedFieldDto,
            take: () -> GroupMembershipAnswer,
        ): GroupMembershipAnswer {
            if (senderUuid !in members) return GroupMembershipAnswer.Failed(error = NetworkError.NOT_FOUND)

            if (nonce in nonces) return GroupMembershipAnswer.AlreadyMade

            if (commitEpochOf(Base64.Default.decode(commitMessage)) != generation) {
                return GroupMembershipAnswer.KeyGenerationNotCurrent(keyGeneration = generation)
            }

            val answer = take()

            if (answer != GroupMembershipAnswer.Made) return answer

            nonces += nonce
            previousKey?.let { links += GroupKeyLinkDto(generation = generation, publisherUuid = senderUuid, previousKey = it) }
            keyCopiesOf(senderUuid).copies[GROUP] = keyCopy
            keyCopiesOf(senderUuid).generations[GROUP] = generation

            return answer
        }

        fun requestRejoin(userUuid: String): EmptyResult<NetworkError> {
            if (userUuid !in members) return Result.Error(NetworkError.NOT_FOUND)

            requests += userUuid
            requested += userUuid

            return Result.Success(Unit)
        }

        fun groupInfos(userUuid: String): Result<List<GroupInfoPublisherDto>, NetworkError> {
            if (userUuid !in members) return Result.Error(NetworkError.NOT_FOUND)

            return Result.Success(groupInfos.keys.map { GroupInfoPublisherDto(publisherUuid = it, epoch = generation) })
        }

        fun groupInfoOf(userUuid: String, publisherUuid: String): Result<GroupInfoDto, NetworkError> {
            if (userUuid !in members) return Result.Error(NetworkError.NOT_FOUND)

            val groupInfo = groupInfos[publisherUuid] ?: return Result.Error(NetworkError.NOT_FOUND)

            return Result.Success(
                GroupInfoDto(publisherUuid = publisherUuid, epoch = generation, groupInfo = Base64.Default.encode(groupInfo)),
            )
        }

        /** A GroupInfo of the group's epoch, kept while somebody else asks for one, as the API does. */
        fun publish(userUuid: String, groupInfo: ByteArray): EmptyResult<NetworkError> {
            if (userUuid !in members) return Result.Error(NetworkError.NOT_FOUND)

            if ((requests - userUuid).isEmpty()) return Result.Success(Unit)

            groupInfos -= userUuid
            groupInfos[userUuid] = groupInfo

            return Result.Success(Unit)
        }

        fun links(userUuid: String): Result<List<GroupKeyLinkDto>, NetworkError> =
            if (userUuid in members) Result.Success(links.sortedBy { it.generation }) else Result.Error(NetworkError.NOT_FOUND)

        fun publishLink(userUuid: String, generation: Long, previousKey: EncryptedFieldDto): EmptyResult<NetworkError> {
            if (userUuid !in members) return Result.Error(NetworkError.NOT_FOUND)

            if (links.none { it.generation == generation && it.publisherUuid == userUuid }) {
                links += GroupKeyLinkDto(generation = generation, publisherUuid = userUuid, previousKey = previousKey)
            }

            return Result.Success(Unit)
        }

        fun listing(userUuid: String): List<GroupDto> {
            if (userUuid !in members) return emptyList()

            val listed = listedGroupOf(
                uuid = GROUP,
                ownerUuid = ALICE,
                version = version,
                memberUuids = members.toList(),
                keyGeneration = generation,
                departed = departed.toList(),
            ).copy(groupInfoWanted = (requests - userUuid).isNotEmpty() && userUuid !in groupInfos)

            return listOf(keyCopiesOf(userUuid).listing(listed))
        }
    }

    /**
     * One member's device, holding the group as joined, its MLS state in [mlsGroupId], with the
     * group sync, changer, sender, rejoiner, leaver and key-change alerts every device runs, its pins
     * changed in the library as [MlsIdentityRepository.repin][mls.MlsIdentityRepository.repin] does.
     */
    private inner class Device(val client: MlsClient, val userUuid: String, mlsGroupId: ByteArray) {
        val groups = mutableMapOf(GROUP to heldGroup(mlsGroupId = mlsGroupId, groupKey = firstKey))
        val members = mutableMapOf(GROUP to server.members.map { memberOf(it) })
        val keys = mutableMapOf(FIRST_KEY_GENERATION to GroupKeyEntity(groupUuid = GROUP, generation = FIRST_KEY_GENERATION, groupKey = firstKey))
        val signatureKeys = mutableMapOf<String, ByteArray>()

        val pending = mutableMapOf<String, PendingMembershipChangeEntity>()
        val outdated = mutableMapOf<String, PendingMembershipChangeEntity>()

        val resends = ResendsBooked()
        val keyCopies = server.keyCopiesOf(userUuid)
        private val groupKeyCopies = keyCopies.groupKeyCopies(groups)

        val alerts = mutableMapOf<String, GroupKeyAlertEntity>()
        val confirmations = mutableMapOf<String, RejoinConfirmationEntity>()
        val owedLeaves = mutableSetOf<String>()
        val floors = InMemoryRejoinFloorStore()

        /** Every pin changed, and every vault pin replaced, see [GroupKeyAlerts.confirm]. */
        val repinned = mutableListOf<Pair<String, ByteArray>>()
        val vaultRepins = mutableListOf<Triple<String, ByteArray, ByteArray>>()

        /** Whether the server takes no acknowledgement, which goes as a request whose answer is lost. */
        var losesAcknowledgements = false

        init {
            keyCopies.copies[GROUP] = keyCopies.copyOf(groupKey = firstKey, sealedFor = GROUP, keyGeneration = FIRST_KEY_GENERATION)
            keyCopies.generations[GROUP] = FIRST_KEY_GENERATION
        }

        private val sender = GroupMembershipSender(
            addMembers = { _, _ -> error("Nobody adds anybody through a device here.") },
            removeMembers = { _, _ -> error("Nobody removes anybody by hand here.") },
            removeDeparted = { _, body -> server.removeDeparted(senderUuid = userUuid, body = body) },
            replaceCommit = { _, body -> server.replace(senderUuid = userUuid, body = body) },
            rejoin = { _, body -> server.rejoin(senderUuid = userUuid, body = body) },
            selfUpdate = { _, body -> server.selfUpdate(senderUuid = userUuid, body = body) },
            group = { groups[it] },
            listPending = { pending.values + outdated.values },
            dropPending = { pending.remove(it) },
            markOutdated = { groupUuid ->
                outdated[groupUuid] = checkNotNull(pending.remove(groupUuid)).copy(isOutdated = true)
            },
            dropOutdated = { outdated.remove(it) },
            forgetRejoin = { groupUuid ->
                groups[groupUuid] = groups.getValue(groupUuid).with(mlsGroupId = null)
                pending.remove(groupUuid)
                confirmations.remove(groupUuid)
            },
            replaceMembers = { groupUuid, groupMembers -> members[groupUuid] = groupMembers },
            recordSignatureKeys = ::record,
            rebuildWakeList = {},
            takeCommittedKey = { key, _ ->
                keys[key.generation] = key
                groups[key.groupUuid] = groups.getValue(key.groupUuid).with(key = key)
                pending.remove(key.groupUuid)
            },
            client = { Result.Success(client) },
            receiveAccountDeletions = {},
            resendScheduler = resends,
        )

        private val changer: GroupMembershipChanger = GroupMembershipChanger(
            userUuid = { userUuid },
            restoreContacts = { Result.Success(Unit) },
            contacts = { listOf(ALICE, BOB, CAROL) - userUuid },
            blocked = { emptyList() },
            client = { Result.Success(client) },
            keyCopySealer = keyCopies::readSealer,
            consumeKeyPackage = { error("Nobody adds anybody through a device here.") },
            group = { groups[it] },
            hasPendingChange = { it in pending || it in outdated },
            hasKeyAlert = { it in alerts },
            savePending = { change -> pending[change.groupUuid] = change },
            outdatedChanges = { outdated.values.toList() },
            dropOutdated = { outdated.remove(it) },
            bookResend = sender::bookResend,
            send = sender::send,
            ownProfileKey = { null },
            contactProfileKey = { null },
            learnedProfileKey = { null },
            oweProfileKey = {},
            syncGroups = { groupSync.sync(contactsTakenIn = false) },
        )

        private val rejoinFloors = RejoinFloors(
            store = floors,
            userUuid = { userUuid },
            groups = { groups.values.toList() },
            memberUuidsOf = { groupUuid -> members[groupUuid].orEmpty().map { it.userUuid } },
            signedMemberUuidsOf = { signatureKeys.keys.toList() },
            pendingRejoins = { pending.values.filter { it.kind == MembershipChangeKind.REJOIN }.mapTo(HashSet()) { it.groupUuid } },
        )

        private val rejoiner = GroupRejoiner(
            client = { Result.Success(client) },
            keyCopySealer = keyCopies::readSealer,
            memberProfileBook = { Result.Success(MemberProfileBook.EMPTY) },
            rejoinFloorOf = rejoinFloors::of,
            groupsMissingSignatureKeys = { emptyList() },
            recordSignatureKeys = ::record,
            storedGroups = { groups.values.toList() },
            group = { groups[it] },
            hasPendingChange = { it in pending || it in outdated },
            isAwaitingConfirmation = { it in confirmations },
            listGroupInfos = { server.groupInfos(userUuid = userUuid) },
            groupInfoOf = { _, publisherUuid -> server.groupInfoOf(userUuid = userUuid, publisherUuid = publisherUuid) },
            publishGroupInfo = { _, groupInfo -> server.publish(userUuid = userUuid, groupInfo = groupInfo) },
            saveRejoin = { mlsGroupId, change, confirmation ->
                groups[change.groupUuid] = groups.getValue(change.groupUuid).with(mlsGroupId = mlsGroupId)
                pending[change.groupUuid] = change
                confirmations[change.groupUuid] = confirmation
            },
            bookResend = sender::bookResend,
            send = sender::send,
        )

        private val keyLinks = GroupKeyLinks(
            keysOwingLinks = {
                keys.values.filter { key ->
                    key.isLinkOwed && key.groupUuid !in confirmations &&
                        groups[key.groupUuid]?.let { !it.isLeft && it.mlsGroupId != null } == true
                }
            },
            heldKeys = { groupUuid -> keys.values.filter { it.groupUuid == groupUuid } },
            keyLinks = { server.links(userUuid = userUuid) },
            publishKeyLink = { _, generation, previousKey ->
                server.publishLink(userUuid = userUuid, generation = generation, previousKey = previousKey)
            },
            markLinkSeen = { _, generation -> keys[generation] = keys.getValue(generation).linkSeen() },
        )

        private val groupSync: GroupSync = GroupSync(
            userUuid = { userUuid },
            resendPending = { Result.Success(Unit) },
            resendMembershipChanges = sender::resendPending,
            openKeyCopies = { Result.Success(emptyMap()) },
            putUpKeyCopies = groupKeyCopies::putUp,
            restoreContacts = { Result.Success(Unit) },
            listGroups = { Result.Success(server.listing(userUuid = userUuid)) },
            storedGroups = { groups.values.toList() },
            declinedGroups = { emptyList() },
            listMessages = { Result.Success(ListGroupMessagesResponse(messages = server.messagesTo(userUuid))) },
            acknowledge = { _, messageUuids ->
                if (losesAcknowledgements) {
                    Result.Error(NetworkError.REQUEST_TIMEOUT)
                } else {
                    server.waitingFor(userUuid).removeAll { it.uuid in messageUuids }
                    Result.Success(Unit)
                }
            },
            leave = { error("Nobody declines anything here.") },
            keyLinks = { server.links(userUuid = userUuid) },
            isUnblockedContact = { true },
            client = { Result.Success(client) },
            save = { _, _, _, _ -> error("Nobody joins anything here.") },
            memberUuidsOf = { groupUuid -> members[groupUuid].orEmpty().map { it.userUuid } },
            replaceMembers = { groupUuid, groupMembers -> members[groupUuid] = groupMembers },
            recordSignatureKeys = ::record,
            takeKeys = { groupUuid, taken ->
                taken.forEach { keys[it.generation] = it }

                val newest = taken.maxBy { it.generation }
                val held = groups.getValue(groupUuid)

                if (newest.generation > held.keyGeneration) groups[groupUuid] = held.with(key = newest)
            },
            updateInformation = { _, _ -> error("Nobody edits anything here.") },
            markLeft = { groupUuid -> groups[groupUuid] = groups.getValue(groupUuid).with(isLeft = true) },
            recordDeclined = { error("Nobody declines anything here.") },
            forgetDeclined = { error("Nobody declines anything here.") },
            setAwaitingOwner = { groupUuid, isAwaitingOwner ->
                groups[groupUuid] = groups.getValue(groupUuid).with(isAwaitingOwner = isAwaitingOwner)
            },
            removeDeparted = changer::removeDepartedUnderGroupsLock,
            replaceRefused = changer::replaceUnderGroupsLock,
            remakeOutdated = changer::remakeOutdatedUnderGroupsLock,
            settleUnlisted = sender::settleUnlisted,
            keyOf = { _, _, _ -> error("Nobody edits anything here.") },
            checkKeyLinks = keyLinks::check,
            requestRejoin = { server.requestRejoin(userUuid = userUuid) },
            rejoinRestored = rejoiner::rejoinUnderGroupsLock,
            publishGroupInfos = rejoiner::publishUnderGroupsLock,
            recordMissingSignatureKeys = rejoiner::recordMissingSignatureKeys,
            fullName = { null },
            fullNameEvenIfHidden = { null },
            hasPendingChange = { it in pending },
            hasPendingCreation = { false },
            markDeleted = { error("Nobody deletes a group here.") },
            isBlocked = { false },
            setHandedProfileKey = { _, _ -> },
            rejoinConfirmation = { confirmations[it] },
            confirmRejoin = { confirmations -= it },
            takeOwnerKey = { _, _, _, _ -> },
            fillGap = { _, _ -> },
            restoreMemberProfiles = { Result.Success(Unit) },
            readMemberNames = { Result.Success(Unit) },
            backUpMemberProfiles = { Result.Success(Unit) },
            handOutProfileKey = { Result.Success(Unit) },
            keyAlertedGroups = { alerts.keys.toList() },
            recordKeyAlert = { alert -> (alert.groupUuid !in alerts).also { if (it) alerts[alert.groupUuid] = alert } },
            takenCommit = { _, generation -> keys[generation] },
            keepRejoinFloor = rejoinFloors::keepFor,
            forgetReplacedBranch = { groupUuid, epoch ->
                keys.keys.removeAll { it > epoch }
                groups[groupUuid] = groups.getValue(groupUuid).with(key = keys.getValue(epoch), mlsGroupId = null)
            },
            rebuildWakeList = {},
            now = { 0L },
            resendScheduler = resends,
        )

        private val leaver = GroupLeaver(
            userUuid = { userUuid },
            group = { groups[it] },
            markLeftAndOweLeave = { groupUuid ->
                groups[groupUuid] = groups.getValue(groupUuid).with(isLeft = true)
                owedLeaves += groupUuid
            },
            rebuildWakeList = {},
            client = { Result.Success(client) },
            deleteKeyCopy = { Result.Success(Unit) },
            sendLeave = { server.leave(userUuid = userUuid) },
            forgetOwedLeave = {},
            resendScheduler = resends,
        )

        private val keyAlerts = GroupKeyAlerts(
            userUuid = { userUuid },
            alert = { alerts[it] },
            alertAsFlow = { flowOf(alerts[it]) },
            deleteAlert = { alerts.remove(it) },
            group = { groups[it] },
            displayName = { flowOf(null) },
            verifiedSafetyNumber = { null },
            client = { Result.Success(client) },
            repin = { peerUuid, signatureKey ->
                val cleared = client.pinnedSignatureKey(userUuid = peerUuid)

                client.clearIdentityPin(userUuid = peerUuid)
                client.pinIdentity(userUuid = peerUuid, signatureKey = signatureKey)
                repinned += peerUuid to signatureKey

                Result.Success(cleared)
            },
            repinInVault = { peerUuid, cleared, pinned ->
                vaultRepins += Triple(peerUuid, cleared, pinned)
                Result.Success(Unit)
            },
            listGroups = { Result.Success(server.listing(userUuid = userUuid)) },
            listGroupInfos = { server.groupInfos(userUuid = userUuid) },
            groupInfoOf = { _, publisherUuid -> server.groupInfoOf(userUuid = userUuid, publisherUuid = publisherUuid) },
            requestRejoin = { server.requestRejoin(userUuid = userUuid) },
            keepRejoinFloor = rejoinFloors::keepFor,
            forgetForRejoin = { groupUuid ->
                groups[groupUuid] = groups.getValue(groupUuid).with(mlsGroupId = null)
                pending.remove(groupUuid)
                alerts.remove(groupUuid)
            },
            leave = leaver::leave,
            removeMember = changer::replaceUnderGroupsLock,
        )

        suspend fun sync(): GroupSyncPass = groupSync.sync(contactsTakenIn = true)

        /** Renews the user's leaf in the group, as the sync does once it is due. */
        suspend fun renew() {
            assertEquals(
                Result.Success(MembershipChangeOutcome.MADE),
                withGroupsLock { changer.renewLeafUnderGroupsLock(groupUuid = GROUP) },
            )
        }

        suspend fun remove(userUuid: String) = changer.remove(groupUuid = GROUP, userUuids = setOf(userUuid))

        suspend fun keyToVerify(): KeyToVerify =
            assertIs<Result.Success<KeyToVerify>>(keyAlerts.keyToVerify(groupUuid = GROUP)).data

        suspend fun confirm(safetyNumber: String) = keyAlerts.confirm(groupUuid = GROUP, safetyNumber = safetyNumber)

        suspend fun reject() = keyAlerts.reject(groupUuid = GROUP)

        /** Posts [text] into the group, as a member's device does. */
        suspend fun post(text: String) {
            val mlsGroupId = checkNotNull(group().mlsGroupId)

            server.posts(
                message = client.encryptApplicationMessage(mlsGroupId = mlsGroupId, payload = text.encodeToByteArray()),
                senderUuid = userUuid,
            )
        }

        fun group() = groups.getValue(GROUP)

        private fun record(recorded: List<GroupMemberSignatureKeyEntity>) {
            recorded.forEach { signatureKeys[it.userUuid] = it.signatureKey }
        }
    }
}

/** Has this client pin [signatureKey] for [userUuid] in place of whatever it pinned for them. */
private fun MlsClient.pinInstead(userUuid: String, signatureKey: ByteArray) {
    clearIdentityPin(userUuid = userUuid)
    pinIdentity(userUuid = userUuid, signatureKey = signatureKey)
}

private fun heldGroup(mlsGroupId: ByteArray, groupKey: ByteArray) = GroupEntity(
    uuid = GROUP,
    title = FIELDS.title,
    description = FIELDS.description,
    currency = FIELDS.currency,
    infoRevision = FIRST_GROUP_REVISION,
    ownerUuid = ALICE,
    mlsGroupId = mlsGroupId,
    groupKey = groupKey,
    keyGeneration = FIRST_KEY_GENERATION,
    isBackedUp = true,
    isLeft = false,
    handedProfileKeyHash = null,
)

private fun memberOf(userUuid: String) = GroupMemberEntity(userUuid = userUuid, groupUuid = GROUP, isAdmin = userUuid == ALICE)

private fun GroupEntity.with(
    key: GroupKeyEntity? = null,
    mlsGroupId: ByteArray? = this.mlsGroupId,
    isAwaitingOwner: Boolean = this.isAwaitingOwner,
    isLeft: Boolean = this.isLeft,
) = GroupEntity(
    uuid = uuid,
    title = title,
    description = description,
    currency = currency,
    infoRevision = infoRevision,
    ownerUuid = ownerUuid,
    mlsGroupId = mlsGroupId,
    groupKey = key?.groupKey ?: groupKey,
    keyGeneration = key?.generation ?: keyGeneration,
    isBackedUp = isBackedUp,
    isLeft = isLeft,
    handedProfileKeyHash = handedProfileKeyHash,
    isAwaitingOwner = isAwaitingOwner,
)

private fun GroupKeyEntity.linkSeen() = GroupKeyEntity(
    groupUuid = groupUuid,
    generation = generation,
    groupKey = groupKey,
    isRecovered = isRecovered,
    commitMessageUuid = commitMessageUuid,
    isOwnCommit = isOwnCommit,
)
