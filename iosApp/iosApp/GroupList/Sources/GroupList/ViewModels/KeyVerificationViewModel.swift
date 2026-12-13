import Foundation

/// Where the user settles the key-change alert of the group `groupId`, as Android's
/// `GroupKeyVerificationViewModel`.
@MainActor
final class KeyVerificationViewModel: ObservableObject {
    /// The alert, nil until read, or once settled.
    @Published private(set) var alert: GroupKeyAlert?

    @Published private(set) var check: KeyCheck?

    /// Whether the alert is being settled, which the user cannot start twice.
    @Published private(set) var isWorking = false

    /// Whether the alert is settled, and the screen goes.
    @Published private(set) var isSettled = false

    /// What kept the last attempt at settling it from going through.
    @Published var failure: KeyChangeFailure?

    private let groupId: String
    private let callBacks: any GroupCallBacks
    private let alertTask = TaskHandle()

    init(groupId: String, callBacks: any GroupCallBacks) {
        self.groupId = groupId
        self.callBacks = callBacks

        follow(callBacks.keyAlert(groupId: groupId), owner: self, into: alertTask) { owner, alert in
            if owner.alert != nil, alert == nil {
                owner.isSettled = true
            }

            owner.alert = alert
        }
    }

    /// Reads the key to verify, again.
    func checkAgain() async {
        check = nil
        check = await callBacks.keyCheck(groupId: groupId)
    }

    /// The user compared `safetyNumber` with the member, and the digits match.
    func confirm(safetyNumber: String) async {
        await settle { [callBacks, groupId] in await callBacks.confirmKey(groupId: groupId, safetyNumber: safetyNumber) }
    }

    /// The user verified a new key for the member since the alert, which is settled as they did.
    func finish() async {
        await settle { [callBacks, groupId] in await callBacks.finishKey(groupId: groupId) }
    }

    /// The digits do not match, or there were none to compare.
    func reject() async {
        await settle { [callBacks, groupId] in await callBacks.rejectKey(groupId: groupId) }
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
