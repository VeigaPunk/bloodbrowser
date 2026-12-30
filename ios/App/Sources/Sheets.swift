import BrowserCore
import PDFKit
import SwiftUI
import WebKit

struct Sheets: View {
    @EnvironmentObject private var browser: Browser

    var body: some View { content.id(browser.last.id) }

    @ViewBuilder private var content: some View {
        switch browser.last {
        case .menu: MenuSheet(tab: browser.active, addons: browser.addons)
        case .tabs: TabsSheet()
        case .addons: AddonsSheet(addons: browser.addons)
        case .add: AddSheet()
        case .write: WriteSheet()
        case .getting: Panel("Getting it ready") { ProgressView().controlSize(.large).frame(maxWidth: .infinity).padding(28) }
        case .offer(let c): OfferSheet(c: c)
        case .about(let a): AboutSheet(a: a, tab: browser.active)
        case .settings: SettingsSheet()
        case .licenses: LicensesSheet()
        case .page: PageSheet(tab: browser.active)
        case .text(let title, let text, let end): TextSheet(title: title, text: text, end: end)
        case .panel(let a, let url): SidePanel(a: a, url: url)
        }
    }
}

private struct MenuSheet: View {
    @ObservedObject var tab: Tab
    @ObservedObject var addons: Addons
    @EnvironmentObject private var browser: Browser

    var body: some View {
        Panel(tab.isNew ? "Menu" : tab.name) {
            HStack(spacing: 0) {
                quick("chevron.backward", "Back", tab.canGoBack) { tab.page?.goBack() }
                quick("chevron.forward", "Forward", tab.canGoForward) { tab.page?.goForward() }
                quick("arrow.clockwise", "Reload", !tab.isNew) { tab.reload() }
                quick("square.and.arrow.up", "Share", !tab.isNew) { if let u = tab.url { Ask.share([u]) } }
                quick("doc.text.magnifyingglass", "Find in page", tab.page != nil) { tab.page?.findInteraction?.presentFindNavigator(showingReplace: false) }
            }
            .padding(.horizontal, 8)
            Look.line.frame(height: 1).padding(.vertical, 4)
            RowButton("New tab", symbol: "plus") { browser.close { browser.open(nil) } }
            RowButton("Extensions and scripts", symbol: "puzzlepiece.extension") { browser.show(.addons) }
            if let u = tab.url?.absoluteString, Sources.canInstall(u) || Sources.isGitHub(u) { RowButton("Install from this page", symbol: "arrow.down.circle") { browser.fetch(u) } }
            if !tab.isNew {
                Toggle(isOn: Binding(get: { tab.desktop }, set: { on in tab.setDesktop(on); browser.close() })) { Row("Desktop site", symbol: "desktopcomputer") }.padding(.trailing, 20)
                RowButton("Save or read this page", "Markdown, text, screenshot, PDF", symbol: "doc.richtext") { browser.show(.page) }
            }
            ForEach(addons.all.filter { tab.commands[$0.id]?.isEmpty == false }) { a in
                ForEach(tab.commands[a.id] ?? []) { c in RowButton(c.title, a.record.name, symbol: "play") { browser.close { browser.scripts.run(c, of: a, in: tab) } } }
            }
            RowButton("Settings", symbol: "gearshape") { browser.show(.settings) }
        }
    }

    private func quick(_ symbol: String, _ says: String, _ on: Bool, _ then: @escaping () -> Void) -> some View {
        IconButton(symbol: symbol, says: says, on: on) { browser.close(then: then) }.frame(maxWidth: .infinity)
    }
}

private struct TabsSheet: View {
    @EnvironmentObject private var browser: Browser

    var body: some View {
        Panel(title: "Tabs", tools: { IconButton(symbol: "plus", says: "New tab") { browser.close { browser.open(nil) } } }) {
            ForEach(browser.tabs) { t in TabRow(tab: t, front: t === browser.active) }
        }
    }

    private struct TabRow: View {
        @ObservedObject var tab: Tab
        let front: Bool
        @EnvironmentObject private var browser: Browser

