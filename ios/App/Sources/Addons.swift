import BrowserCore
import os
import SwiftUI
import WebKit

/// An installed extension or script.
@MainActor
final class Addon: ObservableObject, Identifiable {
    struct Record: Codable {
        var id: String, name: String, version: String, details: String, source: String
        var enabled = true
        var script: Script?
        var panel: String?
        /// Its button opens the side panel.
        var panelOnClick = false
        /// What it was granted later, after a question.
        var permissions: [String] = [], patterns: [String] = []
    }

    nonisolated let id: String
    @Published var record: Record
    @Published var badge = ""
    let home: URL
    var context: WKWebExtensionContext?
    /// The last context loaded, kept so removing a disabled extension can still clear what it saved.
    var lastContext: WKWebExtensionContext?
    var icon: UIImage?
    /// What a script keeps with GM_setValue.
    lazy var values: [String: Any] = (try? JSONSerialization.jsonObject(with: Data(contentsOf: home.appendingPathComponent("values.json")))) as? [String: Any] ?? [:]

    init(_ record: Record, _ home: URL) {
        id = record.id
        self.record = record
        self.home = home
    }

    var isScript: Bool { record.script != nil }
    var files: URL { home.appendingPathComponent("files", isDirectory: true) }
    func save() { Disk.write(record, home.appendingPathComponent("record.json")) }
    func saveValues() { try? JSONSerialization.data(withJSONObject: values).write(to: home.appendingPathComponent("values.json"), options: .atomic) }
}

/// Everything installed. WebKit runs the extensions; Scripts runs the scripts.
@MainActor
final class Addons: NSObject, ObservableObject {
    /// Unpacked and checked, waiting for a yes.
    struct Candidate {
        let package: Package
        let staging: URL
        let icon: UIImage?
        let can: [String], cannot: [String]
        /// The version it takes the place of.
        let replaces: String?
    }

    nonisolated static let log = Logger(subsystem: "io.github.veigapunk.bloodbrowser", category: "Extensions")
    @Published private(set) var all: [Addon] = []
    let controller = WKWebExtensionController(configuration: .default())
    private unowned let browser: Browser
    private let home = Disk.home.appendingPathComponent("Addons", isDirectory: true)

    init(_ browser: Browser) {
        self.browser = browser
        super.init()
        controller.delegate = self
    }

    func start() async {
        controller.didOpenWindow(browser)
        controller.didFocusWindow(browser)
        try? FileManager.default.removeItem(at: home.appendingPathComponent("staging"))
        let folders = (try? FileManager.default.contentsOfDirectory(at: home, includingPropertiesForKeys: nil)) ?? []
        all = folders.compactMap { f in Disk.read(Addon.Record.self, f.appendingPathComponent("record.json")).map { Addon($0, f) } }.sorted { $0.record.name.lowercased() < $1.record.name.lowercased() }
        // First, since putting scripts in clears what was there.
        browser.scripts.refresh()
        for a in all where !a.isScript {
            if a.record.enabled { _ = try? await load(a) } else { a.icon = (try? await WKWebExtension(resourceBaseURL: a.files))?.icon(for: CGSize(width: 48, height: 48)) }
        }
    }

    /// Unpacks a package beside the installed ones and lets WebKit look at it.
    func stage(_ p: Package) async throws -> Candidate {
        let staging = home.appendingPathComponent("staging/\(UUID().uuidString)", isDirectory: true)
        try await Task.detached {
            for (name, data) in p.files {
                let f = staging.appendingPathComponent(name)
                try FileManager.default.createDirectory(at: f.deletingLastPathComponent(), withIntermediateDirectories: true)
                try data.write(to: f)
            }
        }.value
        Addons.log.notice("wrote \(p.files.count) files")
        let old = all.first { $0.id == p.id }?.record.version
        if let s = p.script { return Candidate(package: p, staging: staging, icon: nil, can: Words.grants(permissions: [], hosts: s.patterns), cannot: s.missing, replaces: old) }
        do {
            let e = try await WKWebExtension(resourceBaseURL: staging)
            Addons.log.notice("WebKit has read it")
            let hosts = e.allRequestedMatchPatterns.map(\.string)
            let asks = e.requestedPermissions.map(\.rawValue)
            return Candidate(package: p, staging: staging, icon: e.icon(for: CGSize(width: 48, height: 48)), can: Words.grants(permissions: asks, hosts: hosts), cannot: Words.missing(e.manifest), replaces: old)
        } catch {
            try? FileManager.default.removeItem(at: staging)
            throw Trouble("WebKit doesn't take it: \(error.localizedDescription)")
        }
    }

    func discard(_ c: Candidate) { try? FileManager.default.removeItem(at: c.staging) }

