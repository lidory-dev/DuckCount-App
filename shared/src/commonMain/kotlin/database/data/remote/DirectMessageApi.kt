package database.data.remote

import io.ktor.client.plugins.timeout
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.Headers
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import networking.CURSOR_QUERY
import networking.DuckCountClient
import networking.DuckCountRoutes
import networking.LARGE_BODY_TIMEOUT_MILLIS
import networking.ListingPage
import networking.readWholeListing
import networking.retryAfterSeconds
import util.Error
import util.NetworkError
import util.Result
import util.map

/**
 * The most message UUIDs one acknowledgement may carry. The server refuses a larger batch
 * with a `400`.
 */
const val MAX_ACKNOWLEDGEMENT_BATCH = 100

/**
 * The header a `429` from `POST /messages` names the limit that refused the message in, see
 * [MessageLimitScope].
 */
private const val RATE_LIMIT_SCOPE_HEADER = "X-Rate-Limit-Scope"

/** What [ChannelCommitsStateResponse.channelCommits] reads while the server takes no Commit to a channel. */
private const val CHANNEL_COMMITS_CLOSED = "closed"

private val refusalJson = Json { ignoreUnknownKeys = true }

/**
 * The longest [SendDirectMessageBody.ciphertext] sent within the 5 s every request gets, which
 * moves it on a connection of some 105 kbit/s. Past it, and only past it, a send gets
 * [LARGE_BODY_TIMEOUT_MILLIS], see [sendTimeoutMillisOf].
 *
 * Only a share of the keys to many one-time expenses is longer, up to some 160 KB, see
 * `expense.ExpenseKeyShare`. Every other message is far shorter, a share of the one key to an
 * expense of a hundred beneficiaries some 14 KB with the Welcome to the channel included, and is
 * often sent while the user waits, as each share of a new expense is: over a connection that
 * stalls, the long timeout would hold them for a minute per recipient.
 */
internal const val LARGE_DIRECT_MESSAGE_LENGTH = 64 * 1024

/**
 * How long sending [body] is given: [LARGE_BODY_TIMEOUT_MILLIS] past
 * [LARGE_DIRECT_MESSAGE_LENGTH], or null for the 5 s every request gets.
 */
internal fun sendTimeoutMillisOf(body: SendDirectMessageBody): Long? =
    LARGE_BODY_TIMEOUT_MILLIS.takeIf { body.ciphertext.length > LARGE_DIRECT_MESSAGE_LENGTH }

/**
 * Remote data source for the caller's direct messages.
 *
 * The channel two users talk over outside of any group the server knows about, keyed by
 * recipient. Reading and acknowledging only ever reach the caller's own messages, and a
 * message the caller sends always goes out under their own UUID.
 */
