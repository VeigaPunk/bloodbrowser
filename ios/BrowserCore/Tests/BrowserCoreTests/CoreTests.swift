import XCTest
@testable import BrowserCore

final class CoreTests: XCTestCase {
    private let nothing: Sources.Get = { throw Trouble("no network: \($0.absoluteString)") }
    private let duck = Address.engines[1]

    func testAddresses() {
        for (typed, to) in [
            ("example.com", "https://example.com"), ("  https://a.b/c?d#e ", "https://a.b/c?d#e"), ("localhost:8000/x", "http://localhost:8000/x"),
            ("192.168.0.1", "http://192.168.0.1"), ("what is dns?", "https://duckduckgo.com/?q=what%20is%20dns%3F"), ("cats&dogs", "https://duckduckgo.com/?q=cats%26dogs"),
            ("3.14", "https://duckduckgo.com/?q=3.14"), ("about:blank", "about:blank"), ("javascript:alert(1)", "https://duckduckgo.com/?q=javascript%3Aalert%281%29"),
        ] { XCTAssertEqual(Address.url(typed, engine: duck)?.absoluteString, to, typed) }
        XCTAssertNil(Address.url("  ", engine: duck))
    }

    func testPatterns() {
        for (pattern, url, yes) in [
            ("*://*/*", "https://a.b/", true), ("*://*/*", "ftp://a.b/", false), ("https://*.example.com/*", "https://example.com/x", true),
            ("https://*.example.com/*", "https://www.example.com:8080/x", true), ("https://*.example.com/*", "https://notexample.com/", false),
            ("https://example.com/a*b", "https://example.com/a?1#b", false), ("https://example.com/a*b", "https://example.com/axxb#c", true),
            ("http://localhost:8000/*", "http://localhost:8000/p", true), ("http://localhost:8000/*", "http://localhost:9000/p", false),
            ("<all_urls>", "http://x/", true), ("https://example.com/*", "https://evil.test/https://example.com/", false),
        ] { XCTAssertEqual(Match.any([pattern], url), yes, "\(pattern) \(url)") }
        for bad in ["example.com", "https://ex*mple.com/*", "gopher://a/*", "https:///x"] { XCTAssertNil(Match.regex(bad), bad) }
        XCTAssertEqual(Match.sites(["https://*.a.com/*", "http://a.com/x", "*://b.org/*"]), ["a.com", "b.org"])
    }

    func testWhereExtensionsComeFrom() async {
        func first(_ address: String) async -> String {
            do { _ = try await Sources.fetch(address, get: nothing); return "" } catch { return error.localizedDescription }
        }
        for (address, asks) in [
            ("https://chromewebstore.google.com/detail/ublock/cjpalhdlnbpafiamejdnhcphjbkeiagm?hl=en", "clients2.google.com/service/update2/crx"),
            ("https://addons.mozilla.org/en-US/firefox/addon/darkreader/", "https://addons.mozilla.org/firefox/downloads/latest/darkreader/latest.xpi"),
            ("https://greasyfork.org/en/scripts/1234-some-name", "https://update.greasyfork.org/scripts/1234/script.user.js"),
            ("https://github.com/a/b/blob/main/x.user.js", "https://raw.githubusercontent.com/a/b/main/x.user.js"),
            ("https://github.com/a/b/tree/dev/sub/dir", "https://github.com/a/b/archive/dev.zip"),
            ("a/b", "https://github.com/a/b/archive/HEAD.zip"), ("example.com/x.zip", "https://example.com/x.zip"),
        ] {
            let said = await first(address)
            XCTAssertTrue(said.contains(asks), "\(address): \(said)")
        }
        XCTAssertTrue(Sources.canInstall("https://x.test/a.user.js?v=1"))
        XCTAssertFalse(Sources.canInstall("https://x.test/a.js"))
        XCTAssertTrue(Sources.isGitHub("https://github.com/a/b"))
        XCTAssertFalse(Sources.isGitHub("https://github.com/a/b/issues/3"))
    }