    /// Puts a candidate in its place. What an older version stored and was granted stays.
    func install(_ c: Candidate) async throws -> Addon {
        let p = c.package, folder = home.appendingPathComponent(p.id, isDirectory: true)
        let old = all.first { $0.id == p.id }
        if let old { unload(old) }
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        let files = folder.appendingPathComponent("files", isDirectory: true)
        if FileManager.default.fileExists(atPath: files.path) { _ = try FileManager.default.replaceItemAt(files, withItemAt: c.staging) } else { try FileManager.default.moveItem(at: c.staging, to: files) }
        var r = Addon.Record(id: p.id, name: p.name, version: p.version, details: p.details, source: p.source, script: p.script, panel: p.panel)
        r.enabled = old?.record.enabled ?? true
        r.panelOnClick = old?.record.panelOnClick ?? false
        r.permissions = old?.record.permissions ?? []
        r.patterns = old?.record.patterns ?? []
        let a = Addon(r, folder)
        a.lastContext = old?.lastContext
        a.save()
        all.removeAll { $0.id == p.id }
        all.append(a)
        all.sort { $0.record.name.lowercased() < $1.record.name.lowercased() }
        if a.isScript { browser.scripts.refresh() } else if r.enabled { try await load(a) } else { a.icon = (try? await WKWebExtension(resourceBaseURL: a.files))?.icon(for: CGSize(width: 48, height: 48)) }
        return a
    }

    private func load(_ a: Addon) async throws {
        let e = try await WKWebExtension(resourceBaseURL: a.files)
        a.icon = e.icon(for: CGSize(width: 48, height: 48))
        if let name = e.displayName, !name.isEmpty { a.record.name = name }
        let c = WKWebExtensionContext(for: e)
        // The same address every time, so that what its pages keep is found again.
        c.uniqueIdentifier = a.id
        if let base = URL(string: "webkit-extension://\(a.id)/") { c.baseURL = base }
        c.isInspectable = true
        // The install screen said what it may do, and the person said yes to that.
        for p in e.requestedPermissions { c.setPermissionStatus(.grantedExplicitly, for: p) }
        for m in e.allRequestedMatchPatterns { c.setPermissionStatus(.grantedExplicitly, for: m) }
        for p in a.record.permissions { c.setPermissionStatus(.grantedExplicitly, for: WKWebExtension.Permission(rawValue: p)) }
        for m in a.record.patterns { if let m = try? WKWebExtension.MatchPattern(string: m) { c.setPermissionStatus(.grantedExplicitly, for: m) } }
        a.context = c
        a.lastContext = c
        try controller.load(c)
        objectWillChange.send()
    }

    private func unload(_ a: Addon) {
        if let c = a.context { try? controller.unload(c) }
        a.context = nil
        a.badge = ""
    }

    func enable(_ a: Addon, _ on: Bool) {
        a.record.enabled = on
        a.save()
        objectWillChange.send()
        if a.isScript { browser.scripts.refresh(); return }
        if !on { unload(a); return }
        Task { do { try await load(a) } catch { browser.say("\(a.record.name) didn't start: \(error.localizedDescription)") } }
    }

    func remove(_ a: Addon) async {
        var context = a.context ?? a.lastContext
        if context == nil, !a.isScript, let e = try? await WKWebExtension(resourceBaseURL: a.files) {
            let made = WKWebExtensionContext(for: e)
            made.uniqueIdentifier = a.id
            if let base = URL(string: "webkit-extension://\(a.id)/") { made.baseURL = base }
            context = made
        }
        if let context, let kept = await controller.dataRecord(ofTypes: WKWebExtensionController.allExtensionDataTypes, for: context) {
            await controller.removeData(ofTypes: WKWebExtensionController.allExtensionDataTypes, from: [kept])
        }
        unload(a)
        a.lastContext = nil
        all.removeAll { $0 === a }
        try? FileManager.default.removeItem(at: a.home)
        if a.isScript { browser.scripts.refresh() }
    }

    /// Nil when there is nothing newer.
    func update(_ a: Addon) async throws -> Candidate? {
        let p = try await Sources.fetch(a.record.source, get: Browser.get)
        guard p.id == a.id else { throw Trouble("There is something else at its address now") }
        if p.version == a.record.version, p.script == nil || p.files["script.js"] == (try? Data(contentsOf: a.files.appendingPathComponent("script.js"))) { return nil }
        return try await stage(p)
    }

    /// What its button does: a popup, its side panel, or whatever its own code answers with.
    func click(_ a: Addon) {
        guard let c = a.context else { return }
        if a.record.panelOnClick, let path = a.record.panel, c.action(for: browser.active)?.presentsPopup != true {
            c.userGesturePerformed(in: browser.active)
            panel(a, path)
        } else { c.performAction(for: browser.active) }
    }

    func panel(_ a: Addon, _ path: String) {
        guard let c = a.context, let u = URL(string: path, relativeTo: c.baseURL)?.absoluteURL, u.host == c.baseURL.host else { return }
        browser.show(.panel(a, u))
    }

