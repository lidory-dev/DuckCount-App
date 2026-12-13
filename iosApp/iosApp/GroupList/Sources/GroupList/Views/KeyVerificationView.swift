import AppColors
import AppFonts
import SwiftUI

/// Where the user settles a group's key-change alert, as Android's `GroupKeyVerificationScreen`:
/// they compare the safety number of the key the group holds for the member with the one the
/// member's phone shows, then trust it, which has the group rejoined under it, or not, which has
/// them leave the group, or, its creator, remove the member. Closes once the alert is settled.
struct KeyVerificationView: View {
    @StateObject private var viewModel: KeyVerificationViewModel
    @Environment(\.dismiss) private var dismiss
    @State private var isConfirmingReject = false

    init(groupId: String, callBacks: any GroupCallBacks) {
        _viewModel = StateObject(wrappedValue: KeyVerificationViewModel(groupId: groupId, callBacks: callBacks))
    }

    private var name: String {
        viewModel.alert?.memberName ?? String(localized: "this member", bundle: .module)
    }

    private var isCreator: Bool {
        viewModel.alert?.isCreator ?? false
    }

    private var rejectLabel: String {
        isCreator
            ? String(localized: "Remove \(name)", bundle: .module)
            : String(localized: "Leave the group", bundle: .module)
    }

    private var rejectConfirmation: String {
        isCreator
            ? String(localized: "\(name) will be removed from the group, and your phone keeps trusting the key it had for them. Anything the other members added or changed in the group since that change will be lost for everyone.", bundle: .module)
            : String(localized: "You’ll leave the group, and your phone keeps trusting the key it had for \(name). Only the person who created the group can add you back.", bundle: .module)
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
                    "A change in this group gives \(name) a key your phone doesn’t know. Either their key really changed, or someone is passing their own key off as theirs.",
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
            Text(rejectConfirmation)
        }
        .alert(
            Text("Key change", bundle: .module),
            isPresented: Binding(get: { viewModel.failure != nil }, set: { if !$0 { viewModel.failure = nil } }),
            presenting: viewModel.failure
        ) { _ in
            Button(String(localized: "OK", bundle: .module)) {}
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
            KeySafetyNumberGrid(safetyNumber: safetyNumber)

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
            Text("Since this alert, you verified a new key for \(name), which your phone now trusts. There’s nothing more to compare.", bundle: .module)

            ConfirmButton(Text("Finish", bundle: .module), isLoading: viewModel.isWorking) {
                Task { await viewModel.finish() }
            }

        case .waiting:
            Text("Your phone asked another member’s phone for the group’s details. Check again in a moment.", bundle: .module)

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

/// The safety number of a key-change alert, its twelve groups of five digits in lines of four,
/// monospaced, read by a screen reader as one, as the contact's screen shows one.
private struct KeySafetyNumberGrid: View {
    let safetyNumber: String

    var body: some View {
        let groups = safetyNumber.split(separator: " ").map(String.init)

        ViewThatFits(in: .horizontal) {
            ForEach([4, 3, 2, 1], id: \.self) { perLine in
                Grid(horizontalSpacing: 20, verticalSpacing: 16) {
                    ForEach(Array(stride(from: 0, to: groups.count, by: perLine)), id: \.self) { start in
                        GridRow {
                            ForEach(start..<min(start + perLine, groups.count), id: \.self) { index in
                                Text(verbatim: groups[index])
                                    .font(.title3.monospaced())
                                    .fixedSize()
                            }
                        }
                    }
                }
            }
        }
        .padding(24)
        .frame(maxWidth: .infinity)
        .background(AppColors.surfaceContainerHighest, in: .rect(cornerRadius: 16))
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(Text("Safety number: \(groups.joined(separator: ", "))", bundle: .module))
    }
}
