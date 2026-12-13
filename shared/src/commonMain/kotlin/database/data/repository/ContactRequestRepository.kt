package database.data.repository

import app.lidory.duckcount.hashDiscoveryUsername
import authenticationUtils.getAuthenticatedUserUuid
import contact.AnswerContactRequestError
import channel.DirectChannelRepository
import contact.ContactCard
import contact.ContactRelation
import contact.ContactRequestSender
import message.DirectMessageEnvelope
import contact.ContactRequestEnvelope
import contact.ContactSyncError
import contact.SendContactRequestError
import contact.toSendContactRequestError
import database.data.local.dao.ContactRequestDao
import database.data.local.dao.IdentityConflictDao
import database.data.local.entity.ContactRequestEntity
import database.data.local.entity.OpenedContactRequest
import database.data.local.entity.OutgoingContactRequestEntity
import database.data.mappers.toContactRequest
import database.data.mappers.toContactRelations
import database.data.mappers.toContactRequestEntity
import database.data.remote.AcceptContactRequestBody
import database.data.remote.ContactApi
import database.data.remote.ContactRequestStatusDto
import database.domain.ContactRequest
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import mls.ChannelMessageReading
import mls.MlsIdentityRepository
import mls.deleteGroupQuietly
import mls.encryptApplicationMessage
import mls.isRetryable
import mls.joinGroupFrom
import mls.pinPeerIn
import mls.readChannelMessage
import mls.verifyPeerIn
import profile.ProfileError
import profile.ProfileRepository
import push.WakeList
import uniffi.lib_duckcount.MlsClient
import uniffi.lib_duckcount.profileEncryptionKeyPartialHash
import uniffi.lidory_crypto_core.MlsException
import util.EmptyResult
import util.NetworkError
import util.Result
import util.map
import util.onError
import vault.VaultRepository

/**
 * The user's contact requests: the ones addressed to them, and the ones they send.
 *
 * For the incoming ones the server is the only source, and the local table follows it.
 * What the table adds is what opening a request yields: the group it created, and the key
 * to its sender's profile. Opening one joins that group, and a group is only ever joined
 * once, so that can only ever happen once. It also records that the user's acceptance went
 * out, see [ContactRequestEntity.isAcceptanceSent]: a request so marked that vanishes is
 * settled by what the server says became of it, completed when that acceptance took it,
 * its sender pinned and made a contact, and dropped when something else did.
 */
