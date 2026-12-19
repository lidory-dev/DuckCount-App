import Foundation

/// The groups tab's state, as Android's `GroupListViewModel` holds it.
@MainActor
public final class GroupListViewModel: ObservableObject {
    /// Every group on the device, in the order the shared module gives them, nil until read.
    @Published private(set) var groups: [GroupSummary]?

    private let callBacks: any GroupCallBacks
    private let groupsTask = TaskHandle()

    public init(callBacks: any GroupCallBacks) {
        self.callBacks = callBacks

        follow(callBacks.groups(), owner: self, into: groupsTask) { owner, groups in
            owner.groups = groups
        }
    }

    /// Brings the contacts, the groups and their expenses up to date, which the list shows as they
    /// are stored.
    func refresh() async {
        await callBacks.refresh()
    }
}

/// A group's screen's state, as Android's `GroupDetailViewModel` holds it: the group with its
/// members, how many of its expenses this device cannot read yet, and whether it is gone.
@MainActor
final class GroupDetailViewModel: ObservableObject {
    /// The group as the device holds it, nil until read.
    @Published private(set) var group: GroupDetails?

    /// How many of the group's expenses this device cannot read yet, which the balances leave out.
    @Published private(set) var unreadableExpenseCount = 0

    /// The group's key-change alert, which nothing is added to the group before it is settled.
    @Published private(set) var keyAlert: GroupKeyAlert?

    /// The user's lock-out from the group, which they leave it from for its creator to let them in.
    @Published private(set) var lockOut: GroupLockOut?

    /// Whether the user's leave of the group they are locked out of is under way.
    @Published private(set) var isLeaving = false

    /// What kept the last leave from going through, if it did not.
    @Published private(set) var leaveFailure: GroupFailure?

    /// True once the device holds the group no more: its owner deleted it from here, the user
    /// deleted it from this device, or the server refused its creation. A state rather than an
    /// event: it can happen while the app is in the background, and the screen closes once the
    /// user is back. Android leaves its screen blank then; a split view would keep showing it.
    @Published private(set) var isGone = false

    let groupId: String

    private let callBacks: any GroupCallBacks
    private let groupTask = TaskHandle()
    private let unreadableTask = TaskHandle()
    private let keyAlertTask = TaskHandle()
    private let lockOutTask = TaskHandle()

    init(groupId: String, callBacks: any GroupCallBacks) {
        self.groupId = groupId
        self.callBacks = callBacks

        follow(callBacks.group(id: groupId), owner: self, into: groupTask) { owner, group in
            if let group {
                owner.group = group
            } else {
                owner.isGone = true
            }
        }

        follow(callBacks.unreadableExpenseCount(groupId: groupId), owner: self, into: unreadableTask) { owner, count in
            owner.unreadableExpenseCount = count
        }

        follow(callBacks.keyAlert(groupId: groupId), owner: self, into: keyAlertTask) { owner, alert in
            owner.keyAlert = alert
        }

        follow(callBacks.lockOut(groupId: groupId), owner: self, into: lockOutTask) { owner, lockOut in
            owner.lockOut = lockOut
        }
    }

    /// Takes the user out of the group they are locked out of, once they confirmed it, as its
    /// settings do: the group, read again, shows read-only, until its creator lets them in again.
    func leave() async {
        guard !isLeaving else {
            return
        }

        isLeaving = true
        leaveFailure = nil
        leaveFailure = await callBacks.leave(groupId: groupId)
        isLeaving = false
    }

    /// Whether a settlement can be recorded in the group: one is an expense, which a group the user
    /// is no longer in takes no more of. Not before the group is read either.
    var canSettle: Bool {
        group.map { !$0.isLeft } ?? false
    }

    /// Brings the group and its expenses up to date, which it shows as they are stored meanwhile.
    func refresh() async {
        await callBacks.refreshGroup(id: groupId)
    }
}