        var body: some View {
            HStack(spacing: 0) {
                Button { browser.close { browser.activate(tab) } } label: { Row(tab.name, Address.host(tab.url), symbol: tab.isNew ? "drop" : "doc") }.buttonStyle(Pressed())
                IconButton(symbol: "xmark", says: "Close \(tab.name)") { browser.close(tab) }.padding(.trailing, 6)
            }
            .background(front ? Look.field : .clear)
        }
    }
}

/// An extension's own picture, or a script's sign.
struct Picture: View {
    let icon: UIImage?
    var script = false

    var body: some View {
        if let icon { Image(uiImage: icon).resizable().scaledToFit() } else { Image(systemName: script ? "chevron.left.forwardslash.chevron.right" : "puzzlepiece.extension") }
    }
}

private struct AddonsSheet: View {
    @ObservedObject var addons: Addons
    @EnvironmentObject private var browser: Browser
    @State private var file = false

    var body: some View {
        Panel("Extensions and scripts") {
            if addons.all.isEmpty {
                Text("Extensions made for Chrome or Firefox, and userscripts, work on your pages here. Add one from a store, GitHub, Greasy Fork or a file.")
                    .font(.subheadline).foregroundStyle(Look.muted).padding(.horizontal, 20).padding(.vertical, 8)
            }
            ForEach(addons.all) { a in One(a: a) }
            HStack(spacing: 10) {
                Button("Add from a link") { browser.show(.add) }.buttonStyle(Wide(filled: true))
                Button("Add from a file") { file = true }.buttonStyle(Wide())
            }
            .padding(.horizontal, 20).padding(.top, 12)
        }
        .modifier(PicksFile(shown: $file))
    }

    private struct One: View {
        @ObservedObject var a: Addon
        @EnvironmentObject private var browser: Browser

        var body: some View {
            HStack(spacing: 0) {
                Button {
                    if a.record.enabled, browser.addons.hasAction(a) { browser.close { browser.addons.click(a) } } else { browser.show(.about(a)) }
                } label: { Row(title: a.record.name, more: more) { Picture(icon: a.icon, script: a.isScript) } }.buttonStyle(Pressed())
                IconButton(symbol: "gearshape", says: "About \(a.record.name)") { browser.show(.about(a)) }.padding(.trailing, 6)
            }
            .opacity(a.record.enabled ? 1 : 0.6)
        }

        private var more: String {
            !a.record.enabled ? "Off" : a.record.script.map { "Script · " + $0.sites.prefix(3).joined(separator: ", ") } ?? (a.badge.isEmpty ? a.record.version : a.badge)
        }
    }
}

private struct AddSheet: View {
    @EnvironmentObject private var browser: Browser
    @State private var text = ""
    @State private var file = false

    var body: some View {
        Panel("Add an extension or script") {
            TextField("Link, or a GitHub owner/repository", text: $text)
                .keyboardType(.URL).textInputAutocapitalization(.never).autocorrectionDisabled().submitLabel(.go).onSubmit(go)
                .foregroundStyle(Look.ink).padding(.horizontal, 16).frame(height: 48).background(Look.field, in: RoundedRectangle(cornerRadius: 14)).padding(.horizontal, 20).padding(.top, 4)
                .accessibilityIdentifier("link")
            Button("Get it", action: go).buttonStyle(Wide(filled: true)).disabled(text.isEmpty).opacity(text.isEmpty ? 0.5 : 1).padding(.horizontal, 20).padding(.top, 12)
            Text("Works with the Chrome Web Store, Edge Add-ons, Firefox Add-ons, GitHub, Greasy Fork, and links to .crx, .xpi, .zip and .js files.")
                .font(.footnote).foregroundStyle(Look.muted).padding(.horizontal, 20).padding(.vertical, 12)
            RowButton("Choose a file", ".crx, .xpi, .zip or .js", symbol: "folder") { file = true }
            RowButton("Write a script", "Paste or type JavaScript", symbol: "chevron.left.forwardslash.chevron.right") { browser.show(.write) }
            store("Browse the Chrome Web Store", "https://chromewebstore.google.com/category/extensions")
            store("Browse Greasy Fork", "https://greasyfork.org/scripts")
        }
        .modifier(PicksFile(shown: $file))
    }

