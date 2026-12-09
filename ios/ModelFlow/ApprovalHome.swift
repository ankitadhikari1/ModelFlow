import SwiftUI

@MainActor
struct ApprovalHome: View {
    @ObservedObject var inbox: ApprovalInbox
    @State private var address = ""
    @State private var token = ""

    var body: some View {
        NavigationStack {
            if inbox.connection == nil {
                connectionForm
            } else {
                approvalList
            }
        }
        .tint(Color(red: 18 / 255, green: 100 / 255, blue: 80 / 255))
    }

    private var connectionForm: some View {
        Form {
            Section {
                TextField("Private HTTPS address", text: $address)
                    .textInputAutocapitalization(.never)
                    .keyboardType(.URL)
                    .autocorrectionDisabled()
                SecureField("ModelFlow access token", text: $token)
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()
                Button("Connect") {
                    let enteredToken = token
                    token = ""
                    Task { await inbox.connect(address: address, token: enteredToken) }
                }
                .disabled(address.isEmpty || token.isEmpty || inbox.busy)
            } footer: {
                Text("Enter the private HTTPS address and access token from ModelFlow on your Mac.")
            }
            if let notice = inbox.notice {
                Text(notice).font(.footnote).foregroundStyle(.secondary)
            }
        }
        .navigationTitle("ModelFlow")
    }

    private var approvalList: some View {
        ScrollViewReader { scroll in
            List {
                Section("Notifications") {
                    Text(inbox.alertsMessage).font(.subheadline).foregroundStyle(.secondary)
                    if !inbox.pushReady {
                        Button("Enable or retry alerts") { Task { await inbox.enableAlerts() } }
                    }
                }
                Section("Pending approvals") {
                    if inbox.approvals.isEmpty {
                        Text("No pending approvals.").foregroundStyle(.secondary)
                    }
                    ForEach(inbox.approvals) { approval in
                        ApprovalRow(approval: approval, processing: inbox.processing.contains(approval.id)) { decision in
                            Task { await inbox.decide(decision, id: approval.id) }
                        }
                        .id(approval.id)
                    }
                }
                if let notice = inbox.notice {
                    Text(notice).font(.footnote).foregroundStyle(.secondary)
                }
            }
            .refreshable { await inbox.reload() }
            .onChange(of: inbox.focusedApproval, initial: true) { _, selected in
                if let selected { scroll.scrollTo(selected, anchor: .center) }
            }
            .onChange(of: inbox.approvals.map(\.id)) { _, ids in
                if let selected = inbox.focusedApproval, ids.contains(selected) {
                    scroll.scrollTo(selected, anchor: .center)
                }
            }
            .navigationTitle("ModelFlow")
            .toolbar {
                Button("Disconnect") { Task { await inbox.disconnect() } }
                    .disabled(inbox.busy || !inbox.processing.isEmpty)
            }
        }
    }
}

private struct ApprovalRow: View {
    let approval: PendingApproval
    let processing: Bool
    let decide: (ApprovalDecision) -> Void

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            Text(approval.action)
                .font(.system(.body, design: .monospaced))
                .textSelection(.enabled)
            Text("Expires at \(approval.expiresAt.formatted(date: .omitted, time: .shortened))")
                .font(.caption)
                .foregroundStyle(.secondary)
            HStack {
                Button("Reject", role: .destructive) { decide(.reject) }
                    .buttonStyle(.bordered)
                Button("Approve Once") { decide(.approve) }
                    .buttonStyle(.borderedProminent)
            }
            .disabled(processing || approval.expiresAt <= .now)
        }
        .padding(.vertical, 4)
    }
}
