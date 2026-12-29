import Foundation

/// A single JavaScript file. A header in the userscript format says where it runs; without one it runs on every page.
public struct Script: Codable, Equatable {
    public var name = "", namespace = "", version = "", details = ""
    /// Regular expressions of the addresses it runs on and those it doesn't.
    public var on: [String] = [], off: [String] = []
    /// The patterns as written, for people.
    public var patterns: [String] = []
    public var at = "document_idle"
    public var frames = false
    /// In the page's own world, for want of any GM_ function.
    public var page = false
    public var grants: [String] = []
    /// Hosts GM_xmlhttpRequest may ask besides the page's own.
    public var connect: [String] = []
    public var code: [String] = []
    public var resources: [String: String] = [:]
    public var header = ""

    public init() {}

    static let block = #"//\s*==UserScript==[^\n]*\n([\s\S]*?)//\s*==/UserScript=="#

    static func hasHeader(_ text: String) -> Bool { text.has(block) }

    static func read(_ raw: String, name: String, source: String, get: Sources.Get) async throws -> (Script, [String: Data]) {
        let text = raw.replacingOccurrences(of: "\r\n", with: "\n")
        var h: [String: [String]] = [:]
        let found = text.groups(block)
        for line in (found?[1] ?? "").split(separator: "\n") {
            if let g = String(line).groups(#"^\s*//\s*@([\w:-]+)(?:[ \t]+(.*?))?\s*$"#), let key = g[1] { h[key, default: []].append(g[2] ?? "") }
        }
        func first(_ key: String, _ otherwise: String) -> String { h[key]?.first.flatMap { $0.isEmpty ? nil : $0 } ?? otherwise }

        var s = Script(), files: [String: Data] = [:]
        s.name = first("name", name.without(#"(?i)(\.user)?\.js$"#))
        if s.name.isEmpty { s.name = "Script" }
        s.namespace = first("namespace", "")
        s.version = first("version", "1.0")
        s.details = first("description", "")
        s.header = found?[0] ?? ""
        s.frames = found != nil && h["noframes"] == nil
        s.grants = (h["grant"] ?? []).filter { !$0.isEmpty && $0 != "none" }
        let into = first("inject-into", "")
        s.page = into != "content" && (into == "page" || s.grants.isEmpty || s.grants == ["unsafeWindow"])
        s.at = first("run-at", "document-idle").replacingOccurrences(of: "-", with: "_")
        if s.at == "document_body" { s.at = "document_end" }

        var n = 0
        func load(_ to: String) async throws -> Data {
            guard let u = to.has("^https?://", .caseInsensitive) ? URL(string: to) : source.hasPrefix("http") ? URL(string: to, relativeTo: URL(string: source))?.absoluteURL : nil else {
                throw Trouble("It needs \(to), which can only be found from its web address")
            }
            return try await get(u)
        }
        for r in h["require"] ?? [] where !r.isEmpty {
            n += 1
            files["require\(n).js"] = try await load(r)
            s.code.append("require\(n).js")
        }
        files["script.js"] = Data(text.utf8)
        s.code.append("script.js")
        for r in h["resource"] ?? [] {
            let w = r.split(maxSplits: 1, whereSeparator: \.isWhitespace).map { String($0).trimmed }
            if w.count < 2 { continue }
            n += 1
            let file = "resource\(n)" + (w[1].without("[?#].*").without("^.*/").groups(#"\.[\w.]+$"#)?[0] ?? "")
            files[file] = try await load(w[1])
            s.resources[w[0]] = file
        }

        var bad: String?
        for x in h["match"] ?? [] { if let r = Match.regex(x) { s.on.append(r); s.patterns.append(x) } else { bad = bad ?? x } }
        for x in h["include"] ?? [] where !x.isEmpty { s.on.append(include(x)); s.patterns.append(x) }
        for x in h["exclude"] ?? [] where !x.isEmpty { s.off.append(include(x)) }
        for x in h["exclude-match"] ?? [] { if let r = Match.regex(x) { s.off.append(r) } }
        if s.on.isEmpty {
            if let bad { throw Trouble("Its @match isn't a pattern: \(bad)") }
            s.on = [Match.regex("*://*/*")!]
            s.patterns = ["*://*/*"]
        }
        s.connect = (h["connect"] ?? []).filter { $0 == "*" || $0.has(#"^[\w.-]+$"#) }
        return (s, files)
    }

    static func include(_ x: String) -> String {
        if x.count > 2, x.hasPrefix("/"), x.hasSuffix("/") { return String(x.dropFirst().dropLast()) }
        if x == "*" { return Match.regex("*://*/*")! }
        return Match.regex(x) ?? "^" + Match.glob(x) + "$"
    }

    /// Where to look for a newer one.
    static func home(_ text: String, _ source: String) -> String {
        if source.hasPrefix("http") { return source }
        guard let g = text.groups(#"(?m)^\s*//\s*@(?:downloadURL|updateURL)\s+(https?://\S+)"#), let u = g[1] else { return source }
        return u.replacingOccurrences(of: #"\.meta\.js$"#, with: ".user.js", options: .regularExpression)
    }

    public func runs(on url: String) -> Bool { Match.matches(on, url) && !Match.matches(off, url) }

    /// Whether GM_xmlhttpRequest may ask a host for a page.
    public func mayAsk(_ host: String, from page: String) -> Bool {
        host == page || connect.contains { $0 == "*" || $0 == "self" && host == page || host == $0 || host.hasSuffix("." + $0) }
    }

    public var sites: [String] {
        let s = Match.sites(patterns)
        return s.isEmpty ? patterns : s
    }

    static let names = "GM, GM_info, GM_getValue, GM_setValue, GM_deleteValue, GM_listValues, GM_addValueChangeListener, GM_removeValueChangeListener, "
        + "GM_xmlhttpRequest, GM_addStyle, GM_addElement, GM_openInTab, GM_setClipboard, GM_registerMenuCommand, GM_unregisterMenuCommand, "
        + "GM_notification, GM_getResourceText, GM_getResourceURL, GM_download, GM_log, unsafeWindow"

    /// What it asks for that isn't here, by name.
    public var missing: [String] {
        let known = Set(Script.names.components(separatedBy: ", "))
        var list = grants.filter { !$0.hasPrefix("GM.") && !$0.hasPrefix("window.") && !known.contains($0) }
        if grants.contains("unsafeWindow"), !page { list.append("unsafeWindow") }
        return list
    }

    /// The whole of what is injected: a check of the address, then the script as one function body, with GM_ functions when it asked for them.
    /// `gm` is the Android app's gm.js and `host` what it stands on here.
    public func source(files: (String) -> Data?, gm: String, host: String) -> String {
        let body = code.compactMap { files($0).map { String(decoding: $0, as: UTF8.self) } }.joined(separator: "\n;\n")
        let test = "const here = location.href.replace(/#.*/, \"\"), is = (l) => l.some((r) => { try { return new RegExp(r).test(here); } catch { return false; } });\n"
            + "if (!is(\(literal(on))) || is(\(literal(off)))) return;\n"
        let run: String
        if page { run = "const unsafeWindow = window;\n" + body }
        else {
            var kept: [String: Any] = [:]
            for (n, f) in resources { if let d = files(f) { kept[n] = ["type": Script.mime(f), "data": d.base64EncodedString()] } }
            let info: [String: Any] = ["name": name, "version": version, "description": details, "namespace": namespace, "header": header, "grant": grants, "resources": kept]
            run = "const chrome = (\(host))();\n(\(gm))(\(literal(info)), function (\(Script.names)) {\n\(body)\n});"
        }
        // WebKit has the two moments of a document; a script that wants a quiet page waits for it itself.
        return at == "document_idle"
            ? "(() => {\n\(test)const go = () => {\n\(run)\n};\nif (document.readyState === \"complete\") go(); else { let ran = false; const once = () => { if (!ran) { ran = true; go(); } }; addEventListener(\"load\", once, { once: true }); setTimeout(once, 1500); }\n})();"
            : "(() => {\n\(test)\(run)\n})();"
    }

    static func mime(_ file: String) -> String {
        ["css": "text/css", "js": "text/javascript", "json": "application/json", "html": "text/html", "svg": "image/svg+xml", "png": "image/png",
         "jpg": "image/jpeg", "gif": "image/gif", "webp": "image/webp", "txt": "text/plain"][file.without(#"^.*\."#).lowercased()] ?? "application/octet-stream"
    }
}
