import Foundation

/// Where the user settles the key-change alert of the conversation with `contactId`, as Android's
/// `ContactKeyVerificationViewModel`.
@MainActor
final class ContactKeyVerificationViewModel: ObservableObject {
    /// The contact as the device holds them, nil until read.
    @Published private(set) var contact: Contact?

    @Published private(set) var check: KeyCheck?

    /// Whether the alert is being settled, which the user cannot start twice.
    @Published private(set) var isWorking = false

    /// Whether the alert is settled, and the screen goes.
    @Published private(set) var isSettled = false

    /// What kept the last attempt at settling it from going through.
    @Published var failure: KeyChangeFailure?

    private let contactId: String
    private let callBacks: any ContactCallBacks
    private let contactTask = TaskHandle()
    private let alertTask = TaskHandle()
    private var hadAlert = false

    init(contactId: String, callBacks: any ContactCallBacks) {
        self.contactId = contactId
        self.callBacks = callBacks

        follow(callBacks.contact(id: contactId), owner: self, into: contactTask) { owner, contact in
            owner.contact = contact
        }

        follow(callBacks.keyAlert(of: contactId), owner: self, into: alertTask) { owner, hasAlert in
            if owner.hadAlert, !hasAlert {
                owner.isSettled = true
            }

            owner.hadAlert = owner.hadAlert || hasAlert
        }
    }

    /// Reads the key to verify, again.
    func checkAgain() async {
        check = nil
        check = await callBacks.keyCheck(contactId: contactId)
    }

    /// The user compared `safetyNumber` with the contact, and the digits match.
    func confirm(safetyNumber: String) async {
        await settle { [callBacks, contactId] in await callBacks.confirmKey(contactId: contactId, safetyNumber: safetyNumber) }
    }

    /// The key is one the user verified already, and the alert is settled as they did.
    func finish() async {
        await settle { [callBacks, contactId] in await callBacks.finishKey(contactId: contactId) }
    }

    /// The digits do not match, or there were none to compare.
    func reject() async {
        await settle { [callBacks, contactId] in await callBacks.rejectKey(contactId: contactId) }
    }

    private func settle(_ settling: () async -> KeyChangeFailure?) async {
        guard !isWorking else {
            return
        }

        isWorking = true

        if let failure = await settling() {
            self.failure = failure
        } else {
            isSettled = true
        }

        isWorking = false
    }
}