    func testReleasesBeforeSource() async throws {
        let zip = try sample()
        var asked: [String] = []
        let p = try await Sources.fetch("a/b") { url in
            asked.append(url.absoluteString)
            if url.host == "api.github.com" {
                return Data(#"{"assets":[{"browser_download_url":"https://x/f-firefox.zip"},{"browser_download_url":"https://x/f-source.zip"},{"browser_download_url":"https://x/f-chrome.zip"},{"browser_download_url":"https://x/f.apk"}]}"#.utf8)
            }
            return url.lastPathComponent == "f-chrome.zip" ? Data("not one".utf8) : zip
        }
        XCTAssertEqual(asked, ["https://api.github.com/repos/a/b/releases/latest", "https://x/f-chrome.zip", "https://x/f-firefox.zip"])
        XCTAssertEqual(p.source, "https://github.com/a/b")
    }

    private func sample() throws -> Data {
        try Data(contentsOf: XCTUnwrap(Bundle.module.url(forResource: "Fixtures/sample", withExtension: "zip")))
    }

    func testAnExtensionFromASourceArchive() async throws {
        let p = try await Package.open(try sample(), source: "https://github.com/a/b", get: nothing)
        XCTAssertEqual([p.name, p.version, p.details, p.panel], ["Hello", "1.2", "Says hello", "panel.html"])
        XCTAssertEqual(p.id.count, 32)
        XCTAssertNil(p.files["README.md"])
        XCTAssertNil(p.files["manifest.chrome.json"])
        XCTAssertEqual(p.files["stored.bin"], Data(0...255))
        XCTAssertEqual(p.files["noise.txt"]?.count, 60000)
        XCTAssertEqual(Set(p.files["noise.txt"]!), Set("abcdefgh \n".utf8))
        // The panel's functions are there before the extension's own code runs.
        let m = try XCTUnwrap(Package.json(p.files["manifest.json"]!))
        XCTAssertEqual(m["permissions"] as? [String], ["storage", "nativeMessaging"])
        XCTAssertNil((m["background"] as? [String: Any])?["service_worker"])
        XCTAssertEqual((m["background"] as? [String: Any])?["scripts"] as? [String], ["blood-panel.js", "blood-worker.js", "bg.js"])
        XCTAssertEqual(Panel.imported("sw/main.js", [
            "sw/main.js": Data("importScripts('a.js', \"/lib/b.js\");\nimportScripts('../c.js')".utf8), "sw/a.js": Data(), "lib/b.js": Data(), "c.js": Data("importScripts('/sw/a.js')".utf8),
        ]), ["sw/a.js", "lib/b.js", "c.js", "sw/main.js"])
        XCTAssertTrue(String(decoding: p.files["panel.html"]!, as: UTF8.self).contains(#"<head lang="en"><script src="/blood-panel.js"></script><title>"#))
        XCTAssertEqual(Words.missing(["permissions": ["storage", "bookmarks", "https://a/*"]]), ["bookmarks"])
    }

    func testDamagedAndForeignFiles() async throws {
        let whole = try sample()
        for cut in stride(from: 0, to: whole.count, by: 997) {
            do { _ = try await Package.open(whole.prefix(cut), source: "x", get: nothing); XCTFail("took \(cut) bytes") } catch {}
        }
        // A changed byte may go unnoticed, but must never crash.
        for at in stride(from: 0, to: whole.count, by: 61) {
            var d = [UInt8](whole)
            d[at] ^= 0xa5
            _ = try? await Package.open(Data(d), source: "x", get: nothing)
        }
        do { _ = try await Package.open(Data("<html>".utf8), source: "https://x/y.js", get: nothing); XCTFail() }
        catch { XCTAssertEqual(error.localizedDescription, "That's neither an extension (.zip, .crx, .xpi) nor a script (.js)") }
    }

    func testAScriptWithAHeader() async throws {
        let text = """
        // ==UserScript==
        // @name         Gold
        // @namespace    me
        // @version      2.1
        // @match        https://*.example.com/*
        // @include      /^https?://b\\.test/.*/
        // @exclude      https://example.com/private*
        // @grant        GM_setValue
        // @grant        GM_xmlhttpRequest
        // @grant        GM_cookie
        // @connect      api.test
        // @require      lib/a.js
        // @resource     css  https://x.test/style.css?v=2
        // @run-at       document-start
        // ==/UserScript==
        GM_setValue("a", 1);
        """
        let p = try await Package.open(Data(text.utf8), source: "https://s.test/x/gold.user.js") { Data("/* \($0.absoluteString) */".utf8) }
        let s = try XCTUnwrap(p.script)
        XCTAssertEqual([p.name, p.version, s.at], ["Gold", "2.1", "document_start"])
        XCTAssertEqual(s.missing, ["GM_cookie"])
        XCTAssertEqual(String(decoding: p.files["require1.js"]!, as: UTF8.self), "/* https://s.test/x/lib/a.js */")
        XCTAssertEqual(s.resources["css"], "resource2.css")
        for (url, yes) in [("https://www.example.com/", true), ("https://example.com/private/x", false), ("http://b.test/y", true), ("https://c.test/", false)] {
            XCTAssertEqual(s.runs(on: url), yes, url)
        }
        XCTAssertTrue(s.mayAsk("v1.api.test", from: "example.com"))
        XCTAssertTrue(s.mayAsk("example.com", from: "example.com"))
        XCTAssertFalse(s.mayAsk("other.test", from: "example.com"))
        let source = s.source(files: { p.files[$0] }, gm: "GM", host: "HOST")
        XCTAssertTrue(source.contains("const chrome = (HOST)();"))
        XCTAssertEqual(literal(["k": "</script>\u{2028}"]), "{\"k\":\"</script>\\u2028\"}")
        XCTAssertTrue(source.range(of: "lib/a.js")!.lowerBound < source.range(of: "GM_setValue(\"a\", 1)")!.lowerBound)
    }

    func testPlainJavaScriptRunsEverywhereInThePage() async throws {
        let p = try await Package.open(Data("document.title = 'x'".utf8), source: "My script.js", get: nothing)
        let s = try XCTUnwrap(p.script)
        XCTAssertEqual(p.name, "My script")
        XCTAssertTrue(s.page)
        XCTAssertFalse(s.frames)
        XCTAssertEqual(s.sites, ["all sites"])
        XCTAssertTrue(s.runs(on: "http://localhost/"))
    }

    func testGrantsInWords() {
        XCTAssertEqual(Words.grants(permissions: ["storage", "tabs", "activeTab"], hosts: ["<all_urls>"]),
                       ["Read and change your data on all websites", "See the addresses and titles of your tabs"])
        XCTAssertEqual(Words.grants(permissions: ["activeTab"], hosts: ["https://*.a.com/*"]), ["Read and change your data on a.com", "Read the page you're on when you use it"])
    }
}