class DirectMessageApi(
    private val client: DuckCountClient,
) {
    /**
     * Every message waiting for the caller, oldest first, read a page at a time, see
     * [getDirectMessagesPage], or the first failure and none of them, see [readWholeListing].
     * Each stays until acknowledged.
     */
    suspend fun getDirectMessages(): Result<ListDirectMessagesResponse, NetworkError> =
        readWholeListing { cursor ->
            getDirectMessagesPage(cursor = cursor).map { page ->
                ListingPage(items = page.messages, nextCursor = page.nextCursor)
            }
        }.map { messages -> ListDirectMessagesResponse(messages = messages) }

    /**
     * The page of the messages waiting for the caller that [cursor], the `next_cursor` of the page
     * before, starts, or the first page with no cursor: at most a hundred messages and 1 MiB of
     * them, one at least, which is why each page gets [LARGE_BODY_TIMEOUT_MILLIS].
     */
    suspend fun getDirectMessagesPage(cursor: String?): Result<ListDirectMessagesResponse, NetworkError> =
        client.execute {
            client.httpClient.get(urlString = DuckCountRoutes.Message.MESSAGES) {
                timeout { requestTimeoutMillis = LARGE_BODY_TIMEOUT_MILLIS }
                cursor?.let { parameter(key = CURSOR_QUERY, value = it) }
            }
        }

    /**
     * Sends a message to [SendDirectMessageBody.recipientUserUuid].
     *
     * A recipient who deleted their account is a `410`, see
     * [SendDirectMessageError.RecipientDeleted]. A `404` is a recipient the server knows nothing
     * of, or the proxy in front of the API, which answers one for every route while the API is
     * being redeployed, and comes back as [NetworkError.NOT_FOUND], like any other refusal.
     * Sending is limited twice over, for what the caller sends this recipient and for what they
     * send everybody together, and a `429` says which of the two refused the message and when it
     * lets one through again, see [SendDirectMessageError.RateLimited].
     *
     * Given [LARGE_BODY_TIMEOUT_MILLIS] when it is long, see [sendTimeoutMillisOf]: the server takes
     * up to 256 KiB of ciphertext, and a share of the keys to one-time expenses takes some 160 KB of
     * it at most, see `expense.ExpenseKeyShare`, the Welcome to the channel it may carry included.
     */
    suspend fun sendDirectMessage(body: SendDirectMessageBody): Result<Unit, SendDirectMessageError> {
        // Read off the response as it comes back, a NetworkError having no room for it.
        var refusal: SendDirectMessageError? = null

        val sent = post(body = body) { response ->
            refusal = refusalOf(status = response.status, headers = response.headers)
        }

        return when (sent) {
            is Result.Success -> Result.Success(Unit)
            is Result.Error -> Result.Error(refusal ?: SendDirectMessageError.Network(sent.error))
        }
    }

    /**
     * Sends [SendDirectMessageBody.recipientUserUuid] a Commit to the channel the two of them share,
     * the user's update of their own leaf, see `channel.ChannelLeafRenewal`, which the server keeps
     * one of for each channel and epoch, see [ChannelCommitAnswer] for what it answers.
     */
    suspend fun sendChannelCommit(body: SendDirectMessageBody): ChannelCommitAnswer {
        var refusal: ChannelCommitAnswer? = null

        val sent = post(body = body) { response ->
            refusal = channelCommitRefusalOf(status = response.status, headers = response.headers) {
                response.bodyAsText()
            }
        }

        return when (sent) {
            is Result.Success -> ChannelCommitAnswer.Stored
            is Result.Error -> refusal ?: channelCommitAnswerOf(error = sent.error)
        }
    }

    /** Posts [body] to `POST /messages`, handing [read] the response as it comes back. */
    private suspend fun post(
        body: SendDirectMessageBody,
        read: suspend (HttpResponse) -> Unit,
    ): Result<Unit, NetworkError> =
        client.execute<Unit> {
            client.httpClient.post(urlString = DuckCountRoutes.Message.MESSAGES) {
                sendTimeoutMillisOf(body = body)?.let { millis -> timeout { requestTimeoutMillis = millis } }
                setBody(body)
                contentType(ContentType.Application.Json)
            }.also { read(it) }
        }

    /**
     * Acknowledges messages the caller is done with, deleting them. At most
     * [MAX_ACKNOWLEDGEMENT_BATCH] at once.
     *
     * UUIDs that name nothing, or somebody else's messages, are ignored, so acknowledging
     * a message twice does no harm.
     */
    suspend fun acknowledgeDirectMessages(body: AcknowledgeDirectMessagesBody): Result<Unit, NetworkError> =
        client.post<Unit, AcknowledgeDirectMessagesBody>(
            route = DuckCountRoutes.Message.ACKNOWLEDGEMENTS,
            body = body,
        )
}

/** Why `POST /messages` did not take a message. */
sealed interface SendDirectMessageError : Error {

    /**
     * Refused for the limit [scope] names, which lets a message through again in
     * [retryAfterSeconds], the `Retry-After` of the `429`.
     */
    data class RateLimited(val retryAfterSeconds: Long, val scope: MessageLimitScope) : SendDirectMessageError

