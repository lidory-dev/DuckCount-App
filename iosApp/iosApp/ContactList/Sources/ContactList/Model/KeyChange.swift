import Foundation

// A key-change alert in the conversation with a contact, as Android's `ContactKeyAlertCallBacks`
// tells it: their phone used a key in it that this phone does not trust for them, and nothing they
// send is read until the user verified it.

/// What there is to verify of the key a key-change alert is about.
public enum KeyCheck: Hashable, Sendable {
    /// The safety number of the user and the contact under the key the conversation holds for
    /// them, and whether the user had verified the one under the key they trust.
    case found(safetyNumber: String, wasVerified: Bool)

    /// The key is one the user verified already: there are no digits left to compare, and finishing
    /// settles the alert.
    case trusted

    /// Another phone was asked for what the key is read from, and has yet to answer.
    case waiting

    /// There is no key to verify: the key the user trusts stays.
    case nothingToVerify

    case failed(KeyChangeFailure)
}

/// Why a key-change alert could not be read or settled.
public enum KeyChangeFailure: Error, Hashable, Sendable {
    case noInternet
    case serverUnreachable

    /// The phone trusts the key, and the backup is left to update: confirming again finishes it.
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
            String(localized: "Your phone now trusts this key, but your backup couldn’t be updated. Please try again", bundle: .module)
        case .keyChanged:
            String(localized: "The key changed again. Compare the new digits", bundle: .module)
        case .unknown:
            String(localized: "Something went wrong, please try again", bundle: .module)
        }
    }
}
