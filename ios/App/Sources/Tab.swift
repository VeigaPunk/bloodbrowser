import BrowserCore
import Combine
import SwiftUI
import WebKit

/// One tab: an address, and the web view that shows it once the tab was looked at.
@MainActor
final class Tab: NSObject, ObservableObject, Identifiable {
    struct Failure: Equatable { let title: String, words: String }

    let id = UUID()
    unowned let browser: Browser
    /// Nil on a new tab.
    @Published var url: URL?
    @Published var title = ""
    @Published var loading = false
    @Published var progress = 0.0
    @Published var failure: Failure?
    @Published var desktop = false
    @Published private(set) var canGoBack = false
    @Published private(set) var canGoForward = false
    /// What scripts put in the menu, by script.
    @Published var commands: [String: [Command]] = [:]
    private(set) var page: WKWebView?
    weak var parent: Tab?
    private var watching: Set<AnyCancellable> = []

    struct Command: Identifiable {
        let id: String, title: String
        let frame: WKFrameInfo
    }

    init(_ browser: Browser, url: URL? = nil, title: String = "") {
        self.browser = browser
        self.url = url
        self.title = title
    }

    var isNew: Bool { url == nil }
    var name: String { isNew ? "New tab" : title.isEmpty ? Address.host(url) : title }
    /// An extension's own page.
    var isOwn: Bool { url?.scheme == "webkit-extension" }

    func go(_ to: URL) {
        failure = nil
        url = to
        browser.ready { [weak self] in
            guard let self else { return }
            // An extension's pages open only in a view made for them.
            let own = browser.addons.controller.extensionContext(for: to)
            if page == nil || own != nil || page?.url?.scheme == "webkit-extension" { make(own?.webViewConfiguration ?? browser.configuration()) }
            page?.load(URLRequest(url: to))
        }
    }

    /// Loads what the tab was on when the app was last open.
    func wake() { if page == nil, let url { go(url) } }

    /// Takes the view WebKit wants for a window that a page opened.
    @discardableResult
    func make(_ configuration: WKWebViewConfiguration) -> WKWebView {
        rest()
        let w = WKWebView(frame: CGRect(x: 0, y: 0, width: 390, height: 700), configuration: configuration)
        w.navigationDelegate = self
        w.uiDelegate = self
        w.allowsBackForwardNavigationGestures = true
        w.allowsLinkPreview = true
        w.isFindInteractionEnabled = true
        w.isInspectable = true
        // Dark until the first page is there. After that a page without colors of its own gets the white it was written for.
        w.isOpaque = false
        w.backgroundColor = UIColor(Look.surface)
        w.accessibilityIdentifier = "page"
        let pull = UIRefreshControl()
        pull.addAction(UIAction { [weak self, weak pull] _ in
            self?.reload()
            pull?.endRefreshing()
        }, for: .valueChanged)
        w.scrollView.refreshControl = pull
        page = w
        w.publisher(for: \.title).sink { [weak self] t in self?.changed(title: t ?? "") }.store(in: &watching)
        w.publisher(for: \.url).sink { [weak self] u in
            guard let self, let u, u.absoluteString != "about:blank" else { return }
            url = u
            tell(.URL)
        }.store(in: &watching)
        w.publisher(for: \.estimatedProgress).sink { [weak self] p in self?.progress = p }.store(in: &watching)
        w.publisher(for: \.isLoading).sink { [weak self] l in
            self?.loading = l
            self?.tell(.loading)
        }.store(in: &watching)
        w.publisher(for: \.canGoBack).sink { [weak self] b in self?.canGoBack = b }.store(in: &watching)
        w.publisher(for: \.canGoForward).sink { [weak self] b in self?.canGoForward = b }.store(in: &watching)
        browser.objectWillChange.send()
        return w
    }

    private func changed(title t: String) {
        if t == title || page?.url == nil { return }
        title = t
        tell(.title)
        if let url, !t.isEmpty { browser.history.add(url, t) }
        browser.save()
    }

    private func tell(_ what: WKWebExtension.TabChangedProperties) {
        browser.addons.controller.didChangeTabProperties(what, for: self)
    }

    /// Lets the view go; the address stays.
    func rest() {
        watching = []
        page?.stopLoading()
        page?.navigationDelegate = nil
        page?.uiDelegate = nil
        page?.removeFromSuperview()
        page = nil
        commands = [:]
        loading = false
        canGoBack = false
        canGoForward = false
    }

    func reload() {
        if failure != nil || page?.url == nil { if let url { go(url) } } else { page?.reload() }
    }

    func setDesktop(_ on: Bool) {
        desktop = on
        page?.reloadFromOrigin()
    }

