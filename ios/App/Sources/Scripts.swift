import BrowserCore
import WebKit

/// Runs userscripts, each in a world of its own that pages can't see, and answers their GM_ functions.
@MainActor
final class Scripts: NSObject, WKScriptMessageHandlerWithReply {
    private unowned let browser: Browser
    private var worlds: [String] = []
    private let gm = Scripts.resource("gm"), host = Scripts.resource("gm-host")
    private lazy var session: URLSession = {
        let c = URLSessionConfiguration.ephemeral
        c.httpShouldSetCookies = false
        c.httpCookieAcceptPolicy = .never
        return URLSession(configuration: c)
    }()

    init(_ browser: Browser) { self.browser = browser }

    /// A resource that is one function after a comment.
    private static func resource(_ name: String) -> String {
        guard let u = Bundle.main.url(forResource: name, withExtension: "js"), let s = try? String(contentsOf: u, encoding: .utf8) else { fatalError("no \(name).js") }
        return s.replacingOccurrences(of: #"\A(//.*\n)+"#, with: "", options: .regularExpression).trimmingCharacters(in: .whitespacesAndNewlines)
    }

    private func world(_ a: Addon) -> WKContentWorld { a.record.script?.page == true ? .page : .world(name: "script-" + a.id) }

    /// Puts the scripts that are on into pages opened from now on. Those of extensions are WebKit's own business and stay.
    func refresh() {
        browser.content.removeAllUserScripts()
        for w in worlds { browser.content.removeScriptMessageHandler(forName: "blood", contentWorld: .world(name: w)) }
        worlds = []
        for a in browser.addons.all where a.record.enabled {
            guard let s = a.record.script else { continue }
            if !s.page {
                worlds.append("script-" + a.id)
                browser.content.addScriptMessageHandler(self, contentWorld: world(a), name: "blood")
            }
            let source = s.source(files: { try? Data(contentsOf: a.files.appendingPathComponent($0)) }, gm: gm, host: host)
            browser.content.addUserScript(WKUserScript(source: source, injectionTime: s.at == "document_start" ? .atDocumentStart : .atDocumentEnd, forMainFrameOnly: !s.frames, in: world(a)))
        }
    }

    func run(_ c: Tab.Command, of a: Addon, in t: Tab) {
        t.page?.evaluateJavaScript("__blood.menu(\(literal(c.id)))", in: c.frame, in: world(a)) { _ in }
    }

    func userContentController(_: WKUserContentController, didReceive m: WKScriptMessage) async -> (Any?, String?) {
        guard let a = browser.addons.all.first(where: { world($0) == m.world && $0.isScript }), let script = a.record.script, let body = m.body as? [String: Any],
              let name = body["name"] as? String, let tab = browser.tabs.first(where: { $0.page === m.webView }) else { return (nil, "not here") }
        let args = body["args"] as? [Any] ?? []
        func text(_ i: Int) -> String { args.indices.contains(i) ? args[i] as? String ?? "" : "" }
        do {
            switch name {
            case "get": return (a.values, nil)
            case "set": change(a, args.first as? [String: Any] ?? [:])
            case "remove": change(a, Dictionary(uniqueKeysWithValues: Set(args.first as? [String] ?? []).map { ($0, nil as Any?) }))
            case "gm.openTab":
                guard let u = URL(string: text(0)), u.scheme?.hasPrefix("http") == true else { throw Trouble("Only web addresses open in a tab") }
                browser.open(u, from: tab, show: args.count > 1 ? args[1] as? Bool ?? true : true)
            case "gm.clipboard":
                UIPasteboard.general.string = text(0)
                browser.say("Copied")
            case "gm.menu":
                var list = tab.commands[a.id] ?? []
                list.removeAll { $0.id == text(0) }
                if args.count > 1, let title = args[1] as? String { list.append(.init(id: text(0), title: title, frame: m.frameInfo)) }
                tab.commands[a.id] = list
            case "gm.notify": browser.say([text(0), text(1)].filter { !$0.isEmpty }.joined(separator: ": "))
            case "gm.fetch": return (try await fetch(args.first as? [String: Any] ?? [:], script, from: m.frameInfo.securityOrigin.host), nil)
            case "gm.download":
                let got = try await load(["url": text(0), "cookies": true], script, from: m.frameInfo.securityOrigin.host)
                await browser.keep(got.0, named: text(1).isEmpty ? got.1.suggestedFilename ?? "download" : text(1))
            default: throw Trouble("Not supported: \(name)")
            }
            return (nil, nil)
        } catch { return (nil, error.localizedDescription) }
    }

    /// Keeps values, and tells the same script in every tab.
    private func change(_ a: Addon, _ new: [String: Any?]) {
        var said: [String: Any] = [:]
        for (k, v) in new {
            var c: [String: Any] = [:]
            if let old = a.values[k] { c["oldValue"] = old }
            if let v { c["newValue"] = v }
            a.values[k] = v
            said[k] = c
        }
        a.saveValues()
        for t in browser.tabs { t.page?.evaluateJavaScript("globalThis.__blood?.changed(\(literal(said)))", in: nil, in: world(a)) { _ in } }
    }

    private func load(_ o: [String: Any], _ script: Script, from page: String) async throws -> (Data, HTTPURLResponse) {
        guard let u = URL(string: o["url"] as? String ?? ""), let to = u.host, u.scheme?.hasPrefix("http") == true else { throw Trouble("That's not a web address") }
        guard script.mayAsk(to, from: page) else { throw Trouble("The script has no @connect for \(to)") }
        var r = URLRequest(url: u)
        r.httpMethod = o["method"] as? String ?? "GET"
        r.httpBody = (o["body"] as? String).flatMap { Data(base64Encoded: $0) }
        if o["cookies"] as? Bool == true {
            let all = await WKWebsiteDataStore.default().httpCookieStore.allCookies()
            let mine = all.filter { c in
                let d = c.domain.hasPrefix(".") ? String(c.domain.dropFirst()) : c.domain
                return (to == d || c.domain.hasPrefix(".") && to.hasSuffix("." + d)) && (u.path.isEmpty ? "/" : u.path).hasPrefix(c.path) && (!c.isSecure || u.scheme == "https")
            }
            for (k, v) in HTTPCookie.requestHeaderFields(with: mine) { r.setValue(v, forHTTPHeaderField: k) }
        }
        for (k, v) in o["headers"] as? [String: String] ?? [:] { r.setValue(v, forHTTPHeaderField: k) }
        let (data, response) = try await session.data(for: r)
        guard let h = response as? HTTPURLResponse else { throw Trouble("No answer") }
        return (data, h)
    }

    private func fetch(_ o: [String: Any], _ script: Script, from page: String) async throws -> [String: Any] {
        let (data, h) = try await load(o, script, from: page)
        let headers = h.allHeaderFields.compactMap { k, v in (k as? String).map { [$0, "\(v)"] } }
        return ["status": h.statusCode, "statusText": HTTPURLResponse.localizedString(forStatusCode: h.statusCode), "url": h.url?.absoluteString ?? "", "headers": headers, "body": data.base64EncodedString()]
    }
}
