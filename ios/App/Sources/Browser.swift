import BrowserCore
import os
import SwiftUI
import WebKit

/// The tabs, and what every part of the app shares.
@MainActor
final class Browser: NSObject, ObservableObject {
    /// What is open over the page.
    enum Place: Identifiable {
        case menu, tabs, addons, add, write, getting, settings, licenses, page
        case offer(Addons.Candidate)
        case about(Addon)
        case text(title: String, text: String, end: String)
        case panel(Addon, URL)

        var id: String {
            switch self {
            case .about(let a): return "about " + a.id
            case .offer(let c): return "offer " + c.package.id
            case .text(let t, _, _): return "text " + t
            case .panel(let a, let u): return "panel " + a.id + u.absoluteString
            default: return String(describing: self)
            }
        }
    }

    struct Toast: Equatable {
        let words: String
        var button = ""
        var then: () -> Void = {}
        let id = UUID()
        static func == (a: Toast, b: Toast) -> Bool { a.id == b.id }
    }

    @Published private(set) var tabs: [Tab] = []
    @Published private(set) var active: Tab!
    @Published private(set) var place: Place? {
        didSet {
            if let place { last = place }
            active?.taps()
        }
    }
    /// What the sheet shows, also while it slides away.
    private(set) var last = Place.menu
    /// The sheet is sliding away; the next one has to wait for that.
    private var leaving = false
    @Published var editing = false
    @Published private(set) var toast: Toast?
    let history = History()
    let settings = Settings()
    let downloads = Downloads()
    let content = WKUserContentController()
    private(set) lazy var addons = Addons(self)
    private(set) lazy var scripts = Scripts(self)
    private var waiting: [() -> Void]? = []
    private var after: (() -> Void)?
    private var getting: Task<Void, Never>?
    private var work: Task<Package, Error>?
    private var reading: Task<Data, Error>?
    private var saving = false
    private let session = Disk.home.appendingPathComponent("session.json")

    private struct Kept: Codable {
        struct One: Codable { let url: URL, title: String, desktop: Bool }
        let tabs: [One], active: Int
    }

    override init() {
        super.init()
        downloads.browser = self
        if let kept = Disk.read(Kept.self, session) {
            tabs = kept.tabs.map { k in
                let t = Tab(self, url: k.url, title: k.title)
                t.desktop = k.desktop
                return t
            }
            if tabs.indices.contains(kept.active) { active = tabs[kept.active] }
        }
        if tabs.isEmpty { tabs = [Tab(self)] }
        if active == nil { active = tabs[0] }
        Task {
            // Pages wait for the extensions that want to change them.
            await addons.start()
            let all = waiting ?? []
            waiting = nil
            all.forEach { $0() }
        }
        active.wake()
    }

    func ready(_ then: @escaping () -> Void) {
        if waiting == nil { then() } else { waiting?.append(then) }
    }

    func configuration() -> WKWebViewConfiguration {
        let c = WKWebViewConfiguration()
        c.userContentController = content
        c.webExtensionController = addons.controller
        c.allowsInlineMediaPlayback = true
        c.allowsPictureInPictureMediaPlayback = true
        // What Safari says of itself; without it sites take the app for something in between.
        c.applicationNameForUserAgent = "Version/\(UIDevice.current.systemVersion) Mobile/15E148 Safari/604.1"
        return c
    }

    // MARK: Tabs

    func add(from parent: Tab? = nil, url: URL? = nil) -> Tab {
        let t = Tab(self, url: url)
        t.parent = parent
        // One opened from another belongs beside it.
        let at = parent.flatMap { p in tabs.firstIndex { $0 === p } }.map { $0 + 1 } ?? tabs.count
        tabs.insert(t, at: at)
        addons.controller.didOpenTab(t)
        return t
    }

    @discardableResult
    func open(_ url: URL?, from parent: Tab? = nil, show: Bool = true) -> Tab {
        let t = add(from: parent, url: url)
        if show { activate(t) }
        if let url { t.go(url) }
        save()
        return t
    }

    func activate(_ t: Tab) {
        let old = active
        if old === t { return }
        active = t
        t.wake()
        old?.taps()
        t.taps()
        addons.controller.didActivateTab(t, previousActiveTab: old)
        addons.controller.didSelectTabs([t])
        if let old { addons.controller.didDeselectTabs([old]) }
        save()
    }

