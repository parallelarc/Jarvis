import Foundation
import Security

protocol CredentialStore: Sendable {
    func read() throws -> Credential?
    func save(_ credential: Credential) throws
    func delete() throws
}

/// Key and endpoint travel together. No credential, host URL or conversation is put in defaults.
struct DeviceKeychain: CredentialStore {
    private var query: [String: Any] {
        [kSecClass as String: kSecClassGenericPassword,
         kSecAttrService as String: "com.parallelarc.jarvis.iphone.connector",
         kSecAttrAccount as String: "current",
         kSecAttrSynchronizable as String: false]
    }

    func read() throws -> Credential? {
        var request = query
        request[kSecReturnData as String] = true
        request[kSecMatchLimit as String] = kSecMatchLimitOne
        var value: CFTypeRef?
        let status = SecItemCopyMatching(request as CFDictionary, &value)
        if status == errSecItemNotFound { return nil }
        guard status == errSecSuccess, let data = value as? Data,
              let credential = try? JSONDecoder().decode(Credential.self, from: data) else {
            throw ConnectorError.keychain
        }
        return credential
    }

    func save(_ credential: Credential) throws {
        let values: [String: Any] = [
            kSecAttrAccessible as String: kSecAttrAccessibleWhenUnlockedThisDeviceOnly,
            kSecValueData as String: try JSONEncoder().encode(credential)
        ]
        let status = SecItemUpdate(query as CFDictionary, values as CFDictionary)
        if status == errSecItemNotFound {
            let entry = query.merging(values) { _, new in new }
            guard SecItemAdd(entry as CFDictionary, nil) == errSecSuccess else { throw ConnectorError.keychain }
        } else if status != errSecSuccess {
            throw ConnectorError.keychain
        }
    }

    func delete() throws {
        let status = SecItemDelete(query as CFDictionary)
        guard status == errSecSuccess || status == errSecItemNotFound else { throw ConnectorError.keychain }
    }
}
