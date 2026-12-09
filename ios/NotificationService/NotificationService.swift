import Foundation
import UserNotifications

final class NotificationService: UNNotificationServiceExtension {
    private let lock = NSLock()
    private var completion: ((UNNotificationContent) -> Void)?
    private var original: UNNotificationContent?

    override func didReceive(_ request: UNNotificationRequest,
                             withContentHandler handler: @escaping (UNNotificationContent) -> Void) {
        lock.lock()
        completion = handler
        original = request.content
        lock.unlock()

        guard let identity = try? PushIdentity.load(),
              let action = PushContract.openAction(request.content.userInfo, key: identity.key),
              let content = request.content.mutableCopy() as? UNMutableNotificationContent else {
            finish(with: request.content)
            return
        }
        content.body = action
        content.categoryIdentifier = PushContract.inlineCategory
        finish(with: content)
    }

    override func serviceExtensionTimeWillExpire() {
        lock.lock()
        let fallback = original
        lock.unlock()
        if let fallback { finish(with: fallback) }
    }

    private func finish(with content: UNNotificationContent) {
        lock.lock()
        let handler = completion
        completion = nil
        original = nil
        lock.unlock()
        handler?(content)
    }
}