    private func fail(_ error: Error) {
        let e = error as NSError
        // Stopped by the person, or turned into a download.
        if e.domain == NSURLErrorDomain && e.code == NSURLErrorCancelled || e.domain == "WebKitErrorDomain" && e.code == 102 { return }
        if let to = e.userInfo[NSURLErrorFailingURLErrorKey] as? URL { url = to }
        failure = Failure(title: "This page didn't load", words: e.localizedDescription)
    }

    /// While an extension's panel is open, taps reach what the extension listens to.
    func taps() {
        guard let page, let file = Bundle.main.url(forResource: "taps", withExtension: "js"), let s = try? String(contentsOf: file, encoding: .utf8) else { return }
        var on = false
        if case .panel? = browser.place, browser.active === self { on = true }
        page.evaluateJavaScript("(\(s.replacingOccurrences(of: #"(?m)^//.*\n"#, with: "", options: .regularExpression)))(\(on))", in: nil, in: .world(name: "app")) { _ in }
    }

    func read(_ how: String) async throws -> String {
        guard let page, let file = Bundle.main.url(forResource: "read", withExtension: "js") else { throw Trouble("There is no page here") }
        let answer = try await page.callAsyncJavaScript("return (\(try String(contentsOf: file, encoding: .utf8).replacingOccurrences(of: #"^//.*\n"#, with: "", options: .regularExpression)))(how)",
                                                        arguments: ["how": how], in: nil, contentWorld: .world(name: "app"))
        return answer as? String ?? ""
    }
}

extension Tab: WKNavigationDelegate {
    func webView(_ w: WKWebView, decidePolicyFor action: WKNavigationAction, preferences: WKWebpagePreferences,
                 decisionHandler: @escaping @MainActor (WKNavigationActionPolicy, WKWebpagePreferences) -> Void) {
        preferences.preferredContentMode = desktop ? .desktop : .recommended
        guard let to = action.request.url, action.targetFrame?.isMainFrame != false else { return decisionHandler(.allow, preferences) }
        let scheme = to.scheme?.lowercased() ?? ""
        if Sources.isFile(to.absoluteString) {
            decisionHandler(.cancel, preferences)
            browser.fetch(to.absoluteString)
        } else if scheme == "webkit-extension", w.url?.scheme != "webkit-extension", browser.addons.controller.extensionContext(for: to)?.webViewConfiguration != nil, action.navigationType != .backForward, !isLoadingOwn(to) {
            decisionHandler(.cancel, preferences)
            browser.open(to, from: self)
        } else if ["http", "https", "about", "blob", "data", "webkit-extension"].contains(scheme) {
            decisionHandler(action.shouldPerformDownload ? .download : .allow, preferences)
        } else {
            decisionHandler(.cancel, preferences)
            // Only a tap may ask to leave, or a page could nag.
            guard action.navigationType == .linkActivated else { return }
            Task {
                let (n, _) = await Ask.question("Leave Blood Browser?", "This page wants to open another app (\(scheme): link).", ["Stay", "Open app"])
                if n == 1, !(await UIApplication.shared.open(to)) { await Ask.say("No app opens this link", "") }
            }
        }
    }

    /// The first load of a view that was made for an extension's page.
    private func isLoadingOwn(_ to: URL) -> Bool { isOwn && page?.url == nil }

    func webView(_ w: WKWebView, decidePolicyFor response: WKNavigationResponse, decisionHandler: @escaping @MainActor (WKNavigationResponsePolicy) -> Void) {
        let attached = (response.response as? HTTPURLResponse)?.value(forHTTPHeaderField: "Content-Disposition")?.lowercased().hasPrefix("attachment") == true
        decisionHandler(response.canShowMIMEType && !attached ? .allow : .download)
    }

    func webView(_ w: WKWebView, navigationAction: WKNavigationAction, didBecome download: WKDownload) { browser.downloads.take(download) }
    func webView(_ w: WKWebView, navigationResponse: WKNavigationResponse, didBecome download: WKDownload) { browser.downloads.take(download) }

    func webView(_ w: WKWebView, didCommit _: WKNavigation!) {
        failure = nil
        w.isOpaque = true
        commands = [:]
        browser.save()
    }

    func webView(_ w: WKWebView, didFinish _: WKNavigation!) {
        if let url { browser.history.add(url, w.title ?? "") }
        taps()
    }
    func webView(_ w: WKWebView, didFail _: WKNavigation!, withError error: Error) { fail(error) }
    func webView(_ w: WKWebView, didFailProvisionalNavigation _: WKNavigation!, withError error: Error) { fail(error) }
    func webViewWebContentProcessDidTerminate(_ w: WKWebView) {
        failure = Failure(title: "This page stopped", words: "The iPhone closed it, most often to free memory. Your other tabs are fine.")
    }

