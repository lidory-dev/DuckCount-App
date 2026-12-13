import AppColors
import AppFonts
import SwiftUI

/// Where the user settles a key-change alert in the conversation with a contact, as Android's
/// `ContactKeyVerificationScreen`: they compare the safety number of the key the conversation holds
/// for them with the one their phone shows, then trust it, which has what they sent in the
/// conversation read, or not, which has it deleted and the contact blocked. Closes once the alert is
/// settled.
struct ContactKeyVerificationView: View {
    @StateObject private var viewModel: ContactKeyVerificationViewModel
    @Environment(\.dismiss) private var dismiss
    @State private var isConfirmingReject = false

    init(contactId: String, callBacks: any ContactCallBacks) {
        _viewModel = StateObject(wrappedValue: ContactKeyVerificationViewModel(contactId: contactId, callBacks: callBacks))
    }

    private var name: String {
        viewModel.contact?.displayName ?? String(localized: "this person", bundle: .module)
    }

    private var rejectLabel: String {
        String(localized: "Block \(name)", bundle: .module)
    }

    var body: some View {
        ScrollView {
            VStack(spacing: 20) {
                Image(systemName: "exclamationmark.octagon.fill")
                    .font(.largeTitle)
                    .foregroundStyle(AppColors.error)

                Text("Verify \(name)’s key", bundle: .module)
                    .font(.app(.title2))

                Text(
                    "\(name)’s phone used a key your phone doesn’t know in your conversation. Either their key really changed, or someone is passing their own key off as theirs.",
                    bundle: .module
                )

                check

                if viewModel.check != nil {
                    Button(role: .destructive) {
                        isConfirmingReject = true
                    } label: {
                        if case .found = viewModel.check {
                            Text("The digits don’t match", bundle: .module)
                        } else {
                            Text(rejectLabel)
                        }
                    }
                    .buttonStyle(.bordered)
                    .disabled(viewModel.isWorking)
                }
            }
            .multilineTextAlignment(.center)
            .padding()
        }
        .navigationTitle(Text("Key change", bundle: .module))
        .navigationBarTitleDisplayMode(.inline)
        .task {
            await viewModel.checkAgain()
        }
        .onChange(of: viewModel.isSettled) { _, isSettled in
            if isSettled {
                dismiss()
            }
        }
        .confirmationDialog(rejectLabel, isPresented: $isConfirmingReject, titleVisibility: .visible) {
            Button(rejectLabel, role: .destructive) {
                Task { await viewModel.reject() }
            }
        } message: {
            Text(
                "Your conversation with \(name) will be deleted, and they’ll be blocked on this phone. Your phone keeps trusting the key it had for them.",
                bundle: .module
            )
        }
        .alert(
            Text("Key change", bundle: .module),
            isPresented: Binding(get: { viewModel.failure != nil }, set: { if !$0 { viewModel.failure = nil } }),
            presenting: viewModel.failure
        ) { _ in
            Button(role: .cancel) {} label: {
                Text("OK", bundle: .module)
            }
        } message: { failure in
            Text(failure.message)
        }
    }

    @ViewBuilder
    private var check: some View {
        switch viewModel.check {
        case nil:
            ProgressView()

        case .found(let safetyNumber, let wasVerified):
            SafetyNumberGrid(safetyNumber: safetyNumber)

            Text("Compare these digits with the ones \(name)’s phone shows for you, in person or on a call you trust.", bundle: .module)
                .foregroundStyle(AppColors.onSurfaceVariant)

            if wasVerified {
                Text("You had verified \(name)’s previous key. Unless they replaced their phone or their account, someone may be standing between you.", bundle: .module)
                    .foregroundStyle(AppColors.error)
            }

            Text("If the digits match, this key replaces \(name)’s key everywhere on this phone: any other group or conversation still holding the old one will ask you again.", bundle: .module)
                .font(.app(.footnote))
                .foregroundStyle(AppColors.onSurfaceVariant)

            ConfirmButton(Text("The digits match", bundle: .module), isLoading: viewModel.isWorking) {
                Task { await viewModel.confirm(safetyNumber: safetyNumber) }
            }

        case .trusted:
            Text("Your phone already trusts this key for \(name): you verified it before. There’s nothing more to compare.", bundle: .module)

            ConfirmButton(Text("Finish", bundle: .module), isLoading: viewModel.isWorking) {
                Task { await viewModel.finish() }
            }

        case .waiting:
            Button {
                Task { await viewModel.checkAgain() }
            } label: {
                Text("Check again", bundle: .module)
            }
            .buttonStyle(.bordered)

        case .nothingToVerify:
            Text("This key can no longer be tied to the change that raised the alert, so there’s nothing to compare. Your phone keeps trusting the key it had for \(name).", bundle: .module)

        case .failed(let failure):
            Text(failure.message)

            Button {
                Task { await viewModel.checkAgain() }
            } label: {
                Text("Check again", bundle: .module)
            }
            .buttonStyle(.bordered)
        }
    }
}
