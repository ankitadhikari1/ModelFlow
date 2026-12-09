import CryptoKit
import Foundation
import Security

enum PushContract {
    static let reviewCategory = "MODELFLOW_REVIEW_APPROVAL"
    static let inlineCategory = "MODELFLOW_INLINE_APPROVAL"
    static let reviewAction = "MODELFLOW_REVIEW"
    static let approveAction = "MODELFLOW_APPROVE_ONCE"
    static let rejectAction = "MODELFLOW_REJECT"

    static func approvalID(_ info: [AnyHashable: Any]) -> UUID? {
        (info["approvalId"] as? String).flatMap(UUID.init(uuidString:))
    }

    static func isCurrent(_ info: [AnyHashable: Any], now: Date = .now) -> Bool {
        guard let expiry = info["expiresAt"] as? NSNumber else { return false }
        return expiry.doubleValue > now.timeIntervalSince1970
    }

    static func openAction(_ info: [AnyHashable: Any], key: Data) -> String? {
        guard isCurrent(info), let id = approvalID(info), key.count == 32,
              let encoded = info["sealedAction"] as? String,
              let combined = Data(base64Encoded: encoded),
              let box = try? AES.GCM.SealedBox(combined: combined),
              let clear = try? AES.GCM.open(box, using: SymmetricKey(data: key),
                                            authenticating: Data(id.uuidString.lowercased().utf8)),
              let action = String(data: clear, encoding: .utf8), !action.isEmpty else {
            return nil
        }
        return action
    }
}

struct PushIdentity: Codable {
    let id: UUID
    let key: Data

    static func load() throws -> PushIdentity? {
        guard let group = accessGroup else { throw KeychainStore.Error.missingAccessGroup }
        guard let data = try KeychainStore.read("push-identity", group: group) else { return nil }
        return try JSONDecoder().decode(PushIdentity.self, from: data)
    }

    static func loadOrCreate() throws -> PushIdentity {
        if let saved = try load() { return saved }
        guard let group = accessGroup else { throw KeychainStore.Error.missingAccessGroup }
        let identity = PushIdentity(id: UUID(), key: SymmetricKey(size: .bits256).withUnsafeBytes { Data($0) })
        try KeychainStore.write(JSONEncoder().encode(identity), account: "push-identity", group: group)
        return identity
    }

    static func clear() throws {
        guard let group = accessGroup else { throw KeychainStore.Error.missingAccessGroup }
        try KeychainStore.remove("push-identity", group: group)
    }

    private static var accessGroup: String? {
        Bundle.main.object(forInfoDictionaryKey: "ModelFlowNotificationKeychainGroup") as? String
    }
}

enum KeychainStore {
    enum Error: LocalizedError {
        case operation(OSStatus)
        case missingAccessGroup

        var errorDescription: String? {
            switch self {
            case .operation(let code): "Keychain operation failed (\(code))."
            case .missingAccessGroup: "Set up the shared notification Keychain group in Xcode."
            }
        }
    }

    static func read(_ account: String, group: String? = nil) throws -> Data? {
        var request = query(account, group: group)
        request[kSecReturnData as String] = true
        request[kSecMatchLimit as String] = kSecMatchLimitOne
        var item: CFTypeRef?
        let result = SecItemCopyMatching(request as CFDictionary, &item)
        if result == errSecItemNotFound { return nil }
        guard result == errSecSuccess else { throw Error.operation(result) }
        return item as? Data
    }

    static func write(_ data: Data, account: String, group: String? = nil) throws {
        let request = query(account, group: group)
        let values: [String: Any] = [
            kSecValueData as String: data,
            kSecAttrAccessible as String: kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
        ]
        var result = SecItemUpdate(request as CFDictionary, values as CFDictionary)
        if result == errSecItemNotFound {
            let item = request.merging(values) { _, new in new }
            result = SecItemAdd(item as CFDictionary, nil)
        }
        guard result == errSecSuccess else { throw Error.operation(result) }
    }

    static func remove(_ account: String, group: String? = nil) throws {
        let result = SecItemDelete(query(account, group: group) as CFDictionary)
        guard result == errSecSuccess || result == errSecItemNotFound else { throw Error.operation(result) }
    }

    private static func query(_ account: String, group: String?) -> [String: Any] {
        var result: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: "ModelFlowCompanion",
            kSecAttrAccount as String: account
        ]
        if let group { result[kSecAttrAccessGroup as String] = group }
        return result
    }
}
