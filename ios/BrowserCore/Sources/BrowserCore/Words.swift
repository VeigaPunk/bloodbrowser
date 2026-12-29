import Foundation

/// What an extension may do, for people.
public enum Words {
    static let permissions = [
        ("tabs", "See the addresses and titles of your tabs"),
        ("activeTab", "Read the page you're on when you use it"),
        ("cookies", "Read and change cookies of the sites it may use"),
        ("webNavigation", "See which pages you visit"),
        ("declarativeNetRequest", "Block or change what pages load"),
        ("clipboardRead", "Read what you copy and paste"),
    ]
    /// The parts of the API WebKit has on iPhones, and those that need none of it.
    static let known: Set<String> = [
        "activeTab", "alarms", "clipboardWrite", "contextMenus", "cookies", "declarativeNetRequest", "declarativeNetRequestFeedback",
        "declarativeNetRequestWithHostAccess", "menus", "nativeMessaging", "scripting", "sidePanel", "storage", "tabs", "unlimitedStorage", "webNavigation", "webRequest", "favicon",
    ]

    public static func grants(permissions: [String], hosts: [String]) -> [String] {
        var list: [String] = []
        let sites = Match.sites(hosts)
        let all = sites == ["all sites"]
        if all { list.append("Read and change your data on all websites") }
        else if !sites.isEmpty { list.append("Read and change your data on " + sites.joined(separator: ", ")) }
        return list + self.permissions.filter { permissions.contains($0.0) && !(all && $0.0 == "activeTab") }.map(\.1)
    }

    public static func hasWords(_ permission: String) -> Bool { permissions.contains { $0.0 == permission } }

    public static func missing(_ manifest: [String: Any]) -> [String] {
        let asked = (manifest["permissions"] as? [Any] ?? []).compactMap { $0 as? String }
        var list = asked.filter { !known.contains($0) && !$0.contains("://") && $0 != "<all_urls>" }
        if manifest["chrome_url_overrides"] != nil { list.append("new tab page") }
        if manifest["devtools_page"] != nil { list.append("developer tools") }
        return list
    }
}