    func webView(_ w: WKWebView, respondTo challenge: URLAuthenticationChallenge) async -> (URLSession.AuthChallengeDisposition, URLCredential?) {
        let space = challenge.protectionSpace
        guard [NSURLAuthenticationMethodHTTPBasic, NSURLAuthenticationMethodHTTPDigest].contains(space.authenticationMethod), challenge.previousFailureCount < 3 else { return (.performDefaultHandling, nil) }
        let (n, typed) = await Ask.question("Sign in to \(space.host)", space.isProxy() ? "Proxy" : "", ["Cancel", "Sign in"], fields: [("User name", "", false), ("Password", "", true)])
        return n == 1 && typed.count == 2 ? (.useCredential, URLCredential(user: typed[0], password: typed[1], persistence: .forSession)) : (.cancelAuthenticationChallenge, nil)
    }
}

extension Tab: WKUIDelegate {
    func webView(_ w: WKWebView, createWebViewWith configuration: WKWebViewConfiguration, for action: WKNavigationAction, windowFeatures: WKWindowFeatures) -> WKWebView? {
        let t = browser.add(from: self)
        t.url = action.request.url ?? URL(string: "about:blank")
        let view = t.make(configuration)
        browser.activate(t)
        return view
    }

    func webViewDidClose(_ w: WKWebView) { browser.close(self) }

    func webView(_ w: WKWebView, runJavaScriptAlertPanelWithMessage message: String, initiatedByFrame frame: WKFrameInfo) async {
        await Ask.say(frame.securityOrigin.host, message)
    }

    func webView(_ w: WKWebView, runJavaScriptConfirmPanelWithMessage message: String, initiatedByFrame frame: WKFrameInfo) async -> Bool {
        await Ask.question(frame.securityOrigin.host, message, ["Cancel", "OK"]).0 == 1
    }

    func webView(_ w: WKWebView, runJavaScriptTextInputPanelWithPrompt prompt: String, defaultText: String?, initiatedByFrame frame: WKFrameInfo) async -> String? {
        let (n, typed) = await Ask.question(frame.securityOrigin.host, prompt, ["Cancel", "OK"], fields: [("", defaultText ?? "", false)])
        return n == 1 ? typed.first : nil
    }

    func webView(_ w: WKWebView, contextMenuConfigurationForElement element: WKContextMenuElementInfo, completionHandler: @escaping @MainActor (UIContextMenuConfiguration?) -> Void) {
        guard let link = element.linkURL, link.scheme?.hasPrefix("http") == true else { return completionHandler(nil) }
        completionHandler(UIContextMenuConfiguration(actionProvider: { [weak self] suggested in
            guard let self else { return UIMenu(children: suggested) }
            var own = [UIAction(title: "Open in a new tab", image: UIImage(systemName: "plus.square.on.square")) { _ in
                self.browser.open(link, from: self, show: false)
                self.browser.say("Opened in a new tab")
            }]
            if Sources.canInstall(link.absoluteString) {
                own.insert(UIAction(title: "Install", image: UIImage(systemName: "puzzlepiece.extension")) { _ in self.browser.fetch(link.absoluteString) }, at: 0)
            }
            return UIMenu(children: [UIMenu(options: .displayInline, children: own)] + suggested)
        }))
    }
}

/// What extensions see of a tab.
extension Tab: WKWebExtensionTab {
    func window(for _: WKWebExtensionContext) -> (any WKWebExtensionWindow)? { browser }
    func indexInWindow(for _: WKWebExtensionContext) -> Int { browser.tabs.firstIndex { $0 === self } ?? NSNotFound }
    func parentTab(for _: WKWebExtensionContext) -> (any WKWebExtensionTab)? { parent }
    func webView(for _: WKWebExtensionContext) -> WKWebView? { page }
    func title(for _: WKWebExtensionContext) -> String? { title }
    func url(for _: WKWebExtensionContext) -> URL? { url ?? URL(string: "about:blank") }
    func isLoadingComplete(for _: WKWebExtensionContext) -> Bool { !loading }
    func isSelected(for _: WKWebExtensionContext) -> Bool { browser.active === self }
    func shouldGrantPermissionsOnUserGesture(for _: WKWebExtensionContext) -> Bool { true }

    func loadURL(_ url: URL, for _: WKWebExtensionContext) async throws { go(url) }
    func reload(fromOrigin: Bool, for _: WKWebExtensionContext) async throws { reload() }
    func goBack(for _: WKWebExtensionContext) async throws { page?.goBack() }
    func goForward(for _: WKWebExtensionContext) async throws { page?.goForward() }
    func activate(for _: WKWebExtensionContext) async throws { browser.activate(self) }
    func close(for _: WKWebExtensionContext) async throws { browser.close(self) }
}
