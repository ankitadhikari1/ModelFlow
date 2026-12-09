import SwiftUI
import UIKit
import UserNotifications

@main
@MainActor
struct ModelFlowApp: App {
    @UIApplicationDelegateAdaptor(ModelFlowAppDelegate.self) private var appDelegate
    @Environment(\.scenePhase) private var phase
    @StateObject private var inbox = ApprovalInbox.shared

    var body: some Scene {
        WindowGroup {
            ApprovalHome(inbox: inbox)
                .task(id: phase) {
                    guard phase == .active else { return }
                    await inbox.registerIfAuthorized()
                    while !Task.isCancelled {
                        await inbox.reload()
                        try? await Task.sleep(for: .seconds(4))
                    }
                }
        }
    }
}

@MainActor
final class ModelFlowAppDelegate: NSObject, UIApplicationDelegate, UNUserNotificationCenterDelegate {
    func application(_ application: UIApplication,
                     didFinishLaunchingWithOptions launchOptions: [UIApplication.LaunchOptionsKey: Any]? = nil) -> Bool {
        let center = UNUserNotificationCenter.current()
        center.delegate = self
        let review = UNNotificationAction(identifier: PushContract.reviewAction, title: "Review Details",
                                          options: [.foreground, .authenticationRequired])
        let reject = UNNotificationAction(identifier: PushContract.rejectAction, title: "Reject",
                                          options: [.destructive, .authenticationRequired])
        let approve = UNNotificationAction(identifier: PushContract.approveAction, title: "Approve Once",
                                           options: [.authenticationRequired])
        center.setNotificationCategories([
            UNNotificationCategory(identifier: PushContract.reviewCategory, actions: [review, reject],
                                   intentIdentifiers: [], options: [.hiddenPreviewsShowTitle]),
            UNNotificationCategory(identifier: PushContract.inlineCategory, actions: [review, reject, approve],
                                   intentIdentifiers: [], options: [.hiddenPreviewsShowTitle])
        ])
        return true
    }

    func application(_ application: UIApplication, didRegisterForRemoteNotificationsWithDeviceToken token: Data) {
        ApprovalInbox.shared.didRegister(token)
    }

    func application(_ application: UIApplication, didFailToRegisterForRemoteNotificationsWithError error: Error) {
        ApprovalInbox.shared.registrationFailed(error)
    }

    nonisolated func userNotificationCenter(_ center: UNUserNotificationCenter,
                                            willPresent notification: UNNotification) async -> UNNotificationPresentationOptions {
        Task { @MainActor in await ApprovalInbox.shared.reload() }
        return [.banner, .list, .sound]
    }

    nonisolated func userNotificationCenter(_ center: UNUserNotificationCenter,
                                            didReceive response: UNNotificationResponse) async {
        let content = response.notification.request.content
        guard let id = PushContract.approvalID(content.userInfo) else { return }
        let action = response.actionIdentifier
        if action == PushContract.reviewAction || action == UNNotificationDefaultActionIdentifier {
            await ApprovalInbox.shared.review(id)
            return
        }
        guard PushContract.isCurrent(content.userInfo) else { return }

        let decision: ApprovalDecision
        switch action {
        case PushContract.approveAction where content.categoryIdentifier == PushContract.inlineCategory:
            decision = .approve
        case PushContract.rejectAction:
            decision = .reject
        default:
            return
        }
        if !(await ApprovalInbox.shared.decide(decision, id: id)) {
            let message = UNMutableNotificationContent()
            message.title = "ModelFlow decision could not be sent"
            message.body = "Open ModelFlow on your iPhone to check the request."
            try? await center.add(UNNotificationRequest(identifier: "decision-error-\(id)", content: message,
                                                        trigger: nil))
        }
    }
}