    func close(_ t: Tab) {
        guard let i = tabs.firstIndex(where: { $0 === t }) else { return }
        if tabs.count == 1 { _ = add() }
        if t === active { activate(t.parent.flatMap { p in tabs.first { $0 === p } } ?? tabs[i == tabs.count - 1 ? i - 1 : i + 1]) }
        tabs.removeAll { $0 === t }
        addons.controller.didCloseTab(t, windowIsClosing: false)
        t.rest()
        save()
    }

    /// Goes to an address, or searches for what isn't one.
    func visit(_ typed: String) {
        guard let url = Address.url(typed, engine: settings.engine) else { return }
        editing = false
        if url.absoluteString == "about:blank" { open(nil) } else { active.go(url) }
    }

    func save() {
        if saving { return }
        saving = true
        Task {
            try? await Task.sleep(for: .milliseconds(500))
            saving = false
            keep()
        }
    }

    func keep() {
        let kept = tabs.filter { $0.url != nil && !$0.isOwn }
        Disk.write(Kept(tabs: kept.map { .init(url: $0.url!, title: $0.title, desktop: $0.desktop) }, active: kept.firstIndex { $0 === active } ?? -1), session)
    }

    /// Memory is short: only the tab in front keeps its page.
    func shed() { for t in tabs where t !== active { t.rest() } }

    // MARK: What is open over the page

    func show(_ p: Place) {
        if !leaving { after = nil; place = p; return }
        after = { [weak self] in self?.place = p }
        Task {
            // SwiftUI doesn't always say when a sheet is gone.
            try? await Task.sleep(for: .seconds(1.5))
            if leaving { closed() }
        }
    }

    /// Closes what is open; `then` waits until it is gone.
    func close(then: (() -> Void)? = nil) {
        if place == nil { then?(); return }
        after = then
        leaving = true
        place = nil
    }

    func closed() {
        leaving = false
        getting?.cancel()
        getting = nil
        work?.cancel()
        work = nil
        reading?.cancel()
        reading = nil
        let a = after
        after = nil
        a?()
    }

    var placing: Binding<Bool> {
        Binding(get: { self.place != nil }, set: { if !$0, self.place != nil { self.leaving = true; self.place = nil } })
    }

    func say(_ words: String, _ button: String = "", _ then: @escaping () -> Void = {}) {
        let t = Toast(words: words, button: button, then: then)
        withAnimation { toast = t }
        UIAccessibility.post(notification: .announcement, argument: words)
        Task {
            try? await Task.sleep(for: .seconds(button.isEmpty ? 3 : 6))
            if toast == t { hush() }
        }
    }

    func hush() { withAnimation { toast = nil } }

    // MARK: Adding extensions and scripts

    /// Doesn't wait for ever for a server that has gone quiet.
    private static let session: URLSession = {
        let c = URLSessionConfiguration.default
        c.timeoutIntervalForRequest = 20
        c.timeoutIntervalForResource = 180
        return URLSession(configuration: c)
    }()

    static let get: Sources.Get = { url in
        let started = Date()
        let (data, response) = try await session.data(from: url)
        Addons.log.notice("\(url.host ?? "", privacy: .public) gave \(data.count) bytes in \(Date().timeIntervalSince(started)) s")
        if let status = (response as? HTTPURLResponse)?.statusCode, !(200..<300).contains(status) {
            throw Trouble(status == 404 ? "There is nothing at \(url.host ?? "that address") under this name" : "\(url.host ?? "The site") answered with an error (\(status))")
        }
        return data
    }

    func fetch(_ address: String) { get { try await Sources.fetch(address, get: Browser.get) } }

    func take(_ data: Data, named name: String) { get { try await Package.open(data, source: name, get: Browser.get) } }

    private static let mostFileBytes = 128 << 20

