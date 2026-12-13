package mls

/** A [PinCopyStore] in memory, by user UUID. */
class InMemoryPinCopyStore : PinCopyStore {

    val copies = mutableMapOf<String, Map<String, ByteArray>>()

    override suspend fun read(userUuid: String): Map<String, ByteArray> = copies[userUuid].orEmpty()

    override suspend fun write(userUuid: String, pins: Map<String, ByteArray>) {
        copies[userUuid] = pins
    }

    val cleared = mutableMapOf<String, Map<String, List<ByteArray>>>()

    override suspend fun readCleared(userUuid: String): Map<String, List<ByteArray>> = cleared[userUuid].orEmpty()

    override suspend fun writeCleared(userUuid: String, cleared: Map<String, List<ByteArray>>) {
        this.cleared[userUuid] = cleared
    }

    override fun clear(userUuid: String) {
        copies -= userUuid
        cleared -= userUuid
    }
}
