package database.data.remote

import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** What a response from `POST /messages` to a Commit to a channel says, see [channelCommitRefusalOf]. */
class ChannelCommitRefusalTest {

    private fun refusalOf(status: HttpStatusCode, body: String = "") = runBlocking {
        channelCommitRefusalOf(status = status, headers = headersOf()) { body }
    }

    /** What the server answers while it takes no Commit to a channel, see [ChannelCommitAnswer.Closed]. */
    @Test
    fun `a 404 with the body of a server taking no channel Commit is closed`() {
        assertEquals(ChannelCommitAnswer.Closed, refusalOf(HttpStatusCode.NotFound, """{"channel_commits":"closed"}"""))
        assertEquals(
            ChannelCommitAnswer.Closed,
            refusalOf(HttpStatusCode.NotFound, """{ "channel_commits": "closed", "since": 1 }"""),
        )
    }

    /** A recipient the server knows nothing of, or anything on the way: no more than the client reads it as. */
    @Test
    fun `any other 404 says nothing more`() {
        assertNull(refusalOf(HttpStatusCode.NotFound, "No user found with the given recipient UUID."))
        assertNull(refusalOf(HttpStatusCode.NotFound, ""))
        assertNull(refusalOf(HttpStatusCode.NotFound, """{"channel_commits":"open"}"""))
        assertNull(refusalOf(HttpStatusCode.NotFound, """{"error":"closed"}"""))
    }

    @Test
    fun `a 409 is an epoch another Commit took`() {
        assertEquals(ChannelCommitAnswer.Taken, refusalOf(HttpStatusCode.Conflict, """{"epoch":7}"""))
    }

    @Test
    fun `a 410 is a peer who deleted their account`() {
        assertEquals(ChannelCommitAnswer.RecipientDeleted, refusalOf(HttpStatusCode.Gone))
    }

    @Test
    fun `a 429 names the limit that refused the Commit`() {
        val headers = headersOf("Retry-After" to listOf("17"), "X-Rate-Limit-Scope" to listOf("sender"))

        assertEquals(
            ChannelCommitAnswer.RateLimited(retryAfterSeconds = 17, scope = MessageLimitScope.SENDER),
            runBlocking { channelCommitRefusalOf(status = HttpStatusCode.TooManyRequests, headers = headers) { "" } },
        )
    }

    /** Read off the `404` only: no other answer's body is waited for. */
    @Test
    fun `a body is read for a 404 only`() {
        listOf(HttpStatusCode.OK, HttpStatusCode.Conflict, HttpStatusCode.BadRequest, HttpStatusCode.Gone).forEach {
            runBlocking { channelCommitRefusalOf(status = it, headers = headersOf()) { error("read for $it") } }
        }
    }
}
