package mls

/**
 * The user UUID of the member who signed [groupInfo], an MLS GroupInfo message, as the leaf its
 * signer index points at in its own ratchet tree names them, or null when it is no such message.
 *
 * Read with nothing checked: what a rejoin is built from is checked by the library first, its
 * signature against that very leaf, see [rejoinGroupOf], and this only tells the host whose word the
 * group it rejoined is, which the library does not, see [group.GroupRejoiner]. Never the server's
 * word for who published it, which is whatever the server says.
 *
 * RFC 9420, §6, §12.4.3 and §12.4.3.3, as mls-rs writes them: the protocol version and the wire
 * format, `mls_group_info` being 4, as 16-bit integers; the group context, its version and cipher
 * suite as 16-bit integers, its group id, epoch as a 64-bit integer, tree hash, confirmed transcript
 * hash and extensions; then the GroupInfo's extensions, its confirmation tag and the signer's leaf
 * index as a 32-bit integer. Among the extensions, `ratchet_tree`, 2, holds the tree as a vector of
 * optional nodes, a present one marked 1, then its type, 1 for a leaf, the node of leaf `n` being
 * `2n`. A leaf holds its encryption key, its signature key, its credential, a type as a 16-bit
 * integer and a vector, `basic` holding the UUID, its capabilities as five vectors, its source,
 * a key package's carrying two 64-bit integers and a Commit's a vector, its extensions and its
 * signature. A parent holds its encryption key, its parent hash and its unmerged leaves. Every vector
 * is prefixed with its length in bytes, as for [commitEpochOf]. All big-endian.
 */
internal fun groupInfoSignerOf(groupInfo: ByteArray): String? {
    val message = TlsReader(groupInfo)

    if (message.number(2) != MLS_10 || message.number(2) != GROUP_INFO) return null

    // The group context.
    message.number(2) ?: return null
    message.number(2) ?: return null
    message.vector() ?: return null
    message.number(8) ?: return null
    repeat(3) { message.vector() ?: return null }

    val extensions = message.vector()?.let(::TlsReader) ?: return null

    message.vector() ?: return null

    val signer = message.number(4) ?: return null

    var tree: TlsReader? = null

    while (!extensions.isAtEnd) {
        val type = extensions.number(2) ?: return null
        val data = extensions.vector() ?: return null

        if (type == RATCHET_TREE) tree = TlsReader(data).vector()?.let(::TlsReader)
    }

    val nodes = tree ?: return null
    var index = 0L

    while (!nodes.isAtEnd) {
        val isPresent = when (nodes.number(1)) {
            0L -> false
            1L -> true
            else -> return null
        }

        if (isPresent) {
            when (nodes.number(1)) {
                LEAF -> {
                    val userUuid = nodes.leafUserUuid() ?: return null

                    if (index == signer * 2) return userUuid
                }

                PARENT -> repeat(3) { nodes.vector() ?: return null }

                else -> return null
            }
        }

        index++
    }

    return null
}

/** Reads a leaf node, see [groupInfoSignerOf], and returns whom its basic credential names. */
private fun TlsReader.leafUserUuid(): String? {
    vector() ?: return null
    vector() ?: return null

    val credentialType = number(2) ?: return null
    val identity = vector() ?: return null

    repeat(5) { vector() ?: return null }

    when (number(1)) {
        KEY_PACKAGE_SOURCE -> {
            number(8) ?: return null
            number(8) ?: return null
        }

        UPDATE_SOURCE -> Unit
        COMMIT_SOURCE -> vector() ?: return null
        else -> return null
    }

    vector() ?: return null
    vector() ?: return null

    return if (credentialType == BASIC_CREDENTIAL) identity.decodeToString() else null
}

/** Reads what [bytes] hold in order, every read returning null past their end, as RFC 9420 writes them. */
internal class TlsReader(private val bytes: ByteArray) {
    private var at = 0

    val isAtEnd: Boolean
        get() = at >= bytes.size

    /** The next [count] bytes as a big-endian number, at most 8 of them. */
    fun number(count: Int): Long? {
        if (at + count > bytes.size) return null

        var number = 0L

        repeat(count) { number = (number shl 8) or (bytes[at + it].toLong() and 0xff) }

        at += count

        return number
    }

    /** The next vector, its length a variable-length integer of one, two or four bytes. */
    fun vector(): ByteArray? {
        val first = number(1) ?: return null

        val length = when (first shr 6) {
            0L -> first and 0x3f
            1L -> ((first and 0x3f) shl 8) or (number(1) ?: return null)
            2L -> ((first and 0x3f) shl 24) or (number(3) ?: return null)
            else -> return null
        }

        if (length > bytes.size - at) return null

        return bytes.copyOfRange(at, at + length.toInt()).also { at += length.toInt() }
    }
}

private const val MLS_10 = 1L
private const val GROUP_INFO = 4L
private const val RATCHET_TREE = 2L
private const val LEAF = 1L
private const val PARENT = 2L
private const val BASIC_CREDENTIAL = 1L
private const val KEY_PACKAGE_SOURCE = 1L
private const val UPDATE_SOURCE = 2L
private const val COMMIT_SOURCE = 3L
