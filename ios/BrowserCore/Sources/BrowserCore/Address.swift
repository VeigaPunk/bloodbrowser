import Foundation

/// What was typed, as somewhere to go.
public enum Address {
    public struct Engine: Equatable {
        public let name: String
        public let template: String
    }

    public static let engines = [
        Engine(name: "Google", template: "https://www.google.com/search?q=%s"),
        Engine(name: "DuckDuckGo", template: "https://duckduckgo.com/?q=%s"),
        Engine(name: "Bing", template: "https://www.bing.com/search?q=%s"),
        Engine(name: "Brave", template: "https://search.brave.com/search?q=%s"),
        Engine(name: "Startpage", template: "https://www.startpage.com/sp/search?query=%s"),
    ]

    /// An address stays one, a name with a dot gets https, and anything else is searched for.
    public static func url(_ typed: String, engine: Engine) -> URL? {
        let t = typed.trimmed
        if t.isEmpty { return nil }
        if t.has(#"^(https?://|about:)"#, .caseInsensitive) { return URL(string: t) ?? URL(string: t.replacingOccurrences(of: " ", with: "%20")) }
        if !t.has(#"\s"#) {
            if t.has(#"^(localhost|\d{1,3}(\.\d{1,3}){3})(:\d+)?([/?#].*)?$"#, .caseInsensitive), let u = URL(string: "http://" + t) { return u }
            if t.has(#"^[\p{L}\p{N}-]+(\.[\p{L}\p{N}-]+)*\.\p{L}{2,}(:\d+)?([/?#].*)?$"#), let u = URL(string: "https://" + t) { return u }
        }
        return search(t, engine: engine)
    }

    public static func search(_ words: String, engine: Engine) -> URL? {
        var allowed = CharacterSet.alphanumerics
        allowed.insert(charactersIn: "-._~")
        let q = words.addingPercentEncoding(withAllowedCharacters: allowed) ?? ""
        return URL(string: engine.template.replacingOccurrences(of: "%s", with: q))
    }

    public static func host(_ url: URL?) -> String {
        guard let url else { return "" }
        return (url.host ?? url.absoluteString).without(#"^www\."#)
    }
}