    /**
     * The recipient deleted their account, the `410` the server answers from the trace a deletion
     * leaves of it. Final: their UUID is never handed to anybody again.
     *
     * Told apart from the `404` of a recipient the server knows nothing of, which comes back as
     * [Network]: the proxy in front of the API answers one for every route while the API is being
     * redeployed, and a contact is dropped on this, see [message.DirectMessageSender].
     */
    data object RecipientDeleted : SendDirectMessageError

    /** The server could not be reached, or refused the call for any other reason. */
    data class Network(val error: NetworkError) : SendDirectMessageError
}

/**
 * What `POST /messages` answered a Commit to a channel, see [DirectMessageApi.sendChannelCommit]:
 * the server reads its group and epoch from the Commit's cleartext header, and stores it only when it
 * recorded no Commit for the two users, that group and that epoch or a later one, whichever of them
 * sent it, and only while it takes Commits to channels, see [ChannelCommitAnswer.Closed].
 */
sealed interface ChannelCommitAnswer {

    /**
     * Stored: the server took this Commit for its epoch, now or, as the same bytes sent again by the
     * same user, before, its answer lost. The user applies it.
     */
    data object Stored : ChannelCommitAnswer

    /**
     * The JSON `409` of a Commit for an epoch another Commit is recorded for, or below one: the
     * peer's update took that epoch first. Nothing of this Commit was stored, by this send or an
     * earlier one whose answer was lost: the server keeps the record of each sender's latest Commit
     * in a channel however old, and answers its resend as [Stored] even once the peer committed past
     * it, while a device resends only the latest it sent, building none while one waits. The Commit
     * is of no use any more: the user reads the peer's.
     */
    data object Taken : ChannelCommitAnswer

    /** Refused for the limit [scope] names, see [SendDirectMessageError.RateLimited]. Nothing was stored. */
    data class RateLimited(val retryAfterSeconds: Long, val scope: MessageLimitScope) : ChannelCommitAnswer

    /** The peer deleted their account, see [SendDirectMessageError.RecipientDeleted]. Nothing was stored. */
    data object RecipientDeleted : ChannelCommitAnswer

    /**
     * The JSON `404` `{"channel_commits":"closed"}` of a server that takes no Commit to a channel
     * yet: its operator holds them back until no app build it serves reads a peer's Commit as an
     * unreadable message, which would leave that peer's device behind the channel for good. Answered
     * once the server looked up the Commits it recorded for the channel, so nothing of this Commit
     * was stored, by this send or an earlier one whose answer was lost: the user drops it, and every
     * channel's renewal waits, see `channel.ChannelLeafRenewal`.
     */
    data object Closed : ChannelCommitAnswer

    /**
     * Refused, this request storing nothing: a body the server could not take, a `400`, `413` or
     * `422`, or a `404` without the body of [Closed], a recipient it knows nothing of or anything
     * between the app and the server, which forwards nothing. A `404` to a resend says nothing of
     * the send before, whose answer was lost: the server answers the resend of a Commit it stored as
     * [Stored] before it looks the recipient up, but whatever is on the way can answer the resend
     * alone, see `channel.ChannelLeafRenewal`.
     */
    data class Refused(val error: NetworkError) : ChannelCommitAnswer

    /**
     * No answer that says what became of it: the request may never have left, or the Commit may have
     * been stored and the answer lost, a `5xx` the proxy may return after it was included. Only
     * sending it again can tell.
     */
    data class Failed(val error: NetworkError) : ChannelCommitAnswer
}

/**
 * What a response from `POST /messages` to a Commit to a channel, with [status], [headers] and the
 * [body] it reads, says that a [NetworkError] has no room for, or null when it says nothing more:
 * the `409` of an epoch another Commit took, see [ChannelCommitAnswer.Taken], the JSON `404` of a
 * server that takes no Commit to a channel yet, see [ChannelCommitAnswer.Closed], and what
 * [refusalOf] reads. [body] is read only for a `404`.
 */