    private func go() {
        let t = text.trimmingCharacters(in: .whitespacesAndNewlines)
        if !t.isEmpty { browser.fetch(t) }
    }

    private func store(_ title: String, _ url: String) -> some View {
        RowButton(title, Address.host(URL(string: url)), symbol: "globe") { browser.close { browser.open(URL(string: url)) } }
    }
}

private struct WriteSheet: View {
    @EnvironmentObject private var browser: Browser
    @State private var text = ""
    @FocusState private var typing: Bool

    var body: some View {
        Panel("New script", scrolls: false) {
            TextEditor(text: $text).focused($typing).font(.system(size: 14, design: .monospaced)).textInputAutocapitalization(.never).autocorrectionDisabled().scrollContentBackground(.hidden)
                .overlay(alignment: .topLeading) {
                    if text.isEmpty {
                        Text(verbatim: "// ==UserScript==\n// @name   My script\n// @match  https://example.com/*\n// ==/UserScript==\n\ndocument.body.style.background = 'gold';")
                            .font(.system(size: 14, design: .monospaced)).foregroundStyle(Look.muted).padding(.top, 8).padding(.leading, 5).allowsHitTesting(false).accessibilityHidden(true)
                    }
                }
                .padding(.horizontal, 16).accessibilityIdentifier("script")
            Button("Continue") { browser.take(Data(text.utf8), named: "My script.user.js") }.buttonStyle(Wide(filled: true)).disabled(text.isEmpty).opacity(text.isEmpty ? 0.5 : 1).padding(20)
        }
        .onAppear { typing = true }
    }
}

private struct Head: View {
    let name: String, more: String, icon: UIImage?, script: Bool

    var body: some View {
        HStack(spacing: 16) {
            Picture(icon: icon, script: script).font(.system(size: 28)).foregroundStyle(Look.muted).frame(width: 48, height: 48)
            VStack(alignment: .leading, spacing: 2) {
                Text(name).font(.body.weight(.medium)).foregroundStyle(Look.ink)
                Text([script ? "Script" : "Extension", more].filter { !$0.isEmpty }.joined(separator: " · ")).font(.footnote).foregroundStyle(Look.muted)
            }
            Spacer(minLength: 0)
        }
        .padding(.horizontal, 20).padding(.vertical, 6)
    }
}

private struct Facts: View {
    let details: String, can: [String], cannot: [String], source: String