    func take(_ file: URL) {
        show(.getting)
        getting?.cancel()
        work?.cancel()
        reading?.cancel()
        let child = Task.detached { () throws -> Data in
            let open = file.startAccessingSecurityScopedResource()
            defer { if open { file.stopAccessingSecurityScopedResource() } }
            try Task.checkCancellation()
            let values: URLResourceValues = try file.resourceValues(forKeys: [.fileSizeKey])
            if let size = values.fileSize, size > Browser.mostFileBytes { throw Trouble("Files over 128 MB can't be added here") }
            let data = try Data(contentsOf: file, options: [])
            try Task.checkCancellation()
            guard data.count <= Browser.mostFileBytes else { throw Trouble("Files over 128 MB can't be added here") }
            return data
        }
        reading = child
        getting = Task {
            do {
                let data = try await child.value
                try Task.checkCancellation()
                reading = nil
                getting = nil
                take(data, named: file.lastPathComponent)
            } catch {
                if Task.isCancelled { return }
                reading = nil
                getting = nil
                close { Task { await Ask.say("That file can't be read", error.localizedDescription) } }
            }
        }
    }

    private func get(_ make: @escaping @Sendable () async throws -> Package) {
        show(.getting)
        getting?.cancel()
        work?.cancel()
        let child = Task.detached(operation: make)
        work = child
        getting = Task {
            do {
                let package = try await child.value
                try Task.checkCancellation()
                Addons.log.notice("unpacked \(package.name, privacy: .public), \(package.files.count) files")
                let c = try await addons.stage(package)
                do { try Task.checkCancellation() } catch {
                    addons.discard(c)
                    throw error
                }
                Addons.log.notice("looked at \(package.name, privacy: .public)")
                work = nil
                getting = nil
                place = .offer(c)
            } catch {
                if Task.isCancelled { return }
                work = nil
                getting = nil
                close { Task { await Ask.say("Nothing to install", error.localizedDescription) } }
            }
        }
    }

    func clearData() async {
        history.clear()
        await WKWebsiteDataStore.default().removeData(ofTypes: WKWebsiteDataStore.allWebsiteDataTypes(), modifiedSince: .distantPast)
        say("Browsing data cleared")
    }
}

/// The app has one window for extensions to see.
extension Browser: WKWebExtensionWindow {
    func tabs(for _: WKWebExtensionContext) -> [any WKWebExtensionTab] { tabs }
    func activeTab(for _: WKWebExtensionContext) -> (any WKWebExtensionTab)? { active }
    func windowType(for _: WKWebExtensionContext) -> WKWebExtension.WindowType { .normal }
    func windowState(for _: WKWebExtensionContext) -> WKWebExtension.WindowState { .normal }
    func isPrivate(for _: WKWebExtensionContext) -> Bool { false }
    func frame(for _: WKWebExtensionContext) -> CGRect {
        if let window = active?.page?.window, !window.bounds.isEmpty { return window.convert(window.bounds, to: nil) }
        let scene = UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first { $0.activationState == .foregroundActive }
        if let window = scene?.windows.first(where: { $0.isKeyWindow }) { return window.convert(window.bounds, to: nil) }
        return UIScreen.main.bounds
    }
    func screenFrame(for _: WKWebExtensionContext) -> CGRect { UIScreen.main.bounds }
}

/// Files that pages hand over, into the app's folder in Files.
@MainActor
final class Downloads: NSObject, WKDownloadDelegate {
    weak var browser: Browser?
    private var going: [ObjectIdentifier: (WKDownload, URL)] = [:]

    func take(_ d: WKDownload) { d.delegate = self }

    func download(_ d: WKDownload, decideDestinationUsing response: URLResponse, suggestedFilename name: String) async -> URL? {
        let to = Disk.free(name)
        going[ObjectIdentifier(d)] = (d, to)
        browser?.say("Downloading \(to.lastPathComponent)")
        return to
    }

    func downloadDidFinish(_ d: WKDownload) {
        guard let (_, file) = going.removeValue(forKey: ObjectIdentifier(d)) else { return }
        browser?.saved(file)
    }

    func download(_ d: WKDownload, didFailWithError error: Error, resumeData: Data?) {
        let name = going.removeValue(forKey: ObjectIdentifier(d))?.1.lastPathComponent ?? "The file"
        browser?.say("\(name) wasn't downloaded: \(error.localizedDescription)")
    }
}

extension Browser {
    func saved(_ file: URL) { say("Saved \(file.lastPathComponent)", "Share") { Ask.share([file]) } }

    /// Keeps something made from the page.
    func keep(_ data: Data, named name: String) async {
        do {
            let to = try await Task.detached { () throws -> URL in
                let to = Disk.free(name)
                try data.write(to: to)
                return to
            }.value
            saved(to)
        } catch { say("\(name) couldn't be saved") }
    }
}
