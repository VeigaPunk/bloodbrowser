import Foundation

/// Match patterns of scripts and manifests, as regular expressions that Swift and JavaScript both read.
public enum Match {
    static let all = "^(https?|ftp|file)://.*$"

    /// Nil for a pattern that isn't one.
    public static func regex(_ pattern: String) -> String? {
        if pattern == "<all_urls>" { return all }
        guard let g = pattern.groups(#"^(\*|https?|wss?|ftp|file)://([^/]*)(/.*)?$"#), let scheme = g[1], var host = g[2]?.lowercased() else { return nil }
        let path = g[3] ?? "/*"
        let s = scheme == "*" ? "https?" : scheme
        let h: String
        if scheme == "file" { h = "" }
        else if host == "*" || host == "*:*" { h = "[^/]+" }
        else {
            if host.isEmpty { return nil }
            var port = #"(:\d+)?"#
            if let p = host.groups(#"^(.+):(\d+|\*)$"#), let name = p[1], let number = p[2] {
                if number != "*" { port = ":" + number }
                host = name
            }
            let below = host.hasPrefix("*.")
            if below { host = String(host.dropFirst(2)) }
            if !host.has(#"^[a-z0-9.\-_\[\]:]+$"#) { return nil }
            h = (below ? #"([^/]+\.)?"# : "") + escape(host) + port
        }
        return "^" + s + "://" + h + glob(path) + "$"
    }

    static func glob(_ text: String) -> String {
        text.map { $0 == "*" ? ".*" : escape(String($0)) }.joined()
    }

    static func escape(_ s: String) -> String {
        s.replacingOccurrences(of: #"([\\.+*?^$()\[\]{}|])"#, with: #"\\$1"#, options: .regularExpression)
    }

    public static func matches(_ regexes: [String], _ url: String) -> Bool {
        let bare = url.without("#.*")
        return regexes.contains { bare.has($0) }
    }

    public static func any(_ patterns: [String], _ url: String) -> Bool {
        matches(patterns.compactMap(regex), url)
    }

    static func everywhere(_ pattern: String) -> Bool { pattern == "<all_urls>" || pattern.has(#"^(\*|https?)://\*/"#) }

    /// The sites of some patterns, for people.
    public static func sites(_ patterns: [String]) -> [String] {
        if patterns.contains(where: everywhere) { return ["all sites"] }
        var seen = Set<String>()
        return patterns.filter { regex($0) != nil }.map { $0.without("^[^:]*://").without("/.*").without(#"^\*\."#) }.filter { seen.insert($0).inserted }
    }
}
