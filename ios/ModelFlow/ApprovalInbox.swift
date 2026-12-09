import Foundation
import SwiftUI
import UIKit
import UserNotifications

@MainActor
final class ApprovalInbox: ObservableObject {
    static let shared = ApprovalInbox()

    @Published private(set) var connection: ModelFlowConnection?
    @Published private(set) var approvals: [PendingApproval] = []
    @Published private(set) var processing: Set<UUID> = []
    @Published private(set) var busy = false
    @Published private(set) var pushReady = false
    @Published private(set) var notice: String?
    @Published private(set) var alertsMessage = "Enable alerts to approve from your iPhone or paired Apple Watch."
    @Published private(set) var focusedApproval: UUID?

    private var registration: Task<Void, Never>?
    private var refreshNumber = 0
    private var disconnecting = false

    private init() {
        do {
            if let data = try KeychainStore.read("connection", group: try Self.connectionGroup()) {
                connection = try JSONDecoder().decode(ModelFlowConnection.self, from: data)
            }
        } catch {
            notice = error.localizedDescription
        }
    }

    func connect(address: String, token: String) async {
        guard !busy else { return }
        busy = true
        notice = nil
        defer { busy = false }
        do {
            let proposed = try ModelFlowConnection(address: address, token: token)
            let pending = try await ApprovalAPI(connection: proposed).approvals()
            try KeychainStore.write(JSONEncoder().encode(proposed), account: "connection",
                                    group: try Self.connectionGroup())
            connection = proposed
            approvals = pending
            await registerIfAuthorized()
        } catch {
            notice = error.localizedDescription
        }
    }

    func disconnect() async {
        guard !busy, let connection else { return }
        busy = true
        disconnecting = true
        defer {
            disconnecting = false
            busy = false
        }
        await registration?.value
        do {
            if let identity = try PushIdentity.load() {
                do {
                    try await ApprovalAPI(connection: connection).unregister(identity.id)
                } catch ApprovalAPI.Failure.status(404) {
                    // The Mac has the APNs routes disabled.
                }
            }
            UIApplication.shared.unregisterForRemoteNotifications()
            try PushIdentity.clear()
            try KeychainStore.remove("connection", group: try Self.connectionGroup())
            self.connection = nil
            approvals = []
            pushReady = false
            notice = nil
            UNUserNotificationCenter.current().removeAllDeliveredNotifications()
        } catch {
            notice = error.localizedDescription
        }
    }

    func reload() async {
        guard let connection else { return }
        refreshNumber += 1
        let number = refreshNumber
        do {
            let result = try await ApprovalAPI(connection: connection).approvals()
            guard self.connection == connection, refreshNumber == number else { return }
            approvals = result
        } catch {
            guard self.connection == connection, refreshNumber == number, !Task.isCancelled else { return }
            notice = error.localizedDescription
        }
    }

    func enableAlerts() async {
        do {
            let center = UNUserNotificationCenter.current()
            let allowed = try await center.requestAuthorization(options: [.alert, .sound])
            if allowed {
                await registerIfAuthorized()
            } else {
                alertsMessage = "Allow notifications for ModelFlow in iPhone Settings."
            }
        } catch {
            alertsMessage = error.localizedDescription
        }
    }

    func registerIfAuthorized() async {
        guard connection != nil, !disconnecting else { return }
        let settings = await UNUserNotificationCenter.current().notificationSettings()
        guard connection != nil, !disconnecting else { return }
        switch settings.authorizationStatus {
        case .authorized, .provisional, .ephemeral:
            if !pushReady { alertsMessage = "Registering this iPhone…" }
            UIApplication.shared.registerForRemoteNotifications()
        case .denied:
            pushReady = false
            alertsMessage = "Allow notifications for ModelFlow in iPhone Settings."
        default:
            break
        }
    }

    func didRegister(_ data: Data) {
        guard !disconnecting, let connection else { return }
        let token = data.map { String(format: "%02x", $0) }.joined()
        let previous = registration
        registration = Task {
            await previous?.value
            guard self.connection == connection, !disconnecting else { return }
            do {
                let identity = try PushIdentity.loadOrCreate()
                try await ApprovalAPI(connection: connection).register(token: token, identity: identity)
                if self.connection == connection {
                    pushReady = true
                    alertsMessage = "This iPhone is registered for approval alerts."
                }
            } catch {
                if self.connection == connection {
                    pushReady = false
                    alertsMessage = error.localizedDescription
                }
            }
        }
    }

    func registrationFailed(_ error: Error) {
        pushReady = false
        alertsMessage = error.localizedDescription
    }

    func review(_ id: UUID) async {
        focusedApproval = id
        await reload()
        if connection != nil, !approvals.contains(where: { $0.id == id }) {
            notice = "This approval is no longer pending."
        }
    }

    @discardableResult
    func decide(_ decision: ApprovalDecision, id: UUID) async -> Bool {
        guard let connection else {
            notice = "Connect this iPhone to ModelFlow before responding."
            return false
        }
        guard processing.insert(id).inserted else { return true }
        defer { processing.remove(id) }
        let api = ApprovalAPI(connection: connection)
        do {
            try await api.decide(decision, id: id)
            notice = decision == .approve ? "Approved once." : "Rejected."
        } catch ApprovalAPI.Failure.closedRequest {
            notice = ApprovalAPI.Failure.closedRequest.localizedDescription
        } catch {
            notice = "Couldn't submit the decision. \(error.localizedDescription)"
            return false
        }
        approvals.removeAll { $0.id == id }
        await dismissNotification(id)
        return true
    }

    private func dismissNotification(_ id: UUID) async {
        let center = UNUserNotificationCenter.current()
        let identifiers = await center.deliveredNotifications()
            .filter { PushContract.approvalID($0.request.content.userInfo) == id }
            .map(\.request.identifier)
        center.removeDeliveredNotifications(withIdentifiers: identifiers)
    }

    private static func connectionGroup() throws -> String {
        guard let group = Bundle.main.object(forInfoDictionaryKey: "ModelFlowConnectionKeychainGroup") as? String else {
            throw KeychainStore.Error.missingAccessGroup
        }
        return group
    }
}
