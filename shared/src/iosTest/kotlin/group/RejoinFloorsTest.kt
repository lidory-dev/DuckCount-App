package group

import database.domain.CurrencyCatalog
import database.data.local.entity.GroupEntity
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val USER = "22222222-2222-2222-2222-222222222222"
private const val ALICE = "11111111-1111-1111-1111-111111111111"
private const val BOB = "33333333-3333-3333-3333-333333333333"
private const val CAROL = "44444444-4444-4444-4444-444444444444"
private const val DAVE = "55555555-5555-5555-5555-555555555555"

private const val HELD = "aaaaaaaa-0000-0000-0000-000000000001"
private const val RESTORED = "aaaaaaaa-0000-0000-0000-000000000002"
private const val LEFT = "aaaaaaaa-0000-0000-0000-000000000003"
private const val REJOINING = "aaaaaaaa-0000-0000-0000-000000000004"

/** What [RejoinFloors] keeps of the user's groups as a session ends, from the database then. */
class RejoinFloorsTest {

    private val store = InMemoryRejoinFloorStore()

    private val groups = mutableListOf<GroupEntity>()
    private val members = mutableMapOf<String, List<String>>()
    private val signed = mutableMapOf<String, List<String>>()
    private val pending = mutableSetOf<String>()

    private var userUuid: String? = USER

    private val floors = RejoinFloors(
        store = store,
        userUuid = { userUuid },
        groups = { groups },
        memberUuidsOf = { members[it].orEmpty() },
        signedMemberUuidsOf = { signed[it].orEmpty() },
        pendingRejoins = { pending },
    )

    /** Its tree's members, the epoch it is in, its creator, and whoever a Commit took out. */
    @Test
    fun `a group held keeps its epoch its members and those removed`() = runBlocking<Unit> {
        groups += groupOf(HELD, isHeld = true, keyGeneration = 7)
        members[HELD] = listOf(USER, ALICE, BOB)
        signed[HELD] = listOf(USER, ALICE, BOB, CAROL)

        floors.keep()

        val floor = floors.of(HELD)!!

        assertEquals(7, floor.minEpoch)
        assertEquals(setOf(CAROL), floor.removedMembers)
        assertEquals(setOf(ALICE, BOB), floor.members)
        assertEquals(ALICE, floor.ownerUuid)
    }

    /** One removed at an earlier log-out stays removed, unless a tree holds them again. */
    @Test
    fun `members removed before stay removed until a tree holds them again`() = runBlocking<Unit> {
        store.floors[USER] = mapOf(HELD to RejoinFloor(minEpoch = 9, removedMembers = setOf(CAROL, DAVE)))
        groups += groupOf(HELD, isHeld = true, keyGeneration = 7)
        members[HELD] = listOf(USER, ALICE, DAVE)
        signed[HELD] = listOf(USER, ALICE, DAVE)

        floors.keep()

        val floor = floors.of(HELD)!!

        assertEquals(9, floor.minEpoch)
        assertEquals(setOf(CAROL), floor.removedMembers)
    }

    /**
     * A group brought back and not rejoined, or whose rejoin waits on the server, has no tree of its
     * own: it keeps its floor, raised to the user's copy of its key.
     */
    @Test
    fun `a group not rejoined keeps the floor it had`() = runBlocking<Unit> {
        store.floors[USER] = mapOf(
            RESTORED to RejoinFloor(minEpoch = 3, removedMembers = setOf(CAROL), members = setOf(ALICE), ownerUuid = ALICE),
        )
        groups += groupOf(RESTORED, isHeld = false, keyGeneration = 5)
        groups += groupOf(REJOINING, isHeld = true, keyGeneration = 2)
        pending += REJOINING
        members[RESTORED] = listOf(USER, ALICE, BOB)
        members[REJOINING] = listOf(USER, BOB)

        floors.keep()

        val restored = floors.of(RESTORED)!!

        assertEquals(5, restored.minEpoch)
        assertEquals(setOf(CAROL), restored.removedMembers)
        assertEquals(setOf(ALICE), restored.members)

        val rejoining = floors.of(REJOINING)!!

        assertEquals(2, rejoining.minEpoch)
        assertTrue(rejoining.removedMembers.isEmpty())
        assertNull(rejoining.members)
        assertNull(rejoining.ownerUuid)
    }

    /** No rejoin of a group the user left, nor of one no longer on this device. */
    @Test
    fun `a group left or gone is not kept`() = runBlocking<Unit> {
        store.floors[USER] = mapOf("aaaaaaaa-0000-0000-0000-000000000009" to RejoinFloor(minEpoch = 1, removedMembers = emptySet()))
        groups += groupOf(LEFT, isHeld = true, keyGeneration = 4, isLeft = true)

        floors.keep()

        assertTrue(store.floors.getValue(USER).isEmpty())
    }

    /** The account gone, nothing of it stays. */
    @Test
    fun `a deleted account's floors are forgotten`() = runBlocking<Unit> {
        store.floors[USER] = mapOf(HELD to RejoinFloor(minEpoch = 1, removedMembers = emptySet()))

        floors.forget(userUuid = USER)

        assertNull(floors.of(HELD))
    }

    private fun groupOf(groupUuid: String, isHeld: Boolean, keyGeneration: Long, isLeft: Boolean = false) = GroupEntity(
        uuid = groupUuid,
        title = "Ski trip",
        description = "Chalet and lift passes",
        currency = CurrencyCatalog.defaultCurrency,
        infoRevision = FIRST_GROUP_REVISION,
        ownerUuid = ALICE,
        mlsGroupId = if (isHeld) groupUuid.encodeToByteArray() else null,
        groupKey = ByteArray(32),
        keyGeneration = keyGeneration,
        isBackedUp = true,
        isLeft = isLeft,
        handedProfileKeyHash = null,
    )
}

/** A [RejoinFloorStore] in memory, by user UUID. */
internal class InMemoryRejoinFloorStore : RejoinFloorStore {

    val floors = mutableMapOf<String, Map<String, RejoinFloor>>()

    override suspend fun read(userUuid: String): Map<String, RejoinFloor> = floors[userUuid].orEmpty()

    override suspend fun write(userUuid: String, floors: Map<String, RejoinFloor>) {
        this.floors[userUuid] = floors
    }

    override fun clear(userUuid: String) {
        floors -= userUuid
    }
}
