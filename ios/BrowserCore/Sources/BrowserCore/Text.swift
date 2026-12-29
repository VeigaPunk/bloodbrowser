import Foundation

/// A thing that went wrong, in words for the person.
public struct Trouble: LocalizedError, Equatable {
    public let words: String
    public init(_ words: String) { self.words = words }
    public var errorDescription: String? { words }
}

extension String {
    /// The groups of the first match; group 0 is all of it. A group that took no part is nil.
    func groups(_ pattern: String, _ options: NSRegularExpression.Options = []) -> [String?]? {
        guard let regex = try? NSRegularExpression(pattern: pattern, options: options),
              let m = regex.firstMatch(in: self, range: NSRange(startIndex..., in: self)) else { return nil }
        return (0..<m.numberOfRanges).map { Range(m.range(at: $0), in: self).map { String(self[$0]) } }
    }

    func has(_ pattern: String, _ options: NSRegularExpression.Options = []) -> Bool { groups(pattern, options) != nil }

    func without(_ pattern: String) -> String { replacingOccurrences(of: pattern, with: "", options: .regularExpression) }

    var trimmed: String { trimmingCharacters(in: .whitespacesAndNewlines) }
}

/// Text as JavaScript source: safe inside a script, whatever is in it.
public func literal(_ value: Any) -> String {
    let data = (try? JSONSerialization.data(withJSONObject: value, options: [.fragmentsAllowed, .withoutEscapingSlashes])) ?? Data("null".utf8)
    return String(decoding: data, as: UTF8.self)
        .replacingOccurrences(of: "\u{2028}", with: "\\u2028")
        .replacingOccurrences(of: "\u{2029}", with: "\\u2029")
}
