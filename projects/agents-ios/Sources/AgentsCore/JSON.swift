import Foundation

/// A JSON body. The contract fixes the frames, not the fields inside, so the readers take what is
/// there and never fail on a missing or extra field.
public enum JSON: Equatable, Sendable {
    case null
    case bool(Bool)
    case number(Double)
    case string(String)
    case array([JSON])
    case object([String: JSON])

    public init?(_ bytes: [UInt8]) {
        guard let any = try? JSONSerialization.jsonObject(with: Data(bytes), options: [.fragmentsAllowed]) else { return nil }
        self.init(any: any)
    }

    private init(any: Any) {
        switch any {
        case let v as [String: Any]: self = .object(v.mapValues(JSON.init(any:)))
        case let v as [Any]: self = .array(v.map(JSON.init(any:)))
        case let v as String: self = .string(v)
        case let v as NSNumber:
            #if canImport(Darwin)
            self = CFGetTypeID(v) == CFBooleanGetTypeID() ? .bool(v.boolValue) : .number(v.doubleValue)
            #else
            self = String(cString: v.objCType) == "c" ? .bool(v.boolValue) : .number(v.doubleValue)
            #endif
        default: self = .null
        }
    }

    private var any: Any {
        switch self {
        case .null: NSNull()
        case .bool(let v): v
        case .number(let v): v == v.rounded() && abs(v) < 9e15 ? Int(v) as Any : v as Any
        case .string(let v): v
        case .array(let v): v.map(\.any)
        case .object(let v): v.mapValues(\.any)
        }
    }

    public var bytes: [UInt8] {
        (try? [UInt8](JSONSerialization.data(withJSONObject: any, options: [.fragmentsAllowed, .sortedKeys]))) ?? []
    }

    public subscript(_ key: String) -> JSON {
        if case .object(let o) = self { return o[key] ?? .null }
        return .null
    }

    public var string: String? {
        if case .string(let s) = self { return s }
        return nil
    }
    /// A Clojure keyword may arrive with or without its colon.
    public var name: String? { string.map { $0.hasPrefix(":") ? String($0.dropFirst()) : $0 } }
    public var double: Double? {
        if case .number(let n) = self { return n }
        return nil
    }
    public var int: Int? { double.flatMap { Int(exactly: $0.rounded()) } }
    public var bool: Bool {
        if case .bool(let b) = self { return b }
        return false
    }
    public var array: [JSON] {
        if case .array(let a) = self { return a }
        return []
    }
    public var isNull: Bool { self == .null }

    /// The value as a person reads it in a table cell.
    public var text: String {
        switch self {
        case .null: ""
        case .bool(let b): b ? "true" : "false"
        case .number(let n): Int(exactly: n).map(String.init) ?? String(n)
        case .string(let s): s
        default: String(decoding: bytes, as: UTF8.self)
        }
    }
}

extension JSON: ExpressibleByStringLiteral, ExpressibleByIntegerLiteral, ExpressibleByBooleanLiteral,
    ExpressibleByDictionaryLiteral, ExpressibleByArrayLiteral
{
    public init(stringLiteral v: String) { self = .string(v) }
    public init(integerLiteral v: Int) { self = .number(Double(v)) }
    public init(booleanLiteral v: Bool) { self = .bool(v) }
    public init(dictionaryLiteral v: (String, JSON)...) { self = .object(Dictionary(v) { $1 }) }
    public init(arrayLiteral v: JSON...) { self = .array(v) }
}
