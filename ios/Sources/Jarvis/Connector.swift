import Foundation

enum ConnectorError: String, Error, Equatable, Sendable {
    case address, token, keychain, unauthorized, offline, timeout, certificate
    case redirect, incompatible, unavailable, tooLarge, missingAsset, unreadable

    static func describe(_ error: Error) -> ConnectorError {
        if let typed = error as? ConnectorError { return typed }
        guard let error = error as? URLError else { return .offline }
        switch error.code {
        case .timedOut: return .timeout
        case .secureConnectionFailed, .serverCertificateHasBadDate, .serverCertificateUntrusted,
             .serverCertificateHasUnknownRoot, .serverCertificateNotYetValid, .clientCertificateRejected,
             .clientCertificateRequired, .appTransportSecurityRequiresSecureConnection:
            return .certificate
        default: return .offline
        }
    }
}

/// The origin and bearer token are one credential. Never attach an old token to an edited address.
struct Credential: Codable, Equatable, Sendable, CustomStringConvertible, CustomDebugStringConvertible {
    let origin: URL
    private let token: String
    var description: String { "Jarvis credential (redacted)" }
    var debugDescription: String { description }

    init(address: String, token: String) throws {
        let input = address.trimmingCharacters(in: .whitespacesAndNewlines)
        guard let url = URLComponents(string: input),
              url.scheme?.lowercased() == "https",
              url.user == nil, url.password == nil, url.query == nil, url.fragment == nil,
              url.path.isEmpty || url.path == "/", let host = url.host, !host.isEmpty,
              !input.contains("%"), !input.contains("\\"), !input.contains(where: \.isWhitespace),
              !input.trimmingCharacters(in: CharacterSet(charactersIn: "/")).hasSuffix(":"),
              (1...65535).contains(url.port ?? 443), let origin = url.url else {
            throw ConnectorError.address
        }
        let value = token.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !value.isEmpty, value.utf8.count <= 4096,
              value.utf8.allSatisfy({ 33...126 ~= $0 }) else { throw ConnectorError.token }
        self.origin = origin
        self.token = value
    }

    init(from decoder: Decoder) throws {
        let fields = try decoder.container(keyedBy: CodingKeys.self)
        try self.init(address: fields.decode(String.self, forKey: .origin),
                      token: fields.decode(String.self, forKey: .token))
    }

    func request(_ resource: Resource) throws -> URLRequest {
        let path = try resource.path()
        guard let url = URL(string: path, relativeTo: origin)?.absoluteURL else {
            throw ConnectorError.address
        }
        var request = URLRequest(url: url, cachePolicy: .reloadIgnoringLocalCacheData)
        request.httpMethod = "GET"
        request.setValue("Bearer " + token, forHTTPHeaderField: "Authorization")
        return request
    }
}

/// Only literal read endpoints. The iPhone never joins the single active glasses WebSocket.
enum Resource: Sendable, Hashable {
    case status
    case history(limit: Int)
    case recording(String)
    case photo(String)

    func path() throws -> String {
        switch self {
        case .status: return "/api/v1/status"
        case .history(let limit): return "/api/v1/history?limit=\(min(200, max(1, limit)))"
        case .recording(let name):
            guard name.wholeMatch(of: /utt_[A-Za-z0-9_-]+\.(wav|m4a)/) != nil else {
                throw ConnectorError.missingAsset
            }
            return "/api/v1/recordings/" + name
        case .photo(let name):
            guard name.wholeMatch(of: /[a-zA-Z0-9_.-]+\.(jpg|jpeg|png)/.ignoresCase()) != nil else {
                throw ConnectorError.missingAsset
            }
            return "/api/v1/photos/" + name
        }
    }

    var byteLimit: Int {
        switch self {
        case .status: 2 << 20
        case .history: 10 << 20
        case .photo, .recording: 24 << 20
        }
    }

    func validate(_ response: URLResponse) throws {
        guard let http = response as? HTTPURLResponse else { throw ConnectorError.incompatible }
        switch http.statusCode {
        case 200: break
        case 300...399: throw ConnectorError.redirect
        case 401, 403: throw ConnectorError.unauthorized
        case 404:
            switch self {
            case .photo, .recording: throw ConnectorError.missingAsset
            default: throw ConnectorError.incompatible
            }
        default: throw ConnectorError.unavailable
        }
        let mime = (http.mimeType ?? "").lowercased()
        switch self {
        case .status, .history:
            guard mime == "application/json" else { throw ConnectorError.incompatible }
        case .recording:
            guard ["audio/wav", "audio/mp4"].contains(mime) else { throw ConnectorError.unreadable }
        case .photo:
            guard ["image/png", "image/jpeg"].contains(mime) else { throw ConnectorError.unreadable }
        }
        guard http.expectedContentLength <= byteLimit else { throw ConnectorError.tooLarge }
    }
}

final class NoRedirect: NSObject, URLSessionTaskDelegate {
    func urlSession(_ session: URLSession, task: URLSessionTask,
                    willPerformHTTPRedirection response: HTTPURLResponse,
                    newRequest request: URLRequest) async -> URLRequest? { nil }
}

protocol Reader: Sendable {
    func status() async throws -> Snapshot
    func history(limit: Int) async throws -> [Entry]
    func data(_ resource: Resource) async throws -> Data
}

struct Connector: Reader {
    private let credential: Credential
    private let session: URLSession

    init(_ credential: Credential, configuration: URLSessionConfiguration = .ephemeral) {
        self.credential = credential
        configuration.urlCache = nil
        configuration.urlCredentialStorage = nil
        configuration.httpCookieStorage = nil
        configuration.httpShouldSetCookies = false
        configuration.timeoutIntervalForRequest = 20
        configuration.timeoutIntervalForResource = 45
        session = URLSession(configuration: configuration)
    }

    func data(_ resource: Resource) async throws -> Data {
        let request = try credential.request(resource)
        let (stream, response) = try await session.bytes(for: request, delegate: NoRedirect())
        do {
            try resource.validate(response)
            var body = Data()
            if response.expectedContentLength > 0 {
                body.reserveCapacity(Int(response.expectedContentLength))
            }
            for try await byte in stream {
                if body.count % 16384 == 0 { try Task.checkCancellation() }
                guard body.count < resource.byteLimit else { throw ConnectorError.tooLarge }
                body.append(byte)
            }
            return body
        } catch {
            stream.task.cancel()
            throw error
        }
    }

    func status() async throws -> Snapshot {
        let payload = try await data(.status)
        guard let snapshot = try? JSONDecoder().decode(Snapshot.self, from: payload), snapshot.ok else {
            throw ConnectorError.incompatible
        }
        return snapshot
    }

    func history(limit: Int) async throws -> [Entry] {
        let payload = try await data(.history(limit: limit))
        guard let history = try? JSONDecoder().decode(History.self, from: payload), history.ok else {
            throw ConnectorError.incompatible
        }
        return history.entries
    }
}
