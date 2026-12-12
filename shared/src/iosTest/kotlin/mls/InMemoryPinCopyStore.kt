package mls

/** A [PinCopyStore] in memory, by user UUID. */
class InMemoryPinCopyStore : PinCopyStore {

    val copies = mutableMapOf<String, Map<String, ByteArray>>()

    override suspend fun read(userUuid: String): Map<String, ByteArray> = copies[userUuid].orEmpty()

    override suspend fun write(userUuid: String, pins: Map<String, ByteArray>) {
        copies[userUuid] = pins
    }

    override fun clear(userUuid: String) {
        copies -= userUuid
    }
}