    func hasAction(_ a: Addon) -> Bool {
        let m = a.context?.webExtension.manifest ?? [:]
        return a.record.panel != nil || ["action", "browser_action", "page_action"].contains { m[$0] != nil }
    }

    private func addon(_ c: WKWebExtensionContext) -> Addon? { all.first { $0.context === c } }
}

extension Addons: WKWebExtensionControllerDelegate {
    func webExtensionController(_: WKWebExtensionController, openWindowsFor _: WKWebExtensionContext) -> [any WKWebExtensionWindow] { [browser] }
    func webExtensionController(_: WKWebExtensionController, focusedWindowFor _: WKWebExtensionContext) -> (any WKWebExtensionWindow)? { browser }

    func webExtensionController(_: WKWebExtensionController, openNewTabUsing o: WKWebExtension.TabConfiguration, for _: WKWebExtensionContext) async throws -> (any WKWebExtensionTab)? {
        browser.close()
        return browser.open(o.url, from: o.parentTab as? Tab, show: o.shouldBeActive)
    }

    func webExtensionController(_: WKWebExtensionController, openNewWindowUsing o: WKWebExtension.WindowConfiguration, for _: WKWebExtensionContext) async throws -> (any WKWebExtensionWindow)? {
        // One window is all there is; what was meant for another opens in tabs.
        browser.close()
        for u in o.tabURLs { browser.open(u) }
        return browser
    }

    func webExtensionController(_: WKWebExtensionController, openOptionsPageFor c: WKWebExtensionContext) async throws {
        guard let u = c.optionsPageURL else { throw Trouble("It has no options") }
        browser.close()
        browser.open(u)
    }

    func webExtensionController(_: WKWebExtensionController, promptForPermissions p: Set<WKWebExtension.Permission>, in _: (any WKWebExtensionTab)?, for c: WKWebExtensionContext) async -> (Set<WKWebExtension.Permission>, Date?) {
        guard let a = addon(c), await asks(a, Words.grants(permissions: p.map(\.rawValue), hosts: []) + p.map(\.rawValue).filter { !Words.hasWords($0) }) else { return ([], nil) }
        a.record.permissions = Array(Set(a.record.permissions).union(p.map(\.rawValue)))
        a.save()
        return (p, nil)
    }

    func webExtensionController(_: WKWebExtensionController, promptForPermissionMatchPatterns p: Set<WKWebExtension.MatchPattern>, in _: (any WKWebExtensionTab)?, for c: WKWebExtensionContext) async -> (Set<WKWebExtension.MatchPattern>, Date?) {
        guard let a = addon(c), await asks(a, Words.grants(permissions: [], hosts: p.map(\.string))) else { return ([], nil) }
        a.record.patterns = Array(Set(a.record.patterns).union(p.map(\.string)))
        a.save()
        return (p, nil)
    }

    func webExtensionController(_: WKWebExtensionController, promptForPermissionToAccess urls: Set<URL>, in _: (any WKWebExtensionTab)?, for c: WKWebExtensionContext) async -> (Set<URL>, Date?) {
        guard let a = addon(c), await asks(a, ["Read and change your data on " + Set(urls.map { Address.host($0) }).sorted().joined(separator: ", ")]) else { return ([], nil) }
        return (urls, nil)
    }

    private func asks(_ a: Addon, _ what: [String]) async -> Bool {
        await Ask.question("Allow \(a.record.name)?", what.joined(separator: "\n"), ["Don't allow", "Allow"]).0 == 1
    }

    func webExtensionController(_: WKWebExtensionController, didUpdate action: WKWebExtension.Action, forExtensionContext c: WKWebExtensionContext) {
        addon(c)?.badge = c.action(for: browser.active)?.badgeText ?? action.badgeText
        objectWillChange.send()
    }

    func webExtensionController(_: WKWebExtensionController, presentActionPopup action: WKWebExtension.Action, for _: WKWebExtensionContext) async throws {
        guard let popup = action.popupViewController, let top = Ask.top else { throw Trouble("There is no screen to show it on") }
        if popup.presentingViewController == nil { top.present(popup, animated: true) }
    }

    /// The side panel's calls, from blood-panel.js.
    func webExtensionController(_: WKWebExtensionController, sendMessage message: Any, toApplicationWithIdentifier _: String?, for c: WKWebExtensionContext) async throws -> Any? {
        guard let a = addon(c), let m = message as? [String: Any], let what = m["panel"] as? String else { throw Trouble("There is no such program on an iPhone") }
        let path = m["path"] as? String ?? a.record.panel ?? ""
        switch what {
        case "open": panel(a, path)
        case "toggle": if case .panel(let b, _)? = browser.place, a === b { browser.close() } else { panel(a, path) }
        case "close": if case .panel(let b, _)? = browser.place, a === b { browser.close() }
        case "path": a.record.panel = path
        case "click": a.record.panelOnClick = m["on"] as? Bool ?? false
        default: break
        }
        a.save()
        return true
    }
}
