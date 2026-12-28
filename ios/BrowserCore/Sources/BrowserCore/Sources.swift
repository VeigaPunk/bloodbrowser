import Foundation

/// Where extensions and scripts come from.
public enum Sources {
    static let store = #"^https?://(?:chromewebstore\.google\.com|chrome\.google\.com/webstore)/detail/(?:[^/?#]+/)?([a-p]{32})(?:[/?#].*)?$"#
    static let edge = #"^https?://microsoftedge\.microsoft\.com/addons/detail/(?:[^/?#]+/)?([a-z]{32})(?:[/?#].*)?$"#
    static let firefox = #"^https?://addons\.mozilla\.org/(?:[a-zA-Z-]+/)?(?:firefox|android)/addon/([^/?#]+)(?:[/?#].*)?$"#
    static let greasy = #"^https?://(greasyfork|sleazyfork)\.org/(?:[\w-]+/)?scripts/(\d+)(?:[-/?#].*)?$"#
    static let blob = #"^https?://github\.com/([\w.-]+/[\w.-]+)/(?:blob|raw)/([^?#]+)(?:[?#].*)?$"#
    static let gitHub = #"^(?:https?://)?(?:www\.)?github\.com/([\w.-]+)/([\w.-]+?)(?:\.git)?(?:/tree/([^?#]+?))?/?(?:[?#].*)?$"#
    static let release = #"^(?:https?://)?(?:www\.)?github\.com/([\w.-]+)/([\w.-]+)/releases(?:/tag/([^/?#]+)|/latest)?/?(?:[?#].*)?$"#
    static let short = #"^([\w-]+)/([\w.-]+)$"#

    /// Whether an address is a page or a file that can be installed from.
    public static func canInstall(_ url: String) -> Bool { [store, edge, firefox, greasy].contains { url.has($0) } || isFile(url) }

    public static func isFile(_ url: String) -> Bool { url.without("[?#].*").has(#"^https?://.+\.(crx|xpi|user\.js)$"#, .caseInsensitive) }

    /// A repository, which may or may not hold an extension.
    public static func isGitHub(_ url: String) -> Bool { url.has(gitHub) || url.has(release) }

    public typealias Get = (URL) async throws -> Data

    /// Downloads from a store page, a GitHub repository or a link to a file.
    public static func fetch(_ address: String, get: Get) async throws -> Package {
        let url = address.trimmed
        func take(_ from: String, id: String? = nil, below: String = "", source: String? = nil) async throws -> Package {
            guard let u = URL(string: from) else { throw Trouble("That's not an address") }
            return try await Package.open(try await get(u), source: source ?? url, id: id, below: below, get: get)
        }
        if let id = url.groups(store)?[1] {
            return try await take("https://clients2.google.com/service/update2/crx?response=redirect&prodversion=151.0&acceptformat=crx2,crx3&x=id%3D\(id)%26uc", id: id)
        }
        if let id = url.groups(edge)?[1] {
            return try await take("https://edge.microsoft.com/extensionwebstorebase/v1/crx?response=redirect&x=id%3D\(id)%26installsource%3Dondemand%26uc", id: id)
        }
        if let name = url.groups(firefox)?[1] { return try await take("https://addons.mozilla.org/firefox/downloads/latest/\(name)/latest.xpi") }
        if !isFile(url), let g = url.groups(greasy), let site = g[1], let n = g[2] { return try await take("https://update.\(site).org/scripts/\(n)/script.user.js") }
        if let g = url.groups(blob), let repo = g[1], let path = g[2] { return try await take("https://raw.githubusercontent.com/\(repo)/\(path)") }

        var repo: (owner: String, name: String, tag: String?, tree: String?)?
        var source = url
        if let g = url.groups(release) { repo = (g[1]!, g[2]!, g[3], nil) }
        else if let g = url.groups(gitHub) { repo = (g[1]!, g[2]!, nil, g[3]) }
        else if let g = url.groups(short) { repo = (g[1]!, g[2]!, nil, nil); source = "https://github.com/" + url }
        guard let repo else { return try await take(url.contains("://") ? url : "https://" + url, source: url.contains("://") ? url : "https://" + url) }

        let home = "\(repo.owner)/\(repo.name)"
        if repo.tree == nil, let api = URL(string: "https://api.github.com/repos/\(home)/releases/" + (repo.tag.map { "tags/" + $0 } ?? "latest")),
           // No release, or GitHub answers no more questions for now: the source will do.
           let data = try? await get(api), let json = try? JSONSerialization.jsonObject(with: data) as? [String: Any] {
            let assets = (json["assets"] as? [[String: Any]] ?? []).compactMap { $0["browser_download_url"] as? String }
            // One made for Chrome comes first, one made for Firefox last. Not every zip is an extension; the next may be.
            for a in assets.filter({ $0.has(#"\.(zip|crx|xpi)$"#, .caseInsensitive) }).sorted(by: { rank($0) < rank($1) }) {
                if let p = try? await take(a, source: source) { return p }
            }
        }
        var ref = repo.tree ?? repo.tag.map { "refs/tags/" + $0 } ?? "HEAD", below = ""
        if let tree = repo.tree, let cut = tree.firstIndex(of: "/") {
            // The branch and then a folder, as far as an address can tell.
            below = String(tree[tree.index(after: cut)...])
            ref = String(tree[..<cut])
        }
        return try await take("https://github.com/\(home)/archive/\(ref).zip", below: below, source: source)
    }

    static func rank(_ url: String) -> Int {
        let n = url.without(".*/").lowercased()
        if n.contains("source") || n.contains("src") { return 3 }
        if n.contains("chrom") || n.hasSuffix(".crx") { return 0 }
        return n.contains("firefox") || n.hasSuffix(".xpi") ? 2 : 1
    }
}
