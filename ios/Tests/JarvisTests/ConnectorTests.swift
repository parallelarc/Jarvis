import Foundation
import Testing
@testable import Jarvis

private let origin = "https://jarvis.example.org:18770"
private let sampleKey = "test-value"

/// The fixture intercepts every request before DNS or TLS. No host, files or recording are read.
private final class MockProtocol: URLProtocol, @unchecked Sendable {
    override class func canInit(with request: URLRequest) -> Bool { true }
    override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }

    override func startLoading() {
        guard let url = request.url, request.httpMethod == "GET", url.scheme == "https",
              url.host == "jarvis.example.org", url.port == 18770,
              request.value(forHTTPHeaderField: "Authorization") == "Bearer " + sampleKey,
              request.value(forHTTPHeaderField: "Cookie") == nil else {
            client?.urlProtocol(self, didFailWithError: URLError(.badServerResponse))
            return
        }
        let payload: String
        let mime: String
        var code = 200
        switch (url.path, url.query) {
        case ("/api/v1/status", nil):
            mime = "application/json"
            payload = """
            {"ok":true,"phase":"idle","pendingWork":true,"device":{"phoneConnected":true,
             "glassesConnected":true,"battery":72,"caseBattery":94,"mount":"DON",
             "hinge":"OPEN","updatedAt":1777000022.451},"unknownFutureField":42}
            """
        case ("/api/v1/history", "limit=80"):
            mime = "application/json"
            payload = """
            {"ok":true,"totalTurns":1,"turns":[
              {"turnId":"same","status":"completed","question":"第一句","answer":"First",
               "startedAtMs":1777000022000,"audioName":"utt_id_6162.m4a","tools":["glasses_get_photo"]},
              {"turnId":"same","status":"completed","question":"第二句","answer":"Second",
               "images":[{"filename":"snapshot.jpg","exists":true},
                         {"filename":"missing.png","exists":false}]}],
             "activeTurn":null}
            """
        case ("/api/v1/history", "limit=1"):
            mime = "application/json"
            payload = #"{"ok":true,"turns":[]}"#
        case ("/api/v1/history", "limit=200"):
            mime = "application/json"
            code = 502
            payload = #"{"error":"sensitive details should not appear in the UI"}"#
        case ("/api/v1/recordings/utt_id_6162.m4a", nil):
            mime = "audio/mp4"
            payload = "sample-audio"
        case ("/api/v1/photos/snapshot.jpg", nil):
            mime = "image/jpeg"
            payload = "sample-image"
        case ("/api/v1/photos/missing.png", nil):
            mime = "application/json"
            code = 404
            payload = "{}"
        default:
            mime = "text/html"
            payload = "not a connector"
        }
        let response = HTTPURLResponse(url: url, statusCode: code, httpVersion: nil,
                                       headerFields: ["Content-Type": mime])!
        client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
        client?.urlProtocol(self, didLoad: Data(payload.utf8))
        client?.urlProtocolDidFinishLoading(self)
    }

    override func stopLoading() {}
}

private func mockConnector() throws -> Connector {
    let config = URLSessionConfiguration.ephemeral
    config.protocolClasses = [MockProtocol.self]
    let credential = try Credential(address: origin, token: sampleKey)
    return Connector(credential, configuration: config)
}

@Test func legalReadEndpoints() throws {
    let key = try Credential(address: " https://[2001:db8::1]:18770/ ", token: "  test-value  ")
    let request = try key.request(.history(limit: 500))
    #expect(request.httpMethod == "GET")
    #expect(request.url?.absoluteString == "https://[2001:db8::1]:18770/api/v1/history?limit=200")
    #expect(request.value(forHTTPHeaderField: "Authorization") == "Bearer " + sampleKey)
    #expect(!String(reflecting: key).contains(sampleKey))
    #expect(!String(describing: key).contains(sampleKey))
    #expect(try JSONDecoder().decode(Credential.self, from: JSONEncoder().encode(key)) == key)
}

@Test(arguments: ["", "http://jarvis.example.org", "https://", "https:///host", origin + "/redirect",
                  origin + "?token=bad", origin + "#fragment", "https://name@host.invalid",
                  "https://x:y@host.invalid", "https://host.invalid:", "https://host.invalid:0",
                  "https://host.invalid:70000", "https://bad host.invalid", origin + "/%2f"])
func badOrigin(_ address: String) {
    #expect(throws: ConnectorError.address) { try Credential(address: address, token: sampleKey) }
}

