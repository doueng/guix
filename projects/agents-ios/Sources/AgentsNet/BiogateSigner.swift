#if canImport(LocalAuthentication) && canImport(CryptoKit) && canImport(Security)
import AgentsCore
import CryptoKit
import Foundation
import LocalAuthentication
import Security

/// Signs one privileged action after Face ID. The Ed25519 key is stored wrapped: opening it takes a
/// Secure Enclave key that works only right after a match with the faces enrolled now.
public enum BiogateSigner {
    public enum Failure: Error { case unavailable, expired, denied, storage(OSStatus) }

    private static let service = "dev.engstrand.agents.biogate"

    private struct Wrapped: Codable {
        var enclaveKey: Data
        var otherPublic: Data
        var box: Data
        var publicKey: Data
    }

    private static func query() -> [CFString: Any] {
        [kSecClass: kSecClassGenericPassword, kSecAttrService: service, kSecAttrAccount: "signing-key"]
    }

    private static func load() -> Wrapped? {
        var q = query()
        q[kSecReturnData] = true
        var found: CFTypeRef?
        guard SecItemCopyMatching(q as CFDictionary, &found) == errSecSuccess, let data = found as? Data else { return nil }
        return try? PropertyListDecoder().decode(Wrapped.self, from: data)
    }

    private static func unwrappingKey(_ secret: SharedSecret) -> SymmetricKey {
        secret.hkdfDerivedSymmetricKey(using: SHA256.self, salt: Data(), sharedInfo: Data("agents-biogate-v1".utf8), outputByteCount: 32)
    }

    /// The public half, which `agents-gw` must know before it takes a signature. Makes the key the first time.
    public static func publicKey() throws -> [UInt8] {
        if let w = load() { return [UInt8](w.publicKey) }
        guard SecureEnclave.isAvailable else { throw Failure.unavailable }
        var error: Unmanaged<CFError>?
        guard
            let access = SecAccessControlCreateWithFlags(
                nil, kSecAttrAccessibleWhenUnlockedThisDeviceOnly, [.privateKeyUsage, .biometryCurrentSet], &error)
        else { throw Failure.unavailable }
        let enclave = try SecureEnclave.P256.KeyAgreement.PrivateKey(accessControl: access)
        // Agreeing from this side needs no Face ID; its private half is thrown away afterwards.
        let other = P256.KeyAgreement.PrivateKey()
        let secret = try other.sharedSecretFromKeyAgreement(with: enclave.publicKey)
        let signing = Curve25519.Signing.PrivateKey()
        guard let box = try AES.GCM.seal(signing.rawRepresentation, using: unwrappingKey(secret)).combined else { throw Failure.unavailable }
        let wrapped = Wrapped(
            enclaveKey: enclave.dataRepresentation, otherPublic: other.publicKey.rawRepresentation, box: box,
            publicKey: signing.publicKey.rawRepresentation)
        var item = query()
        item[kSecValueData] = try PropertyListEncoder().encode(wrapped)
        item[kSecAttrAccessible] = kSecAttrAccessibleWhenUnlockedThisDeviceOnly
        let status = SecItemAdd(item as CFDictionary, nil)
        guard status == errSecSuccess else { throw Failure.storage(status) }
        return [UInt8](wrapped.publicKey)
    }

    /// Forgets the key, for when the enrolled faces changed and it can no longer be opened.
    public static func reset() { SecItemDelete(query() as CFDictionary) }

    /// Asks for a face and signs the challenge as it was shown. `done` runs on the main queue.
    public static func approve(_ challenge: BiogateChallenge, done: @escaping (Result<[UInt8], Error>) -> Void) {
        let finish = { (r: Result<[UInt8], Error>) in DispatchQueue.main.async { done(r) } }
        let context = LAContext()
        context.localizedFallbackTitle = ""
        // A face matched a moment ago for something else is no approval of this.
        context.touchIDAuthenticationAllowableReuseDuration = 0
        guard context.canEvaluatePolicy(.deviceOwnerAuthenticationWithBiometrics, error: nil) else {
            return finish(.failure(Failure.unavailable))
        }
        context.evaluatePolicy(
            .deviceOwnerAuthenticationWithBiometrics, localizedReason: "Approve \(challenge.command) on \(challenge.host)"
        ) { ok, error in
            guard ok else { return finish(.failure(error ?? Failure.denied)) }
            guard Date().timeIntervalSince1970 * 1000 < challenge.expiresMs else { return finish(.failure(Failure.expired)) }
            finish(
                Result {
                    _ = try publicKey()
                    guard let w = load() else { throw Failure.unavailable }
                    let enclave = try SecureEnclave.P256.KeyAgreement.PrivateKey(
                        dataRepresentation: w.enclaveKey, authenticationContext: context)
                    let other = try P256.KeyAgreement.PublicKey(rawRepresentation: w.otherPublic)
                    let secret = try enclave.sharedSecretFromKeyAgreement(with: other)
                    let raw = try AES.GCM.open(AES.GCM.SealedBox(combined: w.box), using: unwrappingKey(secret))
                    let key = try Curve25519.Signing.PrivateKey(rawRepresentation: raw)
                    return [UInt8](try key.signature(for: Data(challenge.signedBytes(approve: true))))
                })
        }
    }
}
#endif
