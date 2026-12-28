import Foundation

/// Fits an extension to WebKit on a phone: a background that may sleep, and the side panel it has no name for.
enum Panel {
    static let file = "blood-panel.js", background = "blood-background.js"

    /// Gives the panel's page, if the extension has one.
    static func fit(_ m: inout [String: Any], _ files: inout [String: Data]) -> String? {
        var b = m["background"] as? [String: Any]
        // iPhones keep no background page alive. WebKit wakes it for events instead, when the manifest agrees.
        if b?["persistent"] as? Bool != nil || m["manifest_version"] as? Int == 2, b != nil { b?["persistent"] = false }
        defer { if let b { m["background"] = b } }

        let names = (m["permissions"] as? [Any] ?? []).compactMap { $0 as? String }
        let side = (m["side_panel"] as? [String: Any])?["default_path"] as? String
        let bar = (m["sidebar_action"] as? [String: Any])?["default_panel"] as? String
        guard side != nil || names.contains("sidePanel") || bar != nil else { return nil }
        let path = (side ?? bar ?? "").without("^/")
        m["permissions"] = names.filter { $0 != "sidePanel" && $0 != "nativeMessaging" } + ["nativeMessaging"]
        files[file] = Data(shim(path, sidebar: side == nil && !names.contains("sidePanel")).utf8)
        if let worker = b?["service_worker"] as? String {
            let original = "/" + worker.without(#"^\.?/"#)
            files[background] = Data((b?["type"] as? String == "module"
                ? "import \"/\(file)\";\nimport \(literal(original));\n"
                : "importScripts(\"/\(file)\", \(literal(original)));\n").utf8)
            b?["service_worker"] = background
        }
        if let scripts = b?["scripts"] as? [String] { b?["scripts"] = [file] + scripts }
        // Its own pages find the panel's functions too.
        for (name, data) in files where name.has(#"\.html?$"#, .caseInsensitive) {
            var html = String(decoding: data, as: UTF8.self)
            let tag = "<script src=\"/\(file)\"></script>"
            if let head = html.range(of: #"<head[^>]*>"#, options: [.regularExpression, .caseInsensitive]) { html.insert(contentsOf: tag, at: head.upperBound) }
            else if let type = html.range(of: #"<!doctype[^>]*>"#, options: [.regularExpression, .caseInsensitive]) { html.insert(contentsOf: tag, at: type.upperBound) }
            else { html = tag + html }
            files[name] = Data(html.utf8)
        }
        return path.isEmpty ? nil : path
    }

    /// Talks to the app, which draws the panel, as if to a program beside the browser.
    static func shim(_ path: String, sidebar: Bool) -> String {
        """
        (() => {
          const ns = globalThis.browser ?? globalThis.chrome;
          if (!ns?.runtime || ns.\(sidebar ? "sidebarAction" : "sidePanel")) return;
          const tell = async (m) => { await ns.runtime.sendNativeMessage("blood", m); };
          let options = { enabled: true, path: \(literal(path)) }, behavior = { openPanelOnActionClick: false };
          const event = () => ({ addListener() {}, removeListener() {}, hasListener: () => false });
          const with_ = (f, done) => { if (typeof done !== "function") return f; f.then(done, () => done()); };
          const panel = {
            open: (o, done) => with_(tell({ panel: "open", path: options.path }), done),
            close: (o, done) => with_(tell({ panel: "close" }), done),
            toggle: () => tell({ panel: "toggle", path: options.path }),
            isOpen: async () => false,
            getOptions: async () => ({ ...options }),
            setOptions: (o, done) => { if (o?.tabId === undefined) options = { ...options, ...o }; return with_(tell({ panel: "path", path: o?.path ?? options.path }), done); },
            getPanelBehavior: async () => ({ ...behavior }),
            setPanelBehavior: (b, done) => { behavior = { ...behavior, ...b }; return with_(tell({ panel: "click", on: behavior.openPanelOnActionClick === true }), done); },
            getPanel: async () => ns.runtime.getURL(options.path),
            setPanel: (o) => panel.setOptions({ path: o?.panel }), getTitle: async () => "", setTitle: async () => {}, setIcon: async () => {},
            onOpened: event(), onClosed: event(),
          };
          for (const n of new Set([globalThis.browser, globalThis.chrome])) if (n) { try { n.\(sidebar ? "sidebarAction" : "sidePanel") = panel; } catch {} }
        })();

        """
    }
}
