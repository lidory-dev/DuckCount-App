import Foundation

// A key-change alert in a group, as Android's `KeyAlert` and `KeyChangeCheck` model it: a change in
// the group holds a member under a key this phone does not trust for them, and nothing is written
// in the group until the user verified it.

/// A group's key-change alert.
public struct GroupKeyAlert: Hashable, Sendable {
    /// The member the key is for, or nil while the device has yet to read their name.
    public let memberName: String?

    /// Whether the user created the group, who removes the member rather than leave it.
    public let isCreator: Bool

    public init(memberName: String?, isCreator: Bool) {
        self.memberName = memberName
        self.isCreator = isCreator
    }
}

/// The user's lock-out from a group, as Android's `LockOut`: their key changed since a phone of
/// theirs was last in it, so this one cannot rejoin it, and nothing is written in it. A member
/// leaves it for its creator to let them in again; nobody can let its creator in again.
public struct GroupLockOut: Hashable, Sendable {
    /// The group's creator, or nil while the device has yet to read their name.
    public let creatorName: String?

    /// Whether the user created the group.
    public let isCreator: Bool

    public init(creatorName: String?, isCreator: Bool) {
        self.creatorName = creatorName
        self.isCreator = isCreator
    }
}

/// What there is to verify of the key a key-change alert is about.
public enum KeyCheck: Hashable, Sendable {
    /// The safety number of the user and the member under the key the group holds for them, and
    /// whether the user had verified the one under the key they trust.
    case found(safetyNumber: String, wasVerified: Bool)

    /// The user verified a new key for the member since the alert was raised: there are no digits
    /// left to compare, and finishing settles the alert.
    case trusted

    /// Another member's phone was asked for the group's details, and has yet to answer.
    case waiting

    /// There is no key to verify: the key the user trusts stays.
    case nothingToVerify

    case failed(KeyChangeFailure)
}

/// Why a key-change alert could not be read or settled.
public enum KeyChangeFailure: Error, Hashable, Sendable {
    case noInternet
    case serverUnreachable

    /// The backup could not be updated, so nothing changed: the user confirms again.
    case backup

    /// The key changed since its digits were shown.
    case keyChanged

    case unknown
}

extension KeyChangeFailure {
    /// What the screen says of it, as Android's key-change messages do.
    var message: String {
        switch self {
        case .noInternet:
            String(localized: "No connection, check your network and try again", bundle: .module)
        case .serverUnreachable:
            String(localized: "The server couldn’t be reached, please try again", bundle: .module)
        case .backup:
            String(localized: "Your backup couldn’t be updated, so nothing changed. Please try again", bundle: .module)
        case .keyChanged:
            String(localized: "The key changed again. Compare the new digits", bundle: .module)
        case .unknown:
            String(localized: "Something went wrong, please try again", bundle: .module)
        }
    }
}