    var body: some View {
        VStack(alignment: .leading, spacing: 14) {
            if !details.isEmpty { Text(details).font(.subheadline).foregroundStyle(Look.ink) }
            part("It can", can)
            part("Not available here", cannot)
            if source.contains("://") { Text("From " + source.replacingOccurrences(of: #"^https?://"#, with: "", options: .regularExpression)).font(.footnote).foregroundStyle(Look.muted).lineLimit(2) }
        }
        .padding(.horizontal, 20).padding(.vertical, 6)
    }

    @ViewBuilder private func part(_ title: String, _ lines: [String]) -> some View {
        if !lines.isEmpty {
            VStack(alignment: .leading, spacing: 4) {
                Text(title).font(.footnote).foregroundStyle(Look.muted)
                ForEach(lines, id: \.self) { l in HStack(alignment: .firstTextBaseline, spacing: 8) { Text("•").accessibilityHidden(true); Text(l) }.font(.subheadline).foregroundStyle(Look.ink) }
            }
        }
    }
}

/// One look at what it is and may do, one tap to have it.
private struct OfferSheet: View {
    let c: Addons.Candidate
    @EnvironmentObject private var browser: Browser
    @State private var done = false

    var body: some View {
        let p = c.package
        Panel(c.replaces == nil ? "Install this?" : "Update this?") {
            Head(name: p.name, more: (c.replaces.map { "\($0) → " } ?? "") + p.version, icon: c.icon, script: p.script != nil)
            Facts(details: p.details, can: c.can, cannot: c.cannot, source: p.source)
            HStack(spacing: 10) {
                Button("Cancel") { browser.close() }.buttonStyle(Wide())
                Button(c.replaces == nil ? "Install" : "Update", action: install).buttonStyle(Wide(filled: true))
            }
            .padding(.horizontal, 20).padding(.top, 14)
        }
        .onDisappear { if !done { browser.addons.discard(c) } }
    }

    private func install() {
        done = true
        browser.close {
            Task {
                do {
                    let a = try await browser.addons.install(c)
                    let opens = browser.addons.hasAction(a)
                    browser.say("\(a.record.name) is ready", opens ? "Open" : "Show") { if opens { browser.addons.click(a) } else { browser.show(.about(a)) } }
                } catch { await Ask.say("It couldn't be installed", error.localizedDescription) }
            }
        }
    }
}

private struct AboutSheet: View {
    @ObservedObject var a: Addon
    @ObservedObject var tab: Tab
    @EnvironmentObject private var browser: Browser

    var body: some View {
        Panel("About") {
            Toggle(isOn: Binding(get: { a.record.enabled }, set: { browser.addons.enable(a, $0) })) { Head(name: a.record.name, more: a.record.version, icon: a.icon, script: a.isScript) }
                .padding(.trailing, 20).accessibilityLabel(a.record.name)
            Facts(details: a.record.details, can: can, cannot: cannot, source: a.record.source)
            if let e = a.context?.errors, !e.isEmpty {
                Text("WebKit reports: " + Set(e.map(\.localizedDescription)).sorted().joined(separator: " ")).font(.footnote).foregroundStyle(Look.muted).textSelection(.enabled).padding(.horizontal, 20).padding(.bottom, 8)
            }
            ForEach(tab.commands[a.id] ?? []) { c in RowButton(c.title, symbol: "play") { browser.close { browser.scripts.run(c, of: a, in: tab) } } }
            if let context = a.context {
                ForEach(context.commands, id: \.id) { c in RowButton(c.title, symbol: "play") { browser.close { context.performCommand(c) } } }
                if let u = context.optionsPageURL { RowButton("Options", symbol: "gearshape") { browser.close { browser.open(u) } } }
            }
            if a.record.source.contains("://") { RowButton("Look for an update", symbol: "arrow.clockwise", action: update) }
            RowButton("Remove", symbol: "trash") {
                Task {
                    guard await Ask.question("Remove \(a.record.name)?", "What it has saved goes too.", ["Cancel", "Remove"]).0 == 1 else { return }
                    browser.close { Task { await browser.addons.remove(a) } }
                }
            }
        }
    }

    private var can: [String] {
        if let s = a.record.script { return Words.grants(permissions: [], hosts: s.patterns) }
        guard let c = a.context else { return [] }
        return Words.grants(permissions: c.currentPermissions.map(\.rawValue), hosts: c.currentPermissionMatchPatterns.map(\.string))
    }

    private var cannot: [String] { a.record.script?.missing ?? a.context.map { Words.missing($0.webExtension.manifest) } ?? [] }

    private func update() {
        browser.close {
            browser.say("Looking for an update")
            Task {
                do {
                    if let c = try await browser.addons.update(a) { browser.show(.offer(c)) } else { browser.say("\(a.record.name) is up to date") }
                } catch { browser.say("That didn't work: \(error.localizedDescription)") }
            }
        }
    }
}

/// The page as something to keep.
private struct PageSheet: View {
    let tab: Tab
    @EnvironmentObject private var browser: Browser

    var body: some View {
        Panel("This page") {
            read("Read as Markdown", "doc.richtext", "markdown", "Markdown", "md")
            read("Read as plain text", "text.alignleft", "text", "Text", "txt")
            read("All links", "link", "links", "Links", "txt")
            read("Source", "chevron.left.forwardslash.chevron.right", "html", "Source", "html")
            RowButton("Screenshot of the whole page", "Saved to Files", symbol: "photo") { keep("png") { d in try Self.picture(of: d) } }
            RowButton("Save as PDF", "Saved to Files", symbol: "arrow.down.doc") { keep("pdf") { $0 } }
        }
    }

    private func read(_ title: String, _ symbol: String, _ how: String, _ short: String, _ end: String) -> some View {
        RowButton(title, symbol: symbol) {
            Task { do { browser.show(.text(title: short, text: try await tab.read(how), end: end)) } catch { browser.close { browser.say("That didn't work: \(error.localizedDescription)") } } }
        }
    }

    private func keep(_ end: String, _ make: @escaping @Sendable (Data) throws -> Data) {
        browser.close {
            Task {
                do {
                    guard let page = tab.page else { throw Trouble("There is no page here") }
                    let pdf = try await page.pdf()
                    let data = try await Task.detached { try make(pdf) }.value
                    await browser.keep(data, named: tab.name + "." + end)
                } catch { browser.say("That didn't work: \(error.localizedDescription)") }
            }
        }
    }

    /// The PDF is one tall sheet, so its picture is the whole page's.
    private nonisolated static func picture(of pdf: Data) throws -> Data {
        guard let sheet = PDFDocument(data: pdf)?.page(at: 0) else { throw Trouble("The page can't be drawn") }
        let size = sheet.bounds(for: .mediaBox).size
        guard size.width > 0, size.height > 0, size.width.isFinite, size.height.isFinite else { throw Trouble("The page can't be drawn") }
        // Very long pages get coarser, and neither side goes past 16,384 pixels, or the picture would not fit in memory.
        let scale = min(2, (40_000_000 / max(1, size.width * size.height)).squareRoot(), 16_384 / size.width, 16_384 / size.height)
        let pixels = CGSize(width: max(1, (size.width * scale).rounded(.down)), height: max(1, (size.height * scale).rounded(.down)))
        let format = UIGraphicsImageRendererFormat()
        format.scale = 1
        format.opaque = true
        return UIGraphicsImageRenderer(size: pixels, format: format).pngData { c in
            UIColor.white.setFill()
            c.fill(CGRect(origin: .zero, size: pixels))
            c.cgContext.translateBy(x: 0, y: pixels.height)
            c.cgContext.scaleBy(x: pixels.width / size.width, y: -pixels.height / size.height)
            sheet.draw(with: .mediaBox, to: c.cgContext)
        }
    }
}

private struct TextSheet: View {
    let title: String, text: String, end: String
    @EnvironmentObject private var browser: Browser

    var body: some View {
        Panel(title: title, scrolls: false, tools: {
            IconButton(symbol: "doc.on.doc", says: "Copy") { UIPasteboard.general.string = text; browser.close { browser.say("Copied") } }
            IconButton(symbol: "arrow.down.to.line", says: "Save") { browser.close { Task { await browser.keep(Data(text.utf8), named: "\(browser.active.name).\(end)") } } }
        }) { LongText(text: text, mono: title != "Text") }
    }
}

/// A book's worth of text, laid out as it is scrolled.
struct LongText: UIViewRepresentable {
    let text: String
    var mono = true

    private var font: UIFont {
        mono ? UIFontMetrics(forTextStyle: .body).scaledFont(for: .monospacedSystemFont(ofSize: 13, weight: .regular)) : .preferredFont(forTextStyle: .body)
    }

    func makeUIView(context: Context) -> UITextView {
        let v = UITextView()
        v.isEditable = false
        v.backgroundColor = .clear
        v.textColor = UIColor(Look.ink)
        v.font = font
        v.adjustsFontForContentSizeCategory = true
        v.textContainerInset = UIEdgeInsets(top: 8, left: 15, bottom: 24, right: 15)
        v.accessibilityIdentifier = "text"
        v.text = text
        return v
    }

    func updateUIView(_ v: UITextView, context: Context) { v.font = font }
}

private struct SettingsSheet: View {
    @EnvironmentObject private var browser: Browser
    @EnvironmentObject private var settings: Settings

    var body: some View {
        Panel("Settings") {
            choice("Search with", "", "magnifyingglass", $settings.search, Address.engines.map { ($0.name, $0.name) })
            choice("Colors", "For the app and for pages that have them", "circle.lefthalf.filled", $settings.theme, [("dark", "Dark"), ("light", "Light"), ("system", "Same as the iPhone")])
                .onChange(of: settings.theme) { settings.apply() }
            RowButton("Clear browsing data", "Cookies, site data and history", symbol: "trash") {
                Task {
                    guard await Ask.question("Clear browsing data?", "You'll be signed out of websites. Extensions, scripts and what they keep stay.", ["Cancel", "Clear"]).0 == 1 else { return }
                    browser.close { Task { await browser.clearData() } }
                }
            }
            RowButton("Licenses", symbol: "info.circle") { browser.show(.licenses) }
            Text("Blood Browser for iPhone \(Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String ?? "")\nEngine: WebKit, from iOS").font(.caption).foregroundStyle(Look.muted).padding(.horizontal, 20).padding(.top, 12)
        }
    }

    private func choice(_ title: String, _ more: String, _ symbol: String, _ value: Binding<String>, _ all: [(String, String)]) -> some View {
        HStack(spacing: 0) {
            Row(title, more, symbol: symbol)
            Picker(title, selection: value) { ForEach(all, id: \.0) { Text($0.1).tag($0.0) } }.pickerStyle(.menu).labelsHidden().padding(.trailing, 8)
        }
    }
}

private struct LicensesSheet: View {
    var body: some View {
        Panel("Licenses", scrolls: false) { LongText(text: Bundle.main.url(forResource: "licenses", withExtension: "txt").flatMap { try? String(contentsOf: $0, encoding: .utf8) } ?? "") }
    }
}

/// An extension's side panel. The page stays usable above it.
private struct SidePanel: View {
    @ObservedObject var a: Addon
    let url: URL
    @EnvironmentObject private var browser: Browser

    var body: some View {
        VStack(spacing: 0) {
            HStack {
                Text(a.record.name).font(.title3.weight(.medium)).foregroundStyle(Look.ink).lineLimit(1).accessibilityAddTraits(.isHeader)
                Spacer(minLength: 8)
                IconButton(symbol: "xmark", says: "Close") { browser.close() }
            }
            .padding(.leading, 20).padding(.trailing, 6).padding(.top, 14)
            if let c = a.context?.webViewConfiguration { PanelPage(configuration: c, url: url) }
        }
        .background(Look.surface)
        .presentationDetents([.medium, .large])
        .presentationDragIndicator(.visible)
        .presentationBackgroundInteraction(.enabled(upThrough: .medium))
        .presentationBackground(Look.surface)
    }

    private struct PanelPage: UIViewRepresentable {
        let configuration: WKWebViewConfiguration, url: URL
        @EnvironmentObject private var browser: Browser

        func makeCoordinator() -> Links { Links(browser) }

        func makeUIView(context: Context) -> WKWebView {
            let w = WKWebView(frame: .zero, configuration: configuration)
            w.uiDelegate = context.coordinator
            w.isInspectable = true
            w.isOpaque = false
            w.backgroundColor = UIColor(Look.surface)
            w.accessibilityIdentifier = "panel"
            w.load(URLRequest(url: url))
            return w
        }

        func updateUIView(_: WKWebView, context: Context) {}
    }

    /// Links that ask for a window of their own open in a tab.
    @MainActor
    private final class Links: NSObject, WKUIDelegate {
        private let browser: Browser
        init(_ browser: Browser) { self.browser = browser }

        func webView(_: WKWebView, createWebViewWith _: WKWebViewConfiguration, for action: WKNavigationAction, windowFeatures _: WKWindowFeatures) -> WKWebView? {
            if let u = action.request.url { browser.open(u) }
            return nil
        }
    }
}