class ContactRequestRepository(
    private val contactRequestDao: ContactRequestDao,
    private val identityConflictDao: IdentityConflictDao,
    private val contactApi: ContactApi,
    private val vaultRepository: VaultRepository,
    private val mlsIdentityRepository: MlsIdentityRepository,
    private val profileRepository: ProfileRepository,
    private val contactRepository: ContactRepository,
    private val directChannelRepository: DirectChannelRepository,
    private val contactRequestSender: ContactRequestSender,
    private val blockedUserRepository: BlockedUserRepository,
) {
    /**
     * Serialises the operations on the requests addressed to the user. Each one reads the
     * local table and writes it back after a round trip, and a refresh running alongside an
     * acceptance would otherwise drop the request, and delete its group, from under it.
     *
     * The state of the groups they carry is not what this guards: the MLS layer locks that
     * per group, for every caller.
     */
    private val mutex = Mutex()

    /**
     * The requests this process completed, see [completeAcceptance], for an answer to one of
     * them still on its way: a screen can offer a request a refresh is completing, and the
     * tap then waits for the lock. Only touched under [mutex].
     */
    private val completedUuids = HashSet<String>()

    /**
     * How many requests are waiting for the user's answer, those from somebody the user blocked
     * aside, which the next [refresh] refuses, see [ContactRequestDao.getCountAsFlow].
     */
    fun getPendingCount(): Flow<Int> {
        return contactRequestDao.getCountAsFlow()
    }

    /** The requests waiting for the user's answer, oldest first, as [getPendingCount] counts them. */
    fun getPending(): Flow<List<ContactRequest>> {
        return contactRequestDao.getOpenedAsFlow().map { requests ->
            requests.map { it.toContactRequest() }
        }
    }

    /**
     * Brings the requests addressed to the user in line with the server, opens the new
     * ones and reads their senders' names.
     *
     * A request that can never be opened is refused on the spot, without the user ever
     * seeing it. Typically it was sent to a key package whose secret a log-out or a
     * reinstall took along. Its sender is not told, and is free to send a new one, which a
     * request left pending would prevent.
     *
     * So is one from somebody the user blocked, see
     * [BlockedUserEntity][database.data.local.entity.BlockedUserEntity], without being opened:
     * nothing of it is read, nor is its group joined. Its sender is not told either, and their
     * own app keeps it out, never told of a refusal, so that an honest one sends no other. The
     * contacts are brought back first, see [ContactRepository.restore], which brings back who the
     * user blocked along with them: until then, a request of theirs would be opened and listed.
     *
     * A request the user accepted that the server no longer lists is settled by what the
     * server says became of it: completed when the acceptance took it, its sender pinned and
     * made a contact, and dropped when something else did, see
     * [ContactRequestEntity.isAcceptanceSent]. It stays until that can be done.
     *
     * Every step is attempted even when one fails, and the first failure is reported:
     * whatever did not get done is picked up by the next refresh.
     */
    suspend fun refresh(): EmptyResult<ContactSyncError> = mutex.withLock { refreshLocked() }

    /**
     * Whether every request the server lists for the user has been opened on this device.
     * One still to be opened needs the secret of the key package its Welcome was sealed to,
     * see [mls.KeyPackageRepository]. False when the server could not be asked.
     *
     * Only looks: opening them is [refresh]'s.
     */
    suspend fun hasOpenedEveryRequest(): Boolean = mutex.withLock {
        val listed = when (val response = contactApi.getContactRequests()) {
            is Result.Success -> response.data.requests
            is Result.Error -> return@withLock false
        }

        val opened = contactRequestDao.getAll()
            .filter { it.mlsGroupId != null }
            .mapTo(HashSet()) { it.uuid }

        // One from somebody the user blocked is never opened, but refused, see [refresh].
        val blocked = blockedUserRepository.getBlockedUuids()

        listed.all { it.uuid in opened || it.senderUserUuid in blocked }
    }

    /**
     * Accepts a request: hands its sender the user's own profile encryption key, and makes
     * them a contact, pinning the MLS identity they hold in the request's group.
     *
     * Pinned only once the server has taken the answer: never when the request is opened,
     * which happens to every request the server lists, from anyone, nor when the answer goes
     * out. A request the user refuses or never answers, or an answer the server never takes,
     * must not decide who its sender is. The identity is checked before the key goes out,
     * against any already pinned for them.
     *
     * The key travels encrypted to the group the request created, and the server delivers
     * it to the sender as a direct message. The sender becomes a contact on this device once
     * the server has taken the answer, and reaches the vault with the next
     * [ContactRepository.backUp].
     *
     * An answer lost on its way back does not lose the sender: the request is marked before
     * the acceptance goes out, see [ContactRequestEntity.isAcceptanceSent], and completed
     * once the server says the acceptance took it, which the next [refresh] asks, as do
     * accepting it again and reading a message from them in its group, see
     * [completeAcceptanceIn].
     */
    suspend fun accept(requestUuid: String): EmptyResult<AnswerContactRequestError> =
        mutex.withLock { acceptLocked(requestUuid = requestUuid) }

    /**
     * Refuses a request, deleting it along with the group it created. Its sender is not
     * told, and may send another one.
     *
     * A request the user accepted before without hearing back, which the server says that
     * acceptance took, has its sender made a contact instead, see
     * [AnswerContactRequestError.AlreadyAccepted].
     */
    suspend fun refuse(requestUuid: String): EmptyResult<AnswerContactRequestError> =
        mutex.withLock { refuseLocked(requestUuid = requestUuid) }

    /**
     * Blocks the sender of the request [requestUuid], see
     * [BlockedUserEntity][database.data.local.entity.BlockedUserEntity], without accepting it:
     * refuses it as [refuse] does, which its sender is never told, then blocks them, under the name
     * the request showed for them. Every request of theirs from then on is refused unread, see
     * [refresh].
     *
     * Nobody is blocked until the refusal is taken, so a failure can simply be retried. Nor when a
     * request the user accepted before, without hearing back, turns out to have been taken: its
     * sender is made a contact instead, see [AnswerContactRequestError.AlreadyAccepted], whom
     * blocking then removes, see [ContactRepository.block].
     */
    suspend fun blockSender(requestUuid: String): EmptyResult<AnswerContactRequestError> =
        mutex.withLock {
            // Completed while the screen still offered it, see completedUuids: they are a contact.
            if (requestUuid in completedUuids) {
                return@withLock Result.Error(AnswerContactRequestError.AlreadyAccepted)
            }

            // Only listed requests are shown, but a refresh can drop one from under the screen.
            val request = contactRequestDao.get(uuid = requestUuid)
                ?: return@withLock Result.Error(AnswerContactRequestError.NotFound)

            val refusal = refuseLocked(requestUuid = requestUuid)

            if (refusal is Result.Error) return@withLock refusal

            blockedUserRepository.record(userUuid = request.senderUserUuid, fullName = request.senderFullName)

            Result.Success(Unit)
        }

    /**
     * Asks the holder of the discovery [username] to become a contact, handing them the
     * user's profile encryption key.
     *
     * The request creates the MLS group the two of them will share. The lookup hands over
     * one of the recipient's key packages, the group is created with them in it, and the
     * key travels encrypted to that group next to the Welcome that lets them join it, see
     * [ContactRequestSender.sendTo].
     *
     * The request is recorded with its group before it goes out, see
     * [OutgoingContactRequestEntity]: only its answer, the recipient's card read in that
     * group, makes them a contact. A request the server provably did not store deletes both
     * again. Any other failure keeps the group, and its row once written, whether the answer
     * was lost, timed out or the caller went away: the request may be waiting for the
     * recipient all the same, their answer can only be read in that group, and sending again
     * finds it pending.
     *
     * Recorded, it lets its recipient wake the user with their acceptance, see [WakeList].
     */
    suspend fun sendContactRequest(username: String): EmptyResult<SendContactRequestError> {
        val digest = hashDiscoveryUsername(username = username)
            ?: return Result.Error(SendContactRequestError.InvalidUsername)

        // Before the lookup spends one of the recipient's key packages: until the contacts
        // are back, one of them looks like a stranger, and creating the group would pin
        // them from that key package ahead of the identity the vault holds for them.
        val restored = contactRepository.restore()

        if (restored is Result.Error) return Result.Error(SendContactRequestError.Contacts(restored.error))

        val recipient = when (val lookup = contactApi.lookupContact(username = digest)) {
            is Result.Success -> lookup.data
            is Result.Error -> return Result.Error(lookup.error.toSendContactRequestError())
        }

        // The server only refuses a request to oneself once it is sent, after the lookup
        // has already spent one of the user's own key packages. Nothing more goes on it.
        if (recipient.userUuid == getAuthenticatedUserUuid()) {
            return Result.Error(SendContactRequestError.Self)
        }

        if (contactRepository.isContact(userUuid = recipient.userUuid)) {
            return Result.Error(SendContactRequestError.AlreadyContact)
        }

        return contactRequestSender.sendTo(recipientUserUuid = recipient.userUuid, keyPackage = recipient.keyPackage)
    }

    /**
     * Asks [userUuid], a member of the group [groupUuid] this device holds, to become a contact,
     * handing them the user's profile encryption key: a request like one to the holder of a
     * username, see [sendContactRequest], addressed by their UUID instead, the user knowing no
     * username of theirs, and built from a key package of theirs the server serves, see
     * [ContactRequestSender].
     *
     * The group is what vouches for who they are. A key package is the server's word alone, and
     * creating the request's group pins whatever identity it carries, for want of one pinned
     * already. The group's tree is its creator's word, whom this device trusts: the user, or a
     * contact pinned before their Welcome was joined, see [group.GroupSync], and not blocked
     * since. Only their Commits change its members, and they only ever add contacts of theirs
     * they pinned. So the member is pinned first, to the identity they hold in it, see
     * [MlsGroup.pinMember][uniffi.lib_duckcount.MlsGroup.pinMember], and a key package carrying
     * any other is then refused, see [SendContactRequestError.IdentityChanged]. The pin stays
     * whatever becomes of the request: it is the identity the request would have pinned them to,
     * and what their answer is checked against. Only a group this device still holds can vouch
     * for them, see [SendContactRequestError.NotInGroup].
     *
     * A request of the user's already out to them, which the server is known to hold, is refused
     * before anything is spent, see [SendContactRequestError.AlreadyPending]: the server would
     * refuse it too, but only once one of their key packages was spent on it. This device is never
     * told of a refusal, so such a request stays out, here, until they answer it. One whose
     * sending ended in doubt is not counted, see [OutgoingContactRequestEntity.isStored]: it may
     * never have reached the server, and only sending again, which spends a key package of
     * theirs, lets the server settle it, refusing the new one as already pending or storing it.
     */
    suspend fun sendContactRequest(userUuid: String, groupUuid: String): EmptyResult<SendContactRequestError> =
        contactRequestSender.sendToMember(userUuid = userUuid, groupUuid = groupUuid)

    /**
     * Where the user stands with [userUuid], see [ContactRelation], as it changes: a contact
     * whether blocked or not, a request of theirs waiting for the user's answer as [getPending]
     * lists them, or one of the user's out to them that the server is known to hold.
     */
    fun relationTo(userUuid: String): Flow<ContactRelation> =
        contactRequestDao.getStandingAsFlow(userUuid = userUuid).toContactRelations()

    /**
     * Makes [senderUserUuid] a contact on the strength of [card], when it answers a request the
     * user sent them: read in [mlsGroupId], the group that request created, which becomes the
     * channel to them. Any other card is ignored, since its sender would otherwise become a
     * contact the user never asked for.
     *
     * Only the answer makes that group the channel. The recipient is pinned from the moment the
     * request goes out, so whatever else they send in it is read, and taken as from somebody who
     * is not a contact, see [DirectChannelRepository.noteReadIn] and [expense.ExpectedKeys].
     *
     * They hold the user's profile key the request carried, see
     * [OutgoingContactRequestEntity.handedProfileKeyHash], and are handed the current one if a
     * removal has replaced it since.
     */
    internal suspend fun receiveAnswer(senderUserUuid: String, mlsGroupId: ByteArray, card: ContactCard) {
        val request = contactRequestDao.getOutgoing(
            recipientUserUuid = senderUserUuid,
            mlsGroupId = mlsGroupId,
        ) ?: return

        contactRepository.add(
            userUuid = senderUserUuid,
            profileEncryptionKey = card.profileEncryptionKey,
            handedProfileKeyHash = request.handedProfileKeyHash,
            fullName = null,
        )

        // This one included. Once they are a contact, as an acceptance of the user's does it, so
        // that they read as one throughout, see [ContactRequestDao.getStandingAsFlow].
        contactRequestDao.deleteOutgoingTo(recipientUserUuid = senderUserUuid)

        // Open, since it just read the card.
        val client = (mlsIdentityRepository.client() as? Result.Success)?.data ?: return

        directChannelRepository.adopt(
            client = client,
            peerUuid = senderUserUuid,
            mlsGroupId = mlsGroupId,
            isFromLastResort = false,
        )
    }

    /**
     * Completes the user's acceptance of the request [senderUserUuid] sent with [mlsGroupId],
     * on a message from them in that group, before it is read. Fails when the message has to
     * wait on the server for a later pass: the server could not be asked, or pinning them
     * failed in a way that trying again can fix.
     *
     * Before the read, which only trusts them once pinned, and accepting did not pin them:
     * read first, the message would be lost to a check that could not be made. Before it is
     * acted on too, which may need them as a contact: a notice that they removed the user
     * would otherwise find nobody to remove, and the next [refresh] would add them back.
     *
     * The message is only the occasion. An honest sender only sends in that group once they
     * have read the card the acceptance carried, but anybody can send in a group they created:
     * only the server can say whether it took the acceptance, as for [refresh], see
     * [ContactRequestEntity.isAcceptanceSent].
     */
    internal suspend fun completeAcceptanceIn(
        client: MlsClient,
        senderUserUuid: String,
        mlsGroupId: ByteArray,
    ): EmptyResult<ContactSyncError> {
        // Read without the lock first, so that every other message goes on without waiting for
        // an answer or a refresh in flight. The mark is written before the acceptance goes out,
        // so it is there before anything the sender can send after reading it.
        contactRequestDao.getAccepted(senderUserUuid = senderUserUuid, mlsGroupId = mlsGroupId)
            ?: return Result.Success(Unit)

        return mutex.withLock {
            // Completed meanwhile, its sender pinned before the row went, or dropped.
            val accepted = contactRequestDao.getAccepted(senderUserUuid = senderUserUuid, mlsGroupId = mlsGroupId)
                ?: return@withLock Result.Success(Unit)

            when (val status = statusOf(requestUuid = accepted.uuid)) {
                is Result.Error -> Result.Error(ContactSyncError.Network(status.error))

                is Result.Success -> when (status.data) {
                    ContactRequestStatusDto.ACCEPTED ->
                        if (completeAcceptance(client = client, request = accepted) == Completion.RETRY) {
                            Result.Error(ContactSyncError.Storage)
                        } else {
                            Result.Success(Unit)
                        }

                    // Taken some other way: the message is then read in a group no longer held.
                    ContactRequestStatusDto.GONE -> {
                        forget(requestUuid = accepted.uuid)

                        Result.Success(Unit)
                    }

                    // Not taken, whatever the message says: it is read as it stands, which acts
                    // on its sender only if pinned already.
                    ContactRequestStatusDto.PENDING -> Result.Success(Unit)
                }
            }
        }
    }

    private suspend fun refreshLocked(): EmptyResult<ContactSyncError> {
        // Who the user blocked comes back with the contacts, see [refresh].
        val restored = contactRepository.restore()

        if (restored is Result.Error) return restored

        val listed = when (val response = contactApi.getContactRequests()) {
            is Result.Success -> response.data.requests.map { it.toContactRequestEntity() }
            is Result.Error -> return Result.Error(ContactSyncError.Network(response.error))
        }

        val listedUuids = listed.mapTo(HashSet()) { it.uuid }

        var failure: ContactSyncError? = null

        // Gone however it went, the user's acceptance having gone out without its answer coming
        // back: the server says whether that acceptance was what took it. See
        // ContactRequestEntity.isAcceptanceSent.
        val unanswered = contactRequestDao.getOpenedOnce().filter { it.isAcceptanceSent && it.uuid !in listedUuids }

        if (unanswered.isNotEmpty()) {
            when (val opened = mlsIdentityRepository.client()) {
                is Result.Error -> failure = ContactSyncError.Identity(opened.error)

                is Result.Success -> for (request in unanswered) {
                    when (val status = statusOf(requestUuid = request.uuid)) {
                        is Result.Error -> failure = failure ?: ContactSyncError.Network(status.error)

                        is Result.Success -> when (status.data) {
                            ContactRequestStatusDto.ACCEPTED ->
                                if (completeAcceptance(client = opened.data, request = request) == Completion.RETRY) {
                                    failure = failure ?: ContactSyncError.Storage
                                }

                            ContactRequestStatusDto.GONE -> forget(requestUuid = request.uuid)

                            // Cannot follow a listing that left it out, a request never coming
                            // back: the row is left as it is.
                            ContactRequestStatusDto.PENDING -> Unit
                        }
                    }
                }
            }
        }

        // One the user accepted is settled above, never let go of here: one still there could
        // not be settled yet, and the next refresh tries again.
        val vanished = contactRequestDao.getAll().filter { it.uuid !in listedUuids && !it.isAcceptanceSent }

        contactRequestDao.reconcile(vanishedUuids = vanished.map { it.uuid }, listed = listed)

        val blocked = blockedUserRepository.getBlockedUuids()

        // One the user accepted is no longer theirs to refuse, see above: its sender is a contact
        // by the time the user can block them, whom blocking removes.
        for (request in contactRequestDao.getAll().filter { it.senderUserUuid in blocked && !it.isAcceptanceSent }) {
            refuseUnseen(requestUuid = request.uuid).onError { failure = failure ?: it }
        }

        // A request vanishes when the user's refusal took it without its answer coming back,
        // its sender accepted the user's own request to them, which clears this one, or
        // deleted their account. Either way its group is of no use.
        val abandonedGroupIds = vanished.mapNotNull { it.mlsGroupId }

        // Never opened, one whose refusal failed above waiting for the next refresh to refuse it.
        val unopened = contactRequestDao.getUnopened().filter { it.senderUserUuid !in blocked }

        // Opening the MLS client is not free, and most refreshes leave it nothing to do.
        if (abandonedGroupIds.isNotEmpty() || unopened.isNotEmpty()) {
            when (val opened = mlsIdentityRepository.client()) {
                is Result.Error -> failure = failure ?: ContactSyncError.Identity(opened.error)

                is Result.Success -> {
                    abandonedGroupIds.forEach { opened.data.deleteGroupQuietly(mlsGroupId = it) }

                    for (request in unopened) {
                        // A refresh stops between requests, never inside one, see [join].
                        currentCoroutineContext().ensureActive()

                        open(client = opened.data, request = request).onError { failure = failure ?: it }
                    }
                }
            }
        }

        nameSenders().onError { failure = failure ?: it }

        return failure?.let { Result.Error(it) } ?: Result.Success(Unit)
    }

    /** Opens [request], or refuses it when it can never be opened. */
    private suspend fun open(client: MlsClient, request: ContactRequestEntity): EmptyResult<ContactSyncError> {
        val envelope = ContactRequestEnvelope.parse(ciphertext = request.ciphertext)
            ?: return refuseUnseen(requestUuid = request.uuid)

        return when (join(client = client, request = request, envelope = envelope)) {
            Opening.OPENED -> Result.Success(Unit)
            Opening.RETRY -> Result.Error(ContactSyncError.Storage)
            Opening.UNREADABLE -> refuseUnseen(requestUuid = request.uuid)
        }
    }

    /**
     * Joins the group [request] created, reads the card it carries and records the request as
     * opened.
     *
     * Not cancellable: once the join has run, the same Welcome is refused ever after, the group
     * being recorded as held and a one-time key package spent. Left unmarked, the request would
     * be tried again by the next refresh, fail, and be refused as unreadable, its sender never
     * told.
     */
    private suspend fun join(
        client: MlsClient,
        request: ContactRequestEntity,
        envelope: ContactRequestEnvelope,
    ): Opening = withContext(NonCancellable) {
        // The join refuses any group but one holding exactly the user and the sender the
        // server authenticated, and nothing read in it can change that, see
        // [readChannelMessage], so every message read in it, the card included, is theirs.
        // It pins nobody: that waits for the server to take the user's acceptance.
        val joined = try {
            client.joinGroupFrom(
                welcome = envelope.welcome,
                peerUuid = request.senderUserUuid,
                pinPeer = false,
            )
        } catch (exception: MlsException) {
            return@withContext if (exception.isRetryable()) Opening.RETRY else Opening.UNREADABLE
        }

        val mlsGroupId = joined.mlsGroupId

        // A group is only ever joined once, so from here on a request that cannot be read
        // now never will be, whatever the reason.
        val reading = client.readChannelMessage(mlsGroupId = mlsGroupId, message = envelope.message)

        val card = (reading as? ChannelMessageReading.Read)
            ?.let { ContactCard.parse(plaintext = it.payload) }

        if (card == null) {
            client.deleteGroupQuietly(mlsGroupId = mlsGroupId)

            return@withContext Opening.UNREADABLE
        }

        contactRequestDao.markOpened(
            uuid = request.uuid,
            mlsGroupId = mlsGroupId,
            profileEncryptionKey = card.profileEncryptionKey,
            isFromLastResort = joined.isFromLastResort,
        )

        Opening.OPENED
    }

    /**
     * Reads the name of every sender this device has none for yet.
     *
     * Only a profile that could not be asked for is reported, see [ContactSyncError.Profile].
     */
    private suspend fun nameSenders(): EmptyResult<ContactSyncError> {
        var failure: ContactSyncError? = null

        for (request in contactRequestDao.getOpenedWithoutName()) {
            val read = profileRepository.getFullName(
                userUuid = request.senderUserUuid,
                profileEncryptionKey = request.profileEncryptionKey,
            )

            when (read) {
                is Result.Success -> contactRequestDao.setSenderFullName(
                    uuid = request.uuid,
                    senderFullName = read.data,
                )

                is Result.Error -> if (read.error is ProfileError.Network) {
                    failure = failure ?: ContactSyncError.Profile(read.error)
                }
            }
        }

        return failure?.let { Result.Error(it) } ?: Result.Success(Unit)
    }

    private suspend fun acceptLocked(requestUuid: String): EmptyResult<AnswerContactRequestError> {
        // Completed while the screen still offered it, see completedUuids.
        if (requestUuid in completedUuids) return Result.Success(Unit)

        // Only opened requests are shown, but a refresh can drop one from under the screen.
        val request = contactRequestDao.getOpened(uuid = requestUuid)
            ?: return Result.Error(AnswerContactRequestError.NotFound)

        // The sender may be a contact whose pin the vault holds, which their identity is
        // checked against below.
        val restored = contactRepository.restore()

        if (restored is Result.Error) return Result.Error(AnswerContactRequestError.Contacts(restored.error))

        val profileEncryptionKey = when (val read = vaultRepository.getOrCreateProfileEncryptionKey()) {
            is Result.Success -> read.data
            is Result.Error -> return Result.Error(AnswerContactRequestError.Vault(read.error))
        }

        val client = when (val opened = mlsIdentityRepository.client()) {
            is Result.Success -> opened.data
            is Result.Error -> return Result.Error(AnswerContactRequestError.Identity(opened.error))
        }

        // The check below would pass the identity this device holds, when it is the one the
        // vault disagrees with. See IdentityConflictEntity.
        if (identityConflictDao.isBlocked(peerUuid = request.senderUserUuid)) {
            return Result.Error(AnswerContactRequestError.IdentityChanged)
        }

        val message = try {
            // Checked, not pinned: that waits for the server to take the acceptance.
            client.verifyPeerIn(mlsGroupId = request.mlsGroupId, peerUuid = request.senderUserUuid)

            client.encryptApplicationMessage(
                mlsGroupId = request.mlsGroupId,
                payload = ContactCard(profileEncryptionKey = profileEncryptionKey).serialize(),
            )
        } catch (_: MlsException.IdentityKeyMismatch) {
            return Result.Error(AnswerContactRequestError.IdentityChanged)
        } catch (_: MlsException) {
            return Result.Error(AnswerContactRequestError.Crypto)
        }

        // The key it carries, unless an earlier attempt whose answer never came back carried
        // another, a removal having rotated it since: the server took one of them at most, and
        // which is not known. See ContactRequestEntity.handedProfileKeyHash.
        val handedProfileKeyHash = profileEncryptionKeyPartialHash(profileEncryptionKey).takeIf {
            !request.isAcceptanceSent || it == request.handedProfileKeyHash
        }

        // Before it goes out: once the server takes it, the request is gone, and an answer
        // lost on the way back would leave nothing saying that it was taken.
        contactRequestDao.markAcceptanceSent(uuid = request.uuid, handedProfileKeyHash = handedProfileKeyHash)

        val acceptance = contactApi.acceptContactRequest(
            requestUuid = request.uuid,
            body = AcceptContactRequestBody(
                ciphertext = DirectMessageEnvelope(
                    mlsGroupId = request.mlsGroupId,
                    message = message,
                ).serialize(),
            ),
        )

        if (acceptance is Result.Error) {
            // Provably not taken, so the mark goes again, unless an earlier attempt set it.
            if (!request.isAcceptanceSent && acceptance.error in ACCEPTANCE_NEVER_TAKEN) {
                withContext(NonCancellable) { contactRequestDao.clearAcceptanceSent(uuid = request.uuid) }
            }

            if (acceptance.error != NetworkError.NOT_FOUND) {
                return Result.Error(AnswerContactRequestError.Network(acceptance.error))
            }

            val status = when (val asked = statusOf(requestUuid = request.uuid)) {
                is Result.Success -> asked.data
                is Result.Error -> return Result.Error(AnswerContactRequestError.Network(asked.error))
            }

            when (status) {
                // The proxy's 404, then: the request is still there for a new attempt to take.
                ContactRequestStatusDto.PENDING ->
                    return Result.Error(AnswerContactRequestError.Network(acceptance.error))

                // Taken by an earlier attempt, whose answer never came back.
                ContactRequestStatusDto.ACCEPTED -> Unit

                ContactRequestStatusDto.GONE -> {
                    forget(requestUuid = request.uuid)

                    return Result.Error(AnswerContactRequestError.NotFound)
                }
            }
        }

        val completion = completeAcceptance(
            client = client,
            request = request,
            handedProfileKeyHash = handedProfileKeyHash,
        )

        return when (completion) {
            // Taken all the same, and completed by the next refresh.
            Completion.COMPLETED, Completion.RETRY -> Result.Success(Unit)

            Completion.DROPPED -> Result.Error(AnswerContactRequestError.IdentityChanged)
        }
    }

    private suspend fun refuseLocked(requestUuid: String): EmptyResult<AnswerContactRequestError> {
        // Completed while the screen still offered it, see completedUuids: too late to refuse.
        if (requestUuid in completedUuids) return Result.Error(AnswerContactRequestError.AlreadyAccepted)

        val refusal = contactApi.refuseContactRequest(requestUuid = requestUuid)

        if (refusal is Result.Error) {
            if (refusal.error != NetworkError.NOT_FOUND) {
                return Result.Error(AnswerContactRequestError.Network(refusal.error))
            }

            val status = when (val asked = statusOf(requestUuid = requestUuid)) {
                is Result.Success -> asked.data
                is Result.Error -> return Result.Error(AnswerContactRequestError.Network(asked.error))
            }

            // The proxy's 404, then: the request is still there for a new attempt to refuse.
            if (status == ContactRequestStatusDto.PENDING) {
                return Result.Error(AnswerContactRequestError.Network(refusal.error))
            }

            // Gone already, refused, cleared by its sender accepting the user's own request to
            // them, or with their account, which is all refusing it was for. Unless an acceptance
            // the user sent before took it: then its sender has the user as a contact whatever
            // this device decides now. Only one the user did send: the server's word alone does
            // not make a contact of somebody they refused.
            val accepted = contactRequestDao.getOpened(uuid = requestUuid)
                ?.takeIf { it.isAcceptanceSent && status == ContactRequestStatusDto.ACCEPTED }

            if (accepted != null) {
                val client = when (val opened = mlsIdentityRepository.client()) {
                    is Result.Success -> opened.data
                    is Result.Error -> return Result.Error(AnswerContactRequestError.Identity(opened.error))
                }

                return when (completeAcceptance(client = client, request = accepted)) {
                    Completion.COMPLETED, Completion.RETRY -> Result.Error(AnswerContactRequestError.AlreadyAccepted)

                    // Dropped instead, which is all refusing it was for.
                    Completion.DROPPED -> Result.Success(Unit)
                }
            }
        }

        forget(requestUuid = requestUuid)

        return Result.Success(Unit)
    }

    /**
     * Makes the sender of [request], whose acceptance the server took, a contact, pinning the
     * identity they hold in its group, and drops the request, recording it in [completedUuids].
     *
     * Not cancellable: leaving the screen would otherwise leave the sender a contact with no
     * channel, until a refresh completed the rest. The row goes after every other local step,
     * so that even a process dying halfway leaves the request for the next [refresh] to
     * complete again.
     *
     * The request is dropped instead when they can never be pinned: a different identity was
     * pinned for them since the acceptance went out, by the user's own request to them for one,
     * or the group it created can no longer be used. With two identities, one of them is not
     * theirs, and the one pinned first stands, as everywhere else.
     *
     * Either way, the request settled on this device, the server's record of the acceptance
     * is acknowledged last, see [ContactApi.acknowledgeContactRequestAcceptance].
     *
     * [handedProfileKeyHash] is what marking the acceptance recorded, see
     * [ContactRequestEntity.handedProfileKeyHash], for a [request] read before it was marked.
     */
    private suspend fun completeAcceptance(
        client: MlsClient,
        request: OpenedContactRequest,
        handedProfileKeyHash: String? = request.handedProfileKeyHash,
    ): Completion =
        withContext(NonCancellable) {
            try {
                client.pinPeerIn(mlsGroupId = request.mlsGroupId, peerUuid = request.senderUserUuid)
            } catch (exception: MlsException) {
                if (exception.isRetryable()) return@withContext Completion.RETRY

                forget(requestUuid = request.uuid)
                acknowledgeAcceptance(requestUuid = request.uuid)

                return@withContext Completion.DROPPED
            }

            contactRepository.add(
                userUuid = request.senderUserUuid,
                profileEncryptionKey = request.profileEncryptionKey,
                handedProfileKeyHash = handedProfileKeyHash,
                fullName = request.senderFullName,
            )

            // Accepting closed the user's own requests to them as well, server-side.
            contactRequestDao.deleteOutgoingTo(recipientUserUuid = request.senderUserUuid)

            // The group the request created is the channel to them from here on, and this is
            // the only moment its id is known outside the request row about to be deleted.
            directChannelRepository.adopt(
                client = client,
                peerUuid = request.senderUserUuid,
                mlsGroupId = request.mlsGroupId,
                isFromLastResort = request.isFromLastResort,
            )

            contactRequestDao.delete(uuids = listOf(request.uuid))

            completedUuids += request.uuid

            acknowledgeAcceptance(requestUuid = request.uuid)

            Completion.COMPLETED
        }

    /**
     * Lets the server forget the record of the user's acceptance of [requestUuid], which was
     * only kept for this device to ask about. Last, once nothing here would ask again: an
     * acknowledgement that went ahead would leave a request still unsettled reading as gone.
     *
     * Its failure is not reported: a record never acknowledged is pruned once past the session
     * lifetime, by the first acceptance the server records after that.
     */
    private suspend fun acknowledgeAcceptance(requestUuid: String) {
        contactApi.acknowledgeContactRequestAcceptance(requestUuid = requestUuid)
    }

    /**
     * What became of [requestUuid]: still pending, taken by the user's acceptance, or gone
     * otherwise, see [ContactApi.getContactRequestStatus].
     *
     * Asked whenever a request is found gone, or one of the server's routes answers `404`
     * about it. Neither is proof on its own: a request leaves the listing however it goes,
     * and the proxy in front of the API answers `404` for every route while the API is being
     * redeployed. This route never answers `404` itself, so the proxy's cannot pass for its
     * answer.
     */
    private suspend fun statusOf(requestUuid: String): Result<ContactRequestStatusDto, NetworkError> =
        contactApi.getContactRequestStatus(requestUuid = requestUuid).map { it.status }

    /**
     * Refuses a request the user never sees, see [refresh]: one that can never be opened, or one
     * from somebody they blocked. Never accepted either, since only an opened one can be, and only
     * a listed one is.
     */
    private suspend fun refuseUnseen(requestUuid: String): EmptyResult<ContactSyncError> {
        val refusal = contactApi.refuseContactRequest(requestUuid = requestUuid)

        // Not found means the request is gone already, which is all refusing it was for, or the
        // proxy answered while the API was being redeployed: the next refresh then lists it
        // again, and refuses it again.
        if (refusal is Result.Error && refusal.error != NetworkError.NOT_FOUND) {
            return Result.Error(ContactSyncError.Network(refusal.error))
        }

        forget(requestUuid = requestUuid)

        return Result.Success(Unit)
    }

    /**
     * Drops a request the server no longer holds, along with its group if it was opened.
     *
     * Not cancellable: the row goes first, and a cancellation after it would leave the group
     * behind, with nothing left saying what it was for.
     */
    private suspend fun forget(requestUuid: String) = withContext(NonCancellable) {
        val mlsGroupId = contactRequestDao.get(uuid = requestUuid)?.mlsGroupId

        contactRequestDao.delete(uuids = listOf(requestUuid))

        if (mlsGroupId == null) return@withContext

        when (val opened = mlsIdentityRepository.client()) {
            is Result.Success -> opened.data.deleteGroupQuietly(mlsGroupId = mlsGroupId)

            // The group stays behind. Nothing its sender sends in it is acted on until this
            // device pins them, see DirectMessageSync.
            is Result.Error -> Unit
        }
    }
}

/**
 * The failures that prove an acceptance was not taken: the host never resolved, so nothing
 * was sent; the token was turned away before the handler ran; or a `404`, from the handler
 * finding no request to take, or from the proxy in front of it while the API is being
 * redeployed. Every other failure of the route (a timeout, a dropped connection, a `5xx` the
 * proxy may return after the commit) leaves open that it was taken.
 */
private val ACCEPTANCE_NEVER_TAKEN = setOf(NetworkError.NO_INTERNET, NetworkError.UNAUTHORIZED, NetworkError.NOT_FOUND)

/** How far [ContactRequestRepository] got opening a request. */
private enum class Opening {
    OPENED,

    /** The join failed in a way that trying again can fix, see [mls.isRetryable]. */
    RETRY,

    /** It can never be opened, and is refused. */
    UNREADABLE,
}

/** How far [ContactRequestRepository] got completing an acceptance the server took. */
private enum class Completion {
    COMPLETED,

    /** Pinning the sender failed in a way that trying again can fix, see [mls.isRetryable]. */
    RETRY,

    /** The sender can never be pinned, and the request was dropped. */
    DROPPED,
}
