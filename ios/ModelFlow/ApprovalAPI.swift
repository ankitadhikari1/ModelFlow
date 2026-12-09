import Foundation

struct ModelFlowConnection: Codable, Equatable, Sendable {
    let baseURL: URL
    let token: String

    init(address: String, token: String) throws {
        guard var parsed = URLComponents(string: address.trimmingCharacters(in: .whitespacesAndNewlines)),
              parsed.scheme?.lowercased() == "https", let host = parsed.host, !host.isEmpty,
              parsed.user == nil, parsed.password == nil, parsed.query == nil, parsed.fragment == nil,
              parsed.path.isEmpty || parsed.path == "/" else {
            throw ApprovalAPI.Failure.invalidAddress
        }
        parsed.path = ""
        guard let url = parsed.url else { throw ApprovalAPI.Failure.invalidAddress }
        let cleaned = token.trimmingCharacters(in: .whitespacesAndNewlines)
        guard cleaned.range(of: "^[A-Za-z0-9_-]{32,}$", options: .regularExpression) != nil else {
            throw ApprovalAPI.Failure.invalidToken
        }
        self.baseURL = url
        self.token = cleaned
    }
}

struct PendingApproval: Decodable, Identifiable, Sendable {
    let id: UUID
    let action: String
    let expiresAt: Date
}

enum ApprovalDecision: String, Encodable, Sendable {
    case approve
    case reject
}

struct ApprovalAPI: Sendable {
    enum Failure: LocalizedError {
        case invalidAddress, invalidToken, badResponse, closedRequest, pushUnavailable, status(Int)

        var errorDescription: String? {
            switch self {
            case .invalidAddress: "Enter a private HTTPS address from your Mac."
            case .invalidToken, .status(401): "Check the access token from ModelFlow on your Mac."
            case .badResponse: "ModelFlow returned an unexpected response."
            case .closedRequest: "This approval has already been handled or expired."
            case .pushUnavailable: "Enable APNs on your Mac before registering this iPhone."
            case .status(let status): "ModelFlow returned HTTP \(status)."
            }
        }
    }

    private struct Registration: Encodable {
        let token: String
        let encryptionKey: String
    }

    private struct Decision: Encodable {
        let decision: ApprovalDecision
    }

    private final class RefuseRedirects: NSObject, URLSessionTaskDelegate, @unchecked Sendable {
        func urlSession(_ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
                        newRequest request: URLRequest, completionHandler: @escaping (URLRequest?) -> Void) {
            completionHandler(nil)
        }
    }

    private static let session: URLSession = {
        let config = URLSessionConfiguration.ephemeral
        config.httpShouldSetCookies = false
        config.urlCache = nil
        config.timeoutIntervalForRequest = 10
        config.timeoutIntervalForResource = 15
        return URLSession(configuration: config, delegate: RefuseRedirects(), delegateQueue: nil)
    }()

    let connection: ModelFlowConnection

    func approvals() async throws -> [PendingApproval] {
        let decoder = JSONDecoder()
        decoder.dateDecodingStrategy = .custom { decoder in
            let value = try decoder.singleValueContainer()
            if let epoch = try? value.decode(Double.self) {
                return Date(timeIntervalSince1970: abs(epoch) >= 100_000_000_000 ? epoch / 1000 : epoch)
            }
            let date = try value.decode(String.self)
            let parser = ISO8601DateFormatter()
            parser.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
            if let result = parser.date(from: date) { return result }
            parser.formatOptions = [.withInternetDateTime]
            if let result = parser.date(from: date) { return result }
            throw DecodingError.dataCorruptedError(in: value, debugDescription: "Invalid approval expiry")
        }
        return try decoder.decode([PendingApproval].self, from: await send("/api/approvals"))
    }

    func decide(_ decision: ApprovalDecision, id: UUID) async throws {
        do {
            _ = try await send("/api/approvals/\(id.uuidString)/decision", method: "POST",
                               body: JSONEncoder().encode(Decision(decision: decision)))
        } catch Failure.status(404), Failure.status(409) {
            throw Failure.closedRequest
        }
    }

    func register(token: String, identity: PushIdentity) async throws {
        do {
            let registration = Registration(token: token, encryptionKey: identity.key.base64EncodedString())
            _ = try await send("/api/push/devices/\(identity.id.uuidString)", method: "PUT",
                               body: JSONEncoder().encode(registration))
        } catch Failure.status(404) {
            throw Failure.pushUnavailable
        }
    }

    func unregister(_ id: UUID) async throws {
        _ = try await send("/api/push/devices/\(id.uuidString)", method: "DELETE")
    }

    private func send(_ path: String, method: String = "GET", body: Data? = nil) async throws -> Data {
        guard var target = URLComponents(url: connection.baseURL, resolvingAgainstBaseURL: false) else {
            throw Failure.invalidAddress
        }
        target.path = path
        guard let url = target.url else { throw Failure.invalidAddress }
        var request = URLRequest(url: url)
        request.httpMethod = method
        request.setValue("Bearer \(connection.token)", forHTTPHeaderField: "Authorization")
        if let body {
            request.setValue("application/json", forHTTPHeaderField: "Content-Type")
            request.httpBody = body
        }
        let (data, response) = try await Self.session.data(for: request)
        guard let http = response as? HTTPURLResponse else { throw Failure.badResponse }
        guard (200..<300).contains(http.statusCode) else { throw Failure.status(http.statusCode) }
        return data
    }
}
