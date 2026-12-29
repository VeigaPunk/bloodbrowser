import Foundation

/// An extension or a script, unpacked and checked, with nothing written yet.
public struct Package {
    /// What WebKit is not asked to show for an extension: it reads the manifest itself.
    public let id: String
    public let name: String
    public let version: String
    public let details: String
    public let source: String
    public let files: [String: Data]
    /// Nil for an extension.
    public let script: Script?
    /// The page of its side panel, which WebKit has no place for and the app shows itself.
    public let panel: String?

    static let mostBytes = 96 << 20
    static let mostFiles = 20000

    public static func open(_ data: Data, source: String, id: String? = nil, below: String = "", get: Sources.Get) async throws -> Package {
        var bytes = [UInt8](data)
        if bytes.count > 16, bytes.starts(with: Array("Cr24".utf8)) {
            func word(_ at: Int) -> Int { (0..<4).reduce(0) { $0 | Int(bytes[at + $1]) << (8 * $1) } }
            let start = word(4) == 2 ? 16 + word(8) + word(12) : 12 + word(8)
            guard start < bytes.count else { throw Trouble("The file is damaged") }
            bytes.removeFirst(start)
        }
        guard bytes.starts(with: [0x50, 0x4b]) else {
            let text = String(decoding: bytes, as: UTF8.self)
            let named = source.without("[?#].*").lowercased().hasSuffix(".js")
            if Script.hasHeader(text) || named && !text.trimmed.hasPrefix("<") { return try await of(script: text, source: source, get: get) }
            throw Trouble("That's neither an extension (.zip, .crx, .xpi) nor a script (.js)")
        }

        let zip = try Zip(bytes)
        if zip.entries.count > mostFiles { throw Trouble("It has too many files") }
        // The manifest nearest the top marks the folder that is the extension.
        var root: String?, manifest = "manifest.json"
        for e in zip.entries {
            let file = e.name.without("^.*/")
            // Sources often keep one for each browser and pick when they are built.
            guard file.has(#"^manifest([._-](chrome|chromium|firefox))?\.json$"#), e.size < 4 << 20 else { continue }
            if !below.isEmpty, e.name.without("^[^/]*/") != below + "/" + file { continue }
            guard let m = json(try zip.read(e)), let v = m["manifest_version"] as? Int, v == 2 || v == 3 else { continue }
            let r = String(e.name.dropLast(file.count))
            if let old = root {
                let a = depth(r), b = depth(old)
                if a > b || a == b && prefer(r + file) >= prefer(old + manifest) { continue }
            }
            root = r
            manifest = file
        }
        guard let root else {
            if let s = zip.entries.first(where: { $0.name.hasSuffix(".user.js") }) {
                return try await of(script: String(decoding: try zip.read(s), as: UTF8.self), source: source, get: get)
            }
            throw Trouble("There is no extension in it: no manifest.json")
        }

        var files: [String: Data] = [:], total = 0
        for e in zip.entries where !e.name.hasSuffix("/") && e.name.hasPrefix(root) {
            var n = String(e.name.dropFirst(root.count))
            if n.has(#"^(\.git|node_modules|__MACOSX)/"#) || manifest != "manifest.json" && n == "manifest.json" { continue }
            if n == manifest { n = "manifest.json" }
            if n.contains("\\") || n.hasPrefix("/") || n.split(separator: "/", omittingEmptySubsequences: false).contains(where: { $0 == ".." || $0.isEmpty }) {
                throw Trouble("It has a file with an unsafe name")
            }
            total += e.size
            if total > mostBytes { throw Trouble("It is larger than \(mostBytes >> 20) MB") }
            files[n] = try zip.read(e)
        }
        guard var m = json(files["manifest.json"] ?? Data()) else { throw Trouble("Its manifest can't be read") }
        let panel = Panel.fit(&m, &files)
        files["manifest.json"] = try JSONSerialization.data(withJSONObject: m, options: [.sortedKeys, .withoutEscapingSlashes])
        func text(_ key: String) -> String { localized(m[key] as? String ?? "", m, files) }
        let name = text("name")
        return Package(id: id ?? idOf((m["key"] as? String) ?? "\(source.without("[?#].*"))\n\(m["name"] as? String ?? "")"), name: name.isEmpty ? "Extension" : name,
                       version: m["version"] as? String ?? "", details: text("description"), source: source, files: files, script: nil, panel: panel)
    }

    static func of(script text: String, source: String, get: Sources.Get) async throws -> Package {
        let home = Script.home(text, source)
        let (script, files) = try await Script.read(text, name: home.without("[?#].*").without("^.*/"), source: home, get: get)
        return Package(id: idOf("script:\(script.namespace)\n\(script.name)"), name: script.name, version: script.version, details: script.details,
                       source: home, files: files, script: script, panel: nil)
    }

    static func json(_ data: Data) -> [String: Any]? {
        (try? JSONSerialization.jsonObject(with: Data(withoutComments(String(decoding: data, as: UTF8.self)).utf8))) as? [String: Any]
    }

    /// Chrome reads manifests with comments in them.
    static func withoutComments(_ text: String) -> String {
        var out = "", quoted = false
        let s = Array(text.unicodeScalars)
        var i = s.first == "\u{FEFF}" ? 1 : 0
        out.reserveCapacity(s.count)
        while i < s.count {
            let c = s[i], n: Unicode.Scalar = i + 1 < s.count ? s[i + 1] : "\0"
            if quoted {
                out.unicodeScalars.append(c)
                if c == "\\", i + 1 < s.count { out.unicodeScalars.append(n); i += 1 } else if c == "\"" { quoted = false }
            } else if c == "/", n == "/" {
                while i < s.count, s[i] != "\n" { i += 1 }
                out += "\n"
            } else if c == "/", n == "*" {
                i += 2
                while i < s.count, !(s[i] == "*" && i + 1 < s.count && s[i + 1] == "/") { i += 1 }
                i += 1
            } else {
                if c == "\"" { quoted = true }
                out.unicodeScalars.append(c)
            }
            i += 1
        }
        return out
    }

    /// __MSG_name__ in the language the extension was written in.
    static func localized(_ text: String, _ manifest: [String: Any], _ files: [String: Data]) -> String {
        guard let key = text.groups(#"^__MSG_(\w+)__$"#)?[1], let locale = manifest["default_locale"] as? String,
              let all = files["_locales/\(locale)/messages.json"].flatMap(json) else { return text }
        let found = all.first { $0.key.lowercased() == key.lowercased() }?.value as? [String: Any]
        return found?["message"] as? String ?? text
    }

    private static func depth(_ path: String) -> Int { path.filter { $0 == "/" }.count }

    /// Between folders side by side, a build for Chrome is the one.
    private static func prefer(_ path: String) -> Int { path.contains("chrom") ? 0 : path.contains("firefox") || path.contains("test") ? 2 : 1 }

    /// 32 letters like the stores' own ids, the same for the same thing.
    static func idOf(_ text: String) -> String {
        var out = ""
        for seed in [0xcbf29ce484222325, 0x9e3779b97f4a7c15] as [UInt64] {
            var h = seed
            for b in text.utf8 { h = (h ^ UInt64(b)) &* 0x100000001b3 }
            h ^= h >> 29
            for i in 0..<16 { out.unicodeScalars.append(Unicode.Scalar(UInt8(97 + (h >> (4 * UInt64(i))) & 15))) }
        }
        return out
    }
}