@Test func tokenValidationAndCredentialDecoding() {
    for token in ["", "unexpected space", "abc\r\ninjected", "bad\u{0000}token"] {
        #expect(throws: ConnectorError.token) { try Credential(address: origin, token: token) }
    }
    let saved = Data(#"{"origin":"http://host.invalid","token":"test-value"}"#.utf8)
    #expect(throws: ConnectorError.address) { try JSONDecoder().decode(Credential.self, from: saved) }
}

@Test func mediaInputRules() throws {
    for name in ["../private.jpg", "folder/photo.jpg", "%2f.jpg", "file.png?bad", "file.webm", "x\n.jpg"] {
        #expect(throws: ConnectorError.missingAsset) { try Resource.photo(name).path() }
    }
    for name in ["abc.wav", "utt_../bad.m4a", "utt_a.wav/other", "utt_.m4a", "utt_recording.mp4"] {
        #expect(throws: ConnectorError.missingAsset) { try Resource.recording(name).path() }
    }
    #expect(try Resource.photo("photo-A_1.JPEG").path() == "/api/v1/photos/photo-A_1.JPEG")
    #expect(try Resource.recording("utt_12-34.wav").path() == "/api/v1/recordings/utt_12-34.wav")
}

@Test func mockedProtocolRoundTrip() async throws {
    let api = try mockConnector()
    let snapshot = try await api.status()
    #expect(snapshot.activity == "working")
    #expect(snapshot.device.wearing == "worn")
    #expect(snapshot.device.battery == 72)
    let page = try await api.history(limit: 80)
    #expect(page.map(\.turn.question) == ["第二句", "第一句"])
    #expect(Set(page.map(\.id)).count == 2)
    let first = try #require(page.last)
    #expect(first.turn.date?.timeIntervalSince1970 == 1777000022)
    #expect(first.matches(" first ", words: Words(.english)))
    #expect(first.matches("眼镜照片", words: Words(.chinese)))
    #expect(first.matches("read glasses photo", words: Words(.english)))
    #expect(!first.matches("second", words: Words(.english)))
    let recording = try #require(first.turn.recording)
    #expect(try await api.data(recording) == Data("sample-audio".utf8))
    let images = try #require(page.first?.turn.images)
    let photo = try #require(images.first?.resource)
    #expect(try await api.data(photo) == Data("sample-image".utf8))
    #expect(images.last?.resource == nil)
    #expect(try await api.history(limit: 0).isEmpty)
}

@Test func upstreamFailuresStayLocal() async throws {
    let api = try mockConnector()
    await #expect(throws: ConnectorError.unavailable) { try await api.history(limit: 300) }
    await #expect(throws: ConnectorError.incompatible) { try await api.history(limit: 30) }
    await #expect(throws: ConnectorError.missingAsset) { try await api.data(.photo("missing.png")) }
    await #expect(throws: ConnectorError.unreadable) { try await Attachment.thumbnail(Data("bad".utf8)) }
}

@Test func guardResponseTypeAndSize() throws {
    let url = try #require(URL(string: origin))
    func http(_ code: Int, _ length: Int = 100) -> HTTPURLResponse {
        HTTPURLResponse(url: url, statusCode: code, httpVersion: nil,
                        headerFields: ["Content-Type": "application/json", "Content-Length": "\(length)"])!
    }
    #expect(throws: ConnectorError.unauthorized) { try Resource.status.validate(http(401)) }
    #expect(throws: ConnectorError.unauthorized) { try Resource.status.validate(http(403)) }
    #expect(throws: ConnectorError.redirect) { try Resource.status.validate(http(308)) }
    #expect(throws: ConnectorError.tooLarge) {
        try Resource.status.validate(http(200, Resource.status.byteLimit + 1))
    }
    #expect(throws: ConnectorError.unreadable) { try Resource.photo("example.png").validate(http(200)) }
    #expect(ConnectorError.describe(URLError(.serverCertificateUntrusted)) == .certificate)
    #expect(ConnectorError.describe(URLError(.timedOut)) == .timeout)
}

@Test func declineRedirects() async throws {
    let url = try #require(URL(string: origin))
    let response = try #require(HTTPURLResponse(url: url, statusCode: 302, httpVersion: nil, headerFields: nil))
    let session = URLSession(configuration: .ephemeral)
    defer { session.invalidateAndCancel() }
    let task = session.dataTask(with: url)
    defer { task.cancel() }
    let next = try #require(URL(string: "https://different.example.org"))
    let follow = await NoRedirect().urlSession(session, task: task,
                                               willPerformHTTPRedirection: response, newRequest: URLRequest(url: next))
    #expect(follow == nil)
}
