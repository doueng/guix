#if canImport(Security) && canImport(CryptoKit)
import AgentsCore
import CryptoKit
import Foundation
import Security

/// The phone's own Ed25519 key, and the laptop's public key it was paired with.
public enum PeerIdentity {
    private static let service = "dev.engstrand.agents"

    public struct KeychainError: Error { public var status: OSStatus }

    /// The key every datagram session starts with. It stays on this device and out of backups, but is
    /// readable once the phone was unlocked, so a notification can still reconnect.
    public static func deviceKey() throws -> Curve25519.Signing.PrivateKey {
        if let raw = try read(), let key = try? Curve25519.Signing.PrivateKey(rawRepresentation: raw) { return key }
        let key = Curve25519.Signing.PrivateKey()
        var item = query
        item[kSecValueData] = key.rawRepresentation
        item[kSecAttrAccessible] = kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
        SecItemDelete(query as CFDictionary)
        let status = SecItemAdd(item as CFDictionary, nil)
        guard status == errSecSuccess else { throw KeychainError(status: status) }
        return key
    }

    private static var query: [CFString: Any] {
        [kSecClass: kSecClassGenericPassword, kSecAttrService: service, kSecAttrAccount: "device-key"]
    }

    private static func read() throws -> Data? {
        var q = query
        q[kSecReturnData] = true
        var found: CFTypeRef?
        let status = SecItemCopyMatching(q as CFDictionary, &found)
        if status == errSecItemNotFound { return nil }
        // Any other failure must not look like a missing key: a new one would undo the pairing.
        guard status == errSecSuccess else { throw KeychainError(status: status) }
        return found as? Data
    }

    /// What a session signs and checks with, for the laptop whose key is `serverKey`.
    public static func session(serverKey: [UInt8]) throws -> AmpIdentity {
        let key = try deviceKey()
        let raw = key.rawRepresentation
        return AmpIdentity(
            publicKey: [UInt8](key.publicKey.rawRepresentation), serverKey: serverKey,
            sign: { bytes in
                guard let key = try? Curve25519.Signing.PrivateKey(rawRepresentation: raw),
                    let signature = try? key.signature(for: Data(bytes))
                else { return [UInt8](repeating: 0, count: 64) }
                return [UInt8](signature)
            },
            verify: { signature, bytes, key in
                (try? Curve25519.Signing.PublicKey(rawRepresentation: Data(key)))?
                    .isValidSignature(Data(signature), for: Data(bytes)) ?? false
            },
            nonce: { (0..<16).map { _ in UInt8.random(in: 0...255) } })
    }

    public static func hex(_ bytes: [UInt8]) -> String { bytes.map { String(format: "%02x", $0) }.joined() }

    public static func bytes(hex: String) -> [UInt8]? {
        let digits = Array(hex.trimmingCharacters(in: .whitespacesAndNewlines).utf8)
        guard digits.count == 64 else { return nil }
        let out = stride(from: 0, to: 64, by: 2).compactMap { UInt8(String(decoding: digits[$0..<$0 + 2], as: UTF8.self), radix: 16) }
        return out.count == 32 ? out : nil
    }
}
#endif