internal suspend fun channelCommitRefusalOf(
    status: HttpStatusCode,
    headers: Headers,
    body: suspend () -> String,
): ChannelCommitAnswer? =
    when (status) {
        HttpStatusCode.Conflict -> ChannelCommitAnswer.Taken

        HttpStatusCode.NotFound -> ChannelCommitAnswer.Closed.takeIf { isChannelCommitsClosed(body = body()) }

        else -> when (val refused = refusalOf(status = status, headers = headers)) {
            is SendDirectMessageError.RateLimited -> ChannelCommitAnswer.RateLimited(
                retryAfterSeconds = refused.retryAfterSeconds,
                scope = refused.scope,
            )

            SendDirectMessageError.RecipientDeleted -> ChannelCommitAnswer.RecipientDeleted

            is SendDirectMessageError.Network, null -> null
        }
    }

/** Whether [body], that of a `404`, is the one of [ChannelCommitAnswer.Closed]: any other is a plain `404`. */
private fun isChannelCommitsClosed(body: String): Boolean =
    runCatching { refusalJson.decodeFromString(ChannelCommitsStateResponse.serializer(), body) }
        .getOrNull()
        ?.channelCommits == CHANNEL_COMMITS_CLOSED

/** The body of the `404` of [ChannelCommitAnswer.Closed]. */
@Serializable
private class ChannelCommitsStateResponse(
    @SerialName("channel_commits")
    val channelCommits: String,
)

/** What a Commit to a channel that failed with [error] answered, see [ChannelCommitAnswer]. */
internal fun channelCommitAnswerOf(error: NetworkError): ChannelCommitAnswer =
    when (error) {
        NetworkError.BAD_REQUEST,
        NetworkError.NOT_FOUND,
        NetworkError.PAYLOAD_TOO_LARGE,
        NetworkError.UNPROCESSABLE_ENTITY,
        -> ChannelCommitAnswer.Refused(error = error)

        else -> ChannelCommitAnswer.Failed(error = error)
    }

/**
 * Which of the server's two limits on `POST /messages` refused a message, as the `429` names it
 * in its `X-Rate-Limit-Scope` header.
 *
 * A pass sending one message to each of many people, as handing out the keys to an expense
 * does, needs it to know what to do next.
 */
enum class MessageLimitScope {

    /**
     * What the user may send this one recipient. Its refusal cost nothing of what they may
     * send everybody together, so the others can still be tried, though that may refuse
     * them in turn: it says nothing of how much of it is left.
     */
    RECIPIENT,

    /** What the user may send everybody together. Nothing more goes out until it reopens. */
    SENDER,
}

/**
 * What a response from `POST /messages` with [status] and [headers] says that a [NetworkError]
 * has no room for, or null when it says nothing more: the limit a `429` names, see
 * [toRateLimited], and the deletion a `410` tells of, see [SendDirectMessageError.RecipientDeleted].
 */
internal fun refusalOf(status: HttpStatusCode, headers: Headers): SendDirectMessageError? =
    when (status) {
        HttpStatusCode.TooManyRequests -> headers.toRateLimited()
        HttpStatusCode.Gone -> SendDirectMessageError.RecipientDeleted
        else -> null
    }

/**
 * The limit a `429` from `POST /messages` names: `Retry-After` in whole seconds, see
 * [retryAfterSeconds], and `recipient` or `sender` in `X-Rate-Limit-Scope`, as the server writes
 * them. A scope that reads otherwise is taken for the sender's, which holds back the most.
 */
internal fun Headers.toRateLimited(): SendDirectMessageError.RateLimited =
    SendDirectMessageError.RateLimited(
        retryAfterSeconds = retryAfterSeconds(),
        scope = if (get(RATE_LIMIT_SCOPE_HEADER) == "recipient") MessageLimitScope.RECIPIENT else MessageLimitScope.SENDER,
    )
