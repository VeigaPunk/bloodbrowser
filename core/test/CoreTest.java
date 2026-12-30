import app.bloodbrowser.core.Browser;
import app.bloodbrowser.core.Extension;
import app.bloodbrowser.core.ExtensionPage;
import app.bloodbrowser.core.Extensions;
import app.bloodbrowser.core.Installer;
import app.bloodbrowser.core.Session;
import app.bloodbrowser.core.Tab;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Runs the browser core against a real engine and real extensions:
 * java CoreTest RUN_DIR PROGRAM EXTENSIONS_DIR [name of one test]
 */
public final class CoreTest implements Browser.Listener {
    static int failures;
    static String only;
    static Path extensions;
    static final int PORT = Integer.getInteger("port", 8391);
    static final String SITE = "http://127.0.0.1:" + PORT;

    volatile ExtensionPage page;
    final List<String> notes = new ArrayList<>();
    final List<String> asked = new ArrayList<>();
    volatile File download;
    volatile String copied;
    Browser browser;

    public void tabsChanged() {}
    public void tabChanged(Tab tab) {}
    public void pageShown(ExtensionPage p) { page = p; }
    public void extensionsChanged() {}
    public void actionChanged(Extension e) {}
    public void ask(Extension e, List<String> wants, Consumer<Boolean> answer) { asked.addAll(wants); answer.accept(true); }
    public void notify(Extension e, String id, String title, String text) { notes.add(title + ": " + text); }
    public void dialog(Session p, String type, String message, String text, BiConsumer<Boolean, String> answer) { notes.add(type + ": " + message); answer.accept(true, "typed"); }
    public void chooseFiles(Session p, boolean several, Consumer<List<String>> answer) { answer.accept(List.of(extensions.resolve("searchxxt/README.md").toString())); }
    public void downloaded(String name, File file) { download = file; }
    public void copy(String text) { copied = text; }
    public void restarted() { notes.add("restarted"); }

    interface Test { void run(CoreTest t) throws Exception; }

    static void check(boolean ok, String what) {
        System.out.println((ok ? "  ok    " : "  FAIL  ") + what);
        if (!ok) failures++;
    }

    static <T> T get(CompletableFuture<T> f) throws Exception {
        return f.get(20, TimeUnit.SECONDS);
    }

    static <T> T until(String what, Supplier<T> s) throws Exception {
        T v = null;
        for (long end = System.nanoTime() + 10_000_000_000L; System.nanoTime() < end; Thread.sleep(20)) {
            v = s.get();
            if (v != null && !Boolean.FALSE.equals(v)) return v;
        }
        check(false, "waited for " + what);
        return v;
    }

    /** Runs a script in the page's own world and gives its value as text. */
    static String js(Session s, String code) throws Exception {
        java.lang.reflect.Method top = Session.class.getDeclaredMethod("top"), evaluate = Session.class.getDeclaredMethod("evaluate", int.class, String.class);
        top.setAccessible(true);
        evaluate.setAccessible(true);
        Object f = top.invoke(s);
        if (f == null) return "";
        java.lang.reflect.Field main = f.getClass().getDeclaredField("main");
        main.setAccessible(true);
        if (main.getInt(f) == 0) return "";
        return String.valueOf(get((CompletableFuture<?>) evaluate.invoke(s, main.getInt(f), code)));
    }

    static void untilJs(Session s, String code, String what) throws Exception {
        until(what, () -> { try { return js(s, "!!(" + code + ")").equals("true"); } catch (Exception e) { return false; } });
    }

    Tab open(String url) throws Exception {
        Tab t = get(browser.open(url, true));
        until("loading " + url, () -> !t.loading() && !t.title().equals(t.url()) && t.url().startsWith(url.replaceFirst("#.*", "")));
        return t;
    }

    static byte[] zip(Path dir) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        dir = dir.toRealPath();
        Path root = dir;
        try (ZipOutputStream z = new ZipOutputStream(b); Stream<Path> all = Files.walk(dir)) {
            for (Path p : (Iterable<Path>) all.filter(Files::isRegularFile).filter(p -> !p.toString().contains("/.git/"))::iterator) {
                z.putNextEntry(new ZipEntry("repo-main/" + root.relativize(p)));
                z.write(Files.readAllBytes(p));
            }
        }
        return b.toByteArray();
    }

    Extension install(byte[] bytes, String name) throws Exception {
        Installer.Candidate c = get(browser.extensions.open(bytes, name));
        System.out.println("        " + c.extension.name() + " " + c.extension.version() + " may " + c.extension.grantsInWords() + ", lacks " + c.extension.missing());
        return get(browser.extensions.install(c));
    }

    void tap(Session s, String selector) throws Exception {
        JSONObject r = new JSONObject(js(s, "(()=>{const e=document.querySelector(" + JSONObject.quote(selector) + ");e.scrollIntoView({block:'center'});const r=e.getBoundingClientRect();return JSON.stringify({x:r.x+r.width/2,y:r.y+r.height/2})})()"));
        s.touch("touchStart", r.getDouble("x"), r.getDouble("y"), 0);
        s.touch("touchEnd");
        Thread.sleep(150);
    }

    static final Map<String, Test> TESTS = new java.util.LinkedHashMap<>();
    static {
        TESTS.put("browsing", CoreTest::browsing);
        TESTS.put("searchxxt", CoreTest::searchxxt);
        TESTS.put("rosebuttonxxt", CoreTest::rosebutton);
        TESTS.put("api", CoreTest::api);
        TESTS.put("downloads", CoreTest::downloads);
        TESTS.put("scripts", CoreTest::scripts);
        TESTS.put("amazing-amazon", CoreTest::amazon);
        TESTS.put("youtube-script", CoreTest::youtube);
        TESTS.put("restart", CoreTest::restart);
    }

    static void browsing(CoreTest t) throws Exception {
        Tab a = t.open(SITE + "/page");
        check(a.title().equals("Fixture"), "a page has its title: " + a.title());
        check(js(a, "Intl.DateTimeFormat().resolvedOptions().timeZone+new Date(0).getHours()").equals("America/Sao_Paulo21"), "the time is local: " + js(a, "String(new Date(0))"));
        String scheme = "String(matchMedia('(prefers-color-scheme: dark)').matches)";
        check(js(a, scheme).equals("false"), "pages are light unless told");
        t.browser.setDark(true);
        untilJs(a, scheme + "==='true'", "pages are told to prefer dark");
        t.browser.setDark(false);
        untilJs(a, scheme + "==='false'", "and light again");
        byte[][] last = new byte[1][];
        int[] count = new int[1];
        JSONObject[] field = new JSONObject[1], list = new JSONObject[1];
        a.show(new Session.Screen() {
            public void picture(byte[] jpeg) { last[0] = jpeg; count[0]++; }
            public void field(JSONObject f) { field[0] = f; }
            public void choose(JSONObject l) { list[0] = l; }
        });
        until("a picture", () -> last[0] != null);
        check(last[0] != null && (last[0][0] & 255) == 0xff && (last[0][1] & 255) == 0xd8, "it is a JPEG");
        t.tap(a, "#name");
        until("a field", () -> field[0] != null);
        a.type("caf\u00e9 ");
        a.key("a", "KeyA", 65, "a", 0);
        untilJs(a, "document.querySelector('#name').value==='caf\u00e9 a'", "typed text");
        a.key("Backspace", "Backspace", 8, null, 0);
        untilJs(a, "document.querySelector('#name').value==='caf\u00e9 '", "a deleted letter");
        t.tap(a, "#pick");
        until("a list", () -> list[0] != null);
        check(list[0] != null && list[0].getJSONArray("options").length() == 3, "a select tells its options");
        a.chosen(list[0], 2);
        untilJs(a, "document.querySelector('#pick').value==='c' && window.picked==='c'", "the choice");
        t.tap(a, "#file");
        untilJs(a, "document.querySelector('#file').files[0]?.name==='README.md'", "a chosen file");
        check(js(a, "confirm('sure?')").equals("true") && t.notes.contains("confirm: sure?"), "a dialog is asked and answered");
        js(a, "scrollTo(0,0)");
        a.touch("touchStart", 200, 600, 0);
        for (int y = 590; y > 200; y -= 30) a.touch("touchMove", 200, y, 0);
        a.touch("touchEnd");
        untilJs(a, "scrollY>250", "a page scrolled by a finger");
        a.wheel(200, 300, 0, 200);
        untilJs(a, "scrollY>400", "a page scrolled on");
        js(a, "scrollTo(0,0)");
        JSONObject p = new JSONObject(js(a, "(()=>{const r=document.querySelector('#link').getBoundingClientRect();return JSON.stringify({x:r.x+5,y:r.y+5})})()"));
        JSONObject at = get(a.at(p.getDouble("x"), p.getDouble("y")));
        check(at.optString("link").endsWith("/second"), "a long press finds a link: " + at);
        p = new JSONObject(js(a, "(()=>{const r=document.querySelector('p').getBoundingClientRect();return JSON.stringify({x:r.x+5,y:r.y+5})})()"));
        JSONObject word = get(a.selectWord(p.getDouble("x"), p.getDouble("y")));
        check(word.optString("text").equals("lorem"), "a word is selected: " + word);
        JSONObject found = get(a.find("dolor", false));
        check(found.optBoolean("found") && found.optInt("count") == 60, "text is found: " + found);
        t.tap(a, "#link");
        until("the second page", () -> a.url().endsWith("/second") && !a.loading());
        until("back", a::canGoBack);
        a.go(-1);
        until("the first page", () -> a.url().endsWith("/page") && a.canGoForward());
        int before = t.browser.tabs().size();
        t.tap(a, "#blank");
        until("a new tab", () -> t.browser.tabs().size() == before + 1);
        Tab b = get(t.browser.active());
        until("its page", () -> b.url().endsWith("/second"));
        check(b != a, "a link for a new window opens a tab in front");
        b.close();
        until("the opener", () -> { try { return get(t.browser.active()) == a; } catch (Exception e) { return false; } });
        t.tap(a, "#save");
        until("a download", () -> t.download != null);
        check(t.download != null && Files.readString(t.download.toPath()).equals("saved"), "a file is downloaded");
        check(get(a.screenshot(true)).length > 1000 && new String(get(a.pdf()), 0, 4, StandardCharsets.ISO_8859_1).equals("%PDF"), "a page is kept as PNG and as PDF");
        a.resize(412, 780, 2.5);
        untilJs(a, "Math.abs(devicePixelRatio-2.5)<0.01", "the view's own scale");
        a.setDesktop(true);
        untilJs(a, "innerWidth>900", "a desktop page is laid out wide");
        a.setDesktop(false);
        untilJs(a, "Math.abs(devicePixelRatio-2.5)<0.01 && innerWidth>=400 && innerWidth<=420", "turning desktop off gives back the view's size and scale");
        String marked = get(a.read("markdown"));
        check(marked.contains("# ") && marked.contains("](http"), "a page is read as Markdown: " + marked.lines().findFirst().orElse(""));
        Tab bad = get(t.browser.open("http://nothing.invalid/", true));
        until("an error", () -> bad.error() != null);
        System.out.println("        " + bad.error());
        bad.close();
        // Long-pressing a field focuses it and selects what can be replaced or pasted over.
        JSONObject np = new JSONObject(js(a, "(()=>{const el=document.querySelector('#name');el.value='hello world';getSelection().selectAllChildren(document.querySelector('p'));el.scrollIntoView({block:'center'});const r=el.getBoundingClientRect();return JSON.stringify({x:r.x+r.width/2,y:r.y+r.height/2})})()"));
        JSONObject fsel = get(a.selectField(np.getDouble("x"), np.getDouble("y")));
        check(fsel.optBoolean("field") && fsel.optString("text").equals("hello world"), "a long press selects the text of the field pressed: " + fsel);
        a.type("pasted");
        untilJs(a, "document.querySelector('#name').value==='pasted'", "pasting into a field replaces its selection");
        JSONObject ep = new JSONObject(js(a, "(()=>{const el=document.querySelector('#name');el.value='';const r=el.getBoundingClientRect();return JSON.stringify({x:r.x+r.width/2,y:r.y+r.height/2})})()"));
        JSONObject esel = get(a.selectField(ep.getDouble("x"), ep.getDouble("y")));
        check(esel.optBoolean("field") && esel.optString("text").isEmpty(), "an empty field still offers the field menu: " + esel);
        a.type("from clipboard");
        untilJs(a, "document.querySelector('#name').value==='from clipboard'", "an empty field can be pasted into");
        JSONObject pp = new JSONObject(js(a, "(()=>{const p=document.createElement('input');p.type='password';p.id='pw';p.value='secret';document.querySelector('#name').after(p);const r=p.getBoundingClientRect();return JSON.stringify({x:r.x+r.width/2,y:r.y+r.height/2})})()"));
        JSONObject psel = get(a.selectField(pp.getDouble("x"), pp.getDouble("y")));
        check(psel.optBoolean("field") && psel.optString("text").isEmpty(), "a password field offers pasting without showing its text: " + psel);
        // Sites whose tabs are closed keep localStorage and cookies unless their origins are also cleared.
        String other = SITE.replace("127.0.0.1", "localhost");
        Tab closed = t.open(other + "/second");
        js(closed, "(()=>{localStorage.setItem('token','stays');document.cookie='lc=1';return true})()");
        js(a, "(()=>{localStorage.setItem('openToken','open');document.cookie='oc=1';return true})()");
        closed.close();
        until("the closed tab to go", () -> !t.browser.tabs().contains(closed));
        get(t.browser.clearData(List.of(other + "/second", "https://" + "a".repeat(32) + ".blood.invalid/")));
        Tab back = t.open(other + "/second");
        check(js(back, "String(localStorage.getItem('token'))").equals("null") && !js(back, "document.cookie").contains("lc=1"),
                "site data of a closed tab is cleared: " + js(back, "localStorage.length + '/' + document.cookie"));
        back.close();
        a.navigate(SITE + "/second");
        until("the open origin reloaded", () -> a.url().endsWith("/second") && !a.loading());
        check(js(a, "String(localStorage.getItem('openToken'))").equals("null") && !js(a, "document.cookie").contains("oc=1"),
                "site data of an open tab's origin is cleared");
        get(t.browser.clearData());
        System.out.println("        " + count[0] + " pictures");
    }

    static void searchxxt(CoreTest t) throws Exception {
        Extension e = t.install(zip(extensions.resolve("searchxxt")), "searchxxt.zip");
        Tab a = t.open(SITE + "/page");
        t.browser.extensions.click(e);
        until("the panel", () -> t.page != null && t.page.kind.equals("panel"));
        ExtensionPage p = t.page;
        untilJs(p, "document.readyState==='complete' && document.body.innerText.length>20", "the panel's text");
        System.out.println("        " + js(p, "document.body.innerText").replace("\n", " | "));
        check(js(p, "typeof chrome.storage.local.get + chrome.runtime.id").equals("function" + e.id), "the panel has the API");
        Files.write(Path.of("/tmp/out/searchxxt-panel.png"), get(p.screenshot(false)));
        js(a, "getSelection().selectAllChildren(document.querySelector('p'))");
        until("its menu item", () -> { try { return !get(t.browser.extensions.menu(new JSONObject().put("text", "lorem"))).isEmpty(); } catch (Exception x) { return false; } });
        System.out.println("        " + get(t.browser.extensions.menu(new JSONObject().put("text", "lorem ipsum"))));
        p.close();
        until("the panel gone", () -> t.page == null);
        t.browser.extensions.openOptions(e);
        Tab o = until("the options", () -> { try { Tab x = get(t.browser.active()); return x.url().contains("options.html") && !x.loading() ? x : null; } catch (Exception x) { return null; } });
        untilJs(o, "document.querySelectorAll('input').length>0", "the options' fields");
        Files.write(Path.of("/tmp/out/searchxxt-options.png"), get(o.screenshot(false)));
        o.close();
    }

    static void rosebutton(CoreTest t) throws Exception {
        Extension e = t.install(zip(extensions.resolve("rosebuttonxxt")), "rosebuttonxxt.zip");
        Tab a = t.open(SITE + "/page");
        t.browser.extensions.click(e);
        until("the panel", () -> t.page != null && t.page.kind.equals("panel"));
        ExtensionPage p = t.page;
        until("its badge", () -> e.badge(a.id).equals("ON"));
        JSONObject h = new JSONObject(js(a, "(()=>{const r=document.querySelector('h1').getBoundingClientRect();return JSON.stringify({x:r.x+20,y:r.y+r.height/2})})()"));
        check(get(a.selectWord(h.getDouble("x"), h.getDouble("y"))).optString("text").equals("Hello"), "a heading is selected");
        a.touch("touchStart", h.getDouble("x"), h.getDouble("y"), 0);
        a.touch("touchEnd");
        untilJs(p, "/font/i.test(document.body.innerText) && /px/.test(document.body.innerText)", "a font report");
        System.out.println("        " + js(p, "document.body.innerText.slice(0,400)").replace("\n", " | "));
        a.clearSelection();
        t.tap(a, "#swatch");
        untilJs(p, "/#336699/i.test(document.body.innerText)", "the pixel's color");
        Files.write(Path.of("/tmp/out/rosebutton-panel.png"), get(p.screenshot(false)));
        t.browser.extensions.click(e);
        until("it is off", () -> e.badge(a.id).isEmpty());
        p.close();
    }

    static void api(CoreTest t) throws Exception {
        Path dir = Files.createTempDirectory("api");
        Files.writeString(dir.resolve("manifest.json"), """
                { // with a comment
                  "manifest_version": 3, "name": "__MSG_name__", "version": "1", "default_locale": "en",
                  "permissions": ["storage", "tabs", "scripting", "alarms", "notifications", "cookies", "webNavigation", "activeTab", "contextMenus", "offscreen", "webRequest", "idle"],
                  "host_permissions": ["http://127.0.0.1/*"], "optional_host_permissions": ["https://example.org/*"], "optional_permissions": ["clipboardRead"],
                  "background": {"service_worker": "sw.js"}, "action": {"default_popup": "popup.html"},
                  "content_scripts": [{"matches": ["http://127.0.0.1/*"], "js": ["content.js"], "css": ["content.css"], "all_frames": true, "run_at": "document_start"},
                    {"matches": ["http://127.0.0.1/*"], "js": ["main.js"], "world": "MAIN"}],
                  "web_accessible_resources": [{"resources": ["open.txt"], "matches": ["http://127.0.0.1/*"]}]
                }""");
        Files.createDirectories(dir.resolve("_locales/en"));
        Files.writeString(dir.resolve("_locales/en/messages.json"), "{\"name\":{\"message\":\"API test\"},\"hi\":{\"message\":\"Hi $WHO$\",\"placeholders\":{\"who\":{\"content\":\"$1\"}}}}");
        Files.writeString(dir.resolve("lib.js"), "self.lib = 7;");
        Files.writeString(dir.resolve("open.txt"), "open");
        Files.writeString(dir.resolve("closed.txt"), "closed");
        Files.writeString(dir.resolve("content.css"), "h1 { letter-spacing: 3px }");
        Files.writeString(dir.resolve("main.js"), "window.fromMain = typeof globalThis.chrome?.runtime?.id;");
        Files.writeString(dir.resolve("sw.js"), """
                importScripts("lib.js");
                const log = [];
                chrome.webRequest.onBeforeRequest.addListener(() => {}, { urls: ["<all_urls>"] });
                chrome.runtime.onInstalled.addListener((d) => log.push("installed " + d.reason));
                chrome.alarms.onAlarm.addListener((a) => log.push("alarm " + a.name));
                chrome.tabs.onUpdated.addListener((id, c) => { if (c.status) log.push("tab " + c.status); });
                chrome.webNavigation.onCompleted.addListener((d) => log.push("nav " + d.frameId));
                chrome.storage.onChanged.addListener((c, area) => log.push("changed " + area + " " + Object.keys(c)));
                chrome.runtime.onConnect.addListener((p) => p.onMessage.addListener((m) => p.postMessage({ echo: m, from: p.sender.tab?.id !== undefined })));
                chrome.runtime.onMessage.addListener((m, sender, answer) => {
                  if (m.do === "log") { answer(log); return; }
                  if (m.do === "lib") { setTimeout(() => answer(self.lib + (sender.tab ? " tab" : " page")), 10); return true; }
                  if (m.do === "fail") return Promise.reject(new Error("no luck"));
                });
                """);
        Files.writeString(dir.resolve("content.js"), """
                document.documentElement?.setAttribute("data-seen", chrome.runtime.id.length + " " + (typeof chrome.tabs) + " " + chrome.i18n.getMessage("hi", "you"));
                chrome.runtime.onMessage.addListener((m, s, answer) => { if (m === "top?") answer(top === window); });
                chrome.runtime.sendMessage({ do: "lib" }).then((r) => document.documentElement.setAttribute("data-lib", r));
                const p = chrome.runtime.connect({ name: "x" });
                p.onMessage.addListener((m) => document.documentElement.setAttribute("data-port", JSON.stringify(m)));
                p.postMessage([1]);
                fetch(chrome.runtime.getURL("open.txt")).then((r) => r.text()).then((x) => document.documentElement.setAttribute("data-open", x));
                fetch(chrome.runtime.getURL("closed.txt")).then((r) => r.text()).catch(() => "refused").then((x) => document.documentElement.setAttribute("data-closed", x));
                """);
        Files.writeString(dir.resolve("popup.html"), "<!doctype html><title>Popup</title><body>popup<script src=popup.js></script>");
        Files.writeString(dir.resolve("popup.js"), "window.ready = 1;");
        Files.writeString(dir.resolve("off.html"), "<!doctype html><title>Off</title>");
        Extension e = t.install(zip(dir), "api.zip");
        check(e.name().equals("API test"), "the name is in the reader's language");
        Tab a = t.open(SITE + "/frames");
        untilJs(a, "document.documentElement.dataset.port", "a port's answer");
        check(js(a, "document.documentElement.dataset.seen").equals("32 undefined Hi you"), "a content script has its part of the API: " + js(a, "document.documentElement.dataset.seen"));
        check(js(a, "document.documentElement.dataset.lib").equals("7 tab"), "a message is answered later, from importScripts: " + js(a, "document.documentElement.dataset.lib"));
        check(js(a, "document.documentElement.dataset.port").equals("{\"echo\":[1],\"from\":true}"), "a port carries messages both ways");
        untilJs(a, "document.documentElement.dataset.closed", "both files");
        check(js(a, "document.documentElement.dataset.open + document.documentElement.dataset.closed").equals("openrefused"), "pages get only the files meant for them: " + js(a, "document.documentElement.dataset.open + document.documentElement.dataset.closed"));
        check(js(a, "getComputedStyle(document.querySelector('h1')).letterSpacing").equals("3px"), "its style sheet applies");
        check(js(a, "fromMain + typeof __blood + typeof __bloodIn").equals("undefinedundefinedundefined"), "the page's own world sees nothing of it");
        t.browser.extensions.click(e);
        until("the popup", () -> t.page != null && t.page.isPopup());
        ExtensionPage p = t.page;
        untilJs(p, "window.ready", "the popup's script");
        check(js(p, "(async()=>JSON.stringify(await chrome.runtime.sendMessage({do:'log'})))()").contains("installed install"), "onInstalled reaches a listener: " + js(p, "(async()=>JSON.stringify(await chrome.runtime.sendMessage({do:'log'})))()"));
        check(js(p, "chrome.runtime.sendMessage({do:'fail'}).catch(e=>e.message)").equals("no luck"), "a failed answer fails");
        check(js(p, "chrome.runtime.sendMessage({do:'nothing'}).then(x=>String(x))").equals("undefined"), "no answer is undefined");
        check(js(p, "(async()=>{await chrome.storage.local.set({a:[1,{b:null}],c:'\u2028'});return JSON.stringify([await chrome.storage.local.get({a:0,z:5}),await chrome.storage.local.get('nope'),await chrome.storage.local.getKeys()])})()").contains("[{\"a\":[1,{\"b\":null}],\"z\":5},{},"), "storage keeps values and fills in defaults: "
                + js(p, "(async()=>JSON.stringify([await chrome.storage.local.get({a:0,z:5}),await chrome.storage.local.get('nope'),await chrome.storage.local.getKeys()]))()"));
        String tab = js(p, "(async()=>JSON.stringify((await chrome.tabs.query({active:true,currentWindow:true}))[0]))()");
        check(new JSONObject(tab).optString("url").endsWith("/frames"), "the active tab is found");
        int id = new JSONObject(tab).getInt("id");
        String frames = js(p, "(async()=>JSON.stringify(await chrome.scripting.executeScript({target:{tabId:" + id + ",allFrames:true},func:(x)=>document.title+x+typeof chrome.runtime,args:['!']})))()");
        check(frames.contains("Fixture frames!object") && frames.contains("Fixture!object"), "a function runs in every frame: " + frames);
        check(js(p, "(async()=>JSON.stringify((await chrome.scripting.executeScript({target:{tabId:" + id + "},world:'MAIN',func:()=>window.fromMain}))[0].result))()").equals("\"undefined\""), "and in the page's world");
        check(js(p, "chrome.tabs.sendMessage(" + id + ",'top?',{frameId:0})").equals("true"), "a frame is told apart");
        check(js(p, "chrome.tabs.get(9999).catch(e=>e.message)").equals("No tab with id: 9999."), "a missing tab is an error");
        check(js(p, "new Promise(r=>chrome.tabs.get(9999,()=>r(chrome.runtime.lastError?.message)))").equals("No tab with id: 9999."), "callbacks get lastError");
        js(p, "chrome.alarms.create('soon',{when:Date.now()+50})");
        untilJs(p, "0||(window.l??=0,chrome.runtime.sendMessage({do:'log'}).then(x=>window.l=x),String(window.l).includes('alarm soon'))", "an alarm");
        check(js(p, "chrome.permissions.request({origins:['https://example.org/*']})").equals("true") && t.asked.toString().contains("example.org"), "more permissions are asked for: " + t.asked);
        check(js(p, "chrome.permissions.request({permissions:['clipboardRead']})").equals("true")
                && t.asked.toString().contains("Read what you copy and paste") && !t.asked.toString().contains("clipboardRead")
                && js(p, "chrome.permissions.contains({permissions:['clipboardRead']})").equals("true")
                && Extension.grantInWords("unmappedPermission").equals("unmappedPermission"),
                "an optional permission is asked in words and granted by its name: " + t.asked);
        check(js(p, "chrome.permissions.request({permissions:['downloads']}).catch(e=>e.message)").contains("manifest"), "but only those in the manifest");
        check(js(p, "(async()=>{const r=await fetch('" + SITE + "/plain');return r.status+await r.text()+r.headers.get('x-test')})()").equals("200plainyes"), "a page of an extension reads a site it may");
        check(js(p, "(async()=>{const r=await fetch('" + SITE + "/stream'),d=r.body.getReader(),o=[];let t=0;for(;;){const x=await d.read();if(x.done)break;o.push(new TextDecoder().decode(x.value))}return o.length>1&&o.join('')})()").equals("012"), "piece by piece as it comes");
        check(js(p, "(async()=>{const c=new AbortController();const r=await fetch('" + SITE + "/endless',{signal:c.signal});setTimeout(()=>c.abort(),100);return r.text().catch(e=>e.name)})()").equals("AbortError"), "and can stop");
        check(js(p, "(async()=>{const r=await fetch('" + SITE + "/echo',{method:'POST',headers:{'x-a':'1'},body:'h\u00e9'});return r.text()})()").equals("POST 1 h\u00e9"), "and can send");
        js(p, "chrome.notifications.create('n',{type:'basic',iconUrl:'x',title:'T',message:'M'})");
        until("a notification", () -> t.notes.contains("T: M"));
        js(p, "chrome.cookies.set({url:'" + SITE + "/',name:'k',value:'v'})");
        check(js(p, "chrome.cookies.get({url:'" + SITE + "/',name:'k'}).then(c=>c?.value)").equals("v"), "cookies are set and read");
        check(js(p, "(async()=>{await chrome.scripting.registerContentScripts([{id:'r',matches:['http://127.0.0.1/*'],js:['main.js'],world:'MAIN'}]);return (await chrome.scripting.getRegisteredContentScripts()).length})()").equals("1"), "content scripts are registered");
        check(js(p, "chrome.idle.queryState(60).catch(e=>e.message)").contains("not supported"), "an API that isn't here says so and breaks nothing: " + js(p, "chrome.idle.queryState(60).catch(e=>e.message)"));
        check(js(p, "typeof chrome.bookmarks").equals("undefined"), "and is there only for those who asked");
        check(js(p, "(async()=>{await chrome.offscreen.createDocument({url:'off.html',reasons:[chrome.offscreen.Reason.DOM_PARSER],justification:'test'});const had=await chrome.offscreen.hasDocument();await chrome.offscreen.closeDocument();return had+' '+await chrome.offscreen.hasDocument()})()").equals("true false"), "an offscreen document opens and closes");
        check(js(p, "chrome.i18n.getMessage('hi',['me'])+chrome.runtime.getManifest().name").equals("Hi meAPI test"), "messages take their words");
        p.close();
        until("closed", () -> t.page == null);
        // A page can't open what isn't meant for it, nor speak for an extension.
        a.navigate(SITE + "/evil?" + e.id);
        untilJs(a, "window.done", "the hostile page");
        check(js(a, "done").equals("blocked"), "a page can't frame or read an extension's files: " + js(a, "done"));
        t.browser.extensions.enable(e, false);
        Thread.sleep(200);
        a.navigate(SITE + "/page");
        untilJs(a, "document.title==='Fixture'&&document.readyState==='complete'", "the page again");
        check(js(a, "String(document.documentElement.dataset.seen)").equals("undefined"), "off means off");
        Extension again = t.install(zip(dir), "api.zip");
        check(!again.enabled(), "updating an extension that is off keeps it off");
        a.navigate(SITE + "/page?after-update");
        untilJs(a, "document.title==='Fixture'&&location.search==='?after-update'&&document.readyState==='complete'", "the page after updating an extension that is off");
        Thread.sleep(300);
        check(js(a, "String(document.documentElement.dataset.seen)").equals("undefined") && js(a, "Object.prototype.hasOwnProperty.call(window,'fromMain')").equals("false"),
                "updating an extension that is off does not run its scripts");
        t.browser.extensions.remove(again);
        until("removed", () -> { try { return !get(t.browser.extensions.list()).contains(again); } catch (Exception x) { return false; } });
    }

    static void downloads(CoreTest t) throws Exception {
        check(Installer.canInstall("https://example.org/pack.zip?raw=1") && Installer.canInstall("https://example.org/tool.js#top")
                && !Installer.canInstall("https://example.org/page.html"), "zip and plain js links are installable files");
        Path dir = Files.createTempDirectory("downloads");
        Files.writeString(dir.resolve("manifest.json"), """
                {"manifest_version": 3, "name": "Download test", "version": "1",
                 "permissions": ["downloads", "cookies"], "host_permissions": ["http://127.0.0.1/*"],
                 "action": {"default_popup": "popup.html"}}""");
        Files.writeString(dir.resolve("popup.html"), "<!doctype html><title>Download</title>");
        Extension e = t.install(zip(dir), "downloads.zip");
        t.open(SITE + "/page");
        t.browser.extensions.click(e);
        ExtensionPage p = until("the popup", () -> t.page != null && t.page.isPopup() ? t.page : null);
        untilJs(p, "document.readyState==='complete'", "the popup's page");
        js(p, "chrome.cookies.set({url:'" + SITE + "/',name:'session',value:'s3cret'})");
        t.download = null;
        js(p, "chrome.downloads.download({url:'" + SITE + "/cookie-file',filename:'cookie.txt'})");
        until("an authenticated download", () -> t.download != null);
        check(Files.readString(t.download.toPath()).contains("session=s3cret"), "a download carries cookies for its address");
        t.download = null;
        js(p, "chrome.downloads.download({url:'" + SITE + "/cookie-redirect',filename:'redirect.txt'})");
        until("a redirected download", () -> t.download != null);
        check(!Files.readString(t.download.toPath()).contains("s3cret"), "cookies do not follow a redirect to another host");
        p.close();
        t.browser.extensions.remove(e);
    }

    static final java.util.concurrent.atomic.AtomicInteger busy = new java.util.concurrent.atomic.AtomicInteger();

    static void scripts(CoreTest t) throws Exception {
        Tab a = t.open(SITE + "/page");
        Installer.Candidate again = get(t.browser.extensions.fetch(SITE + "/busy.js"));
        check(busy.get() == 2, "a server that was busy for a moment is asked again: " + busy.get());
        t.browser.extensions.discard(again);
        Extension plain = t.install("document.title = 'Scripted ' + typeof unsafeWindow; window.mine = 1;".getBytes(StandardCharsets.UTF_8), "my script.js");
        check(plain.isScript() && plain.name().equals("my script"), "a plain .js file is a script named after its file");
        untilJs(a, "window.mine===1", "it runs at once on the open page");
        until("its title", () -> a.title().equals("Scripted object"));
        t.browser.extensions.setSites(plain, List.of("https://example.org/*"));
        Thread.sleep(200);
        a.navigate(SITE + "/page");
        until("the page", () -> a.title().equals("Fixture") && !a.loading());
        check(js(a, "typeof mine").equals("undefined"), "it keeps to the sites it was given");
        t.browser.extensions.setSites(plain, List.of("", "  "));
        until("the site override cleared", () -> plain.sites().equals(List.of("*://*/*")));
        Thread.sleep(200);
        a.navigate(SITE + "/page");
        untilJs(a, "window.mine===1", "an empty sites box runs the script on its own sites again");
        Extension gm = t.install(("""
                // ==UserScript==
                // @name        GM test
                // @namespace   t
                // @version     2.5
                // @match       http://127.0.0.1/*
                // @exclude     *second*
                // @grant       GM_setValue
                // @grant       GM_getValue
                // @grant       GM_addStyle
                // @grant       GM_xmlhttpRequest
                // @grant       GM_registerMenuCommand
                // @grant       GM_setClipboard
                // @grant       GM_notification
                // @grant       GM_getResourceText
                // @require     %1$s/require.js
                // @resource    words %1$s/plain
                // @connect     127.0.0.1
                // @run-at      document-start
                // ==/UserScript==
                const n = GM_getValue("runs", 0) + 1;
                GM_setValue("runs", n);
                GM_addStyle("h1 { color: rgb(1, 2, 3) }");
                const e = document.documentElement;
                e.setAttribute("data-gm", [n, GM_info.script.version, required, GM_getResourceText("words"), document.readyState].join());
                GM_xmlhttpRequest({ url: "%1$s/echo", method: "POST", headers: { "x-a": "9", Referer: "http://r.test/" }, data: "d", onload: (r) => e.setAttribute("data-xhr", r.status + r.responseText + r.finalUrl.slice(-5)) });
                GM_registerMenuCommand("Copy it", () => { GM_setClipboard("clip"); GM_notification("done", "GM"); });
                """.formatted(SITE)).getBytes(StandardCharsets.UTF_8), "gm.user.js");
        a.navigate(SITE + "/page?2");
        untilJs(a, "document.documentElement.dataset.xhr", "GM_xmlhttpRequest");
        String seen = js(a, "document.documentElement.dataset.gm");
        check(seen.matches("[12],2.5,41,plain,\\w+"), "stored values, @require, @resource and GM_info: " + seen);
        check(js(a, "document.documentElement.dataset.xhr").equals("200POST 9 d/echo"), "a request to another site: " + js(a, "document.documentElement.dataset.xhr"));
        check(js(a, "getComputedStyle(document.querySelector('h1')).color").equals("rgb(1, 2, 3)"), "GM_addStyle");
        List<Extensions.MenuItem> menu = get(t.browser.extensions.actionMenu(gm));
        check(menu.size() == 1 && menu.get(0).title().equals("Copy it"), "its command is in the menu: " + menu.size());
        if (!menu.isEmpty()) t.browser.extensions.choose(menu.get(0), new JSONObject());
        until("the clipboard", () -> "clip".equals(t.copied) && t.notes.contains("GM: done"));
        a.navigate(SITE + "/second");
        until("the second page", () -> a.url().endsWith("/second") && !a.loading());
        check(js(a, "String(document.documentElement.dataset.gm)").equals("undefined"), "@exclude keeps it away");
        t.browser.extensions.remove(plain);
        t.browser.extensions.remove(gm);
    }

    static void amazon(CoreTest t) throws Exception {
        Extension e = t.install(zip(extensions.resolve("amazing-amazon")), "amazing-amazon.zip");
        check(e.name().toLowerCase().contains("amazon") && e.isScript() == false, "a repository with manifest.chrome.json installs: " + e.name());
        t.browser.extensions.remove(e);
    }

    static void youtube(CoreTest t) throws Exception {
        Extension e = t.install(Files.readAllBytes(extensions.resolve("youtube-background-play.user.js")), "youtube-background-play.user.js");
        t.browser.extensions.setSites(e, List.of(SITE.replace(":" + PORT, "") + "/*"));
        Thread.sleep(200);
        Tab a = t.open(SITE + "/page");
        check(js(a, "Object.getOwnPropertyDescriptor(Document.prototype,'hidden').get.toString().includes('value')+'|'+document.hidden+'|'+__ytbg_blockPause").equals("true|false|true"), "it runs in the page's world before the page");
        t.browser.extensions.remove(e);
    }

    static void restart(CoreTest t) throws Exception {
        Tab a = t.open(SITE + "/page");
        for (ProcessHandle p : (Iterable<ProcessHandle>) ProcessHandle.current().children()::iterator) p.destroyForcibly();
        until("a new engine", () -> t.notes.contains("restarted"));
        a.activate();
        until("the page again", () -> !a.loading() && !a.title().isEmpty());
        untilJs(a, "document.title==='Fixture'", "the page in the new engine");
        check(js(a, "document.title").equals("Fixture"), "tabs come back when the engine dies");
    }

    static void serve() throws IOException {
        HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", PORT), 64);
        s.setExecutor(java.util.concurrent.Executors.newCachedThreadPool(r -> { Thread x = new Thread(r); x.setDaemon(true); return x; }));
        String body = "<meta name=viewport content='width=device-width'><style>p{margin:8px 0}</style><h1>Hello</h1><input id=name><select id=pick onchange='picked=value'><option value=a>A<option value=b>B<option value=c>C</select>"
                + "<input type=file id=file><a id=link href=/second>second page</a> <a id=blank href=/second target=_blank>new tab</a> <a id=save href=/file download>save</a><div id=swatch style='background:#336699;width:100px;height:60px'></div>"
                + "<p>lorem ipsum dolor</p>".repeat(60);
        Map<String, String> pages = Map.of("/page", "<title>Fixture</title>" + body, "/second", "<title>Second</title>second", "/frames", "<title>Fixture frames</title><h1>Frames</h1><iframe src=/page></iframe>",
                "/evil", "<title>Evil</title><script>(async()=>{const b='https://'+location.search.slice(1)+'.blood.invalid/';const r=await fetch(b+'popup.html').then(()=>'read',()=>'blocked');"
                        + "const f=document.createElement('iframe');f.src=b+'popup.html';document.body.append(f);await new Promise(r=>setTimeout(r,500));let x='blocked';try{if(f.contentDocument===null&&f.contentWindow.length===0){f.contentWindow.postMessage(1,b)}}catch(e){}"
                        + "done=r==='read'?r:x})()</script><body>");
        s.createContext("/", x -> {
            String path = x.getRequestURI().getPath();
            x.getResponseHeaders().set("X-Test", "yes");
            byte[] request = x.getRequestBody().readAllBytes();
            if (path.equals("/stream") || path.equals("/endless")) {
                x.sendResponseHeaders(200, 0);
                try (var out = x.getResponseBody()) {
                    for (int i = 0; i < (path.equals("/stream") ? 3 : 100); i++) {
                        out.write(String.valueOf(i % 10).getBytes());
                        out.flush();
                        Thread.sleep(60);
                    }
                } catch (InterruptedException e) {
                    throw new IOException(e);
                }
                return;
            }
            // Busy the first time it is asked, as real servers sometimes are.
            if (path.equals("/busy.js") && busy.getAndIncrement() == 0) {
                x.sendResponseHeaders(503, -1);
                x.close();
                return;
            }
            if (path.equals("/cookie-file") || path.equals("/cookie-land")) {
                String cookie = String.valueOf(x.getRequestHeaders().getFirst("Cookie"));
                byte[] b = cookie.getBytes(StandardCharsets.UTF_8);
                x.sendResponseHeaders(!path.equals("/cookie-file") || cookie.contains("session=s3cret") ? 200 : 401, b.length);
                x.getResponseBody().write(b);
                x.close();
                return;
            }
            if (path.equals("/cookie-redirect")) {
                x.getResponseHeaders().set("Location", SITE.replace("127.0.0.1", "localhost") + "/cookie-land");
                x.sendResponseHeaders(302, -1);
                x.close();
                return;
            }
            if (path.equals("/file")) x.getResponseHeaders().set("Content-Disposition", "attachment; filename=\"a.txt\"");
            String text = path.equals("/plain") ? "plain" : path.equals("/file") ? "saved" : path.equals("/require.js") ? "const required = 41;" : path.equals("/busy.js") ? "window.busy = 1;"
                    : path.equals("/echo") ? x.getRequestMethod() + " " + x.getRequestHeaders().getFirst("x-a") + " " + new String(request, StandardCharsets.UTF_8) : pages.get(path);
            if (pages.containsKey(path)) x.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
            else x.getResponseHeaders().set("Content-Type", path.endsWith(".js") ? "text/javascript" : "text/plain; charset=utf-8");
            byte[] b = (text == null ? "none" : text).getBytes(StandardCharsets.UTF_8);
            x.sendResponseHeaders(text == null ? 404 : 200, b.length);
            x.getResponseBody().write(b);
            x.close();
        });
        s.start();
    }

    public static void main(String[] args) throws Exception {
        extensions = Path.of(args[2]);
        only = args.length > 3 ? args[3] : null;
        serve();
        CoreTest t = new CoreTest();
        File data = Files.createTempDirectory("blood").toFile();
        File run = new File(args[0]);
        t.browser = new Browser(new Browser.Setup(run, args[1], Map.of("HOME", data.getPath(), "BLOOD_BROWSER_NO_UPDATE_NOTIFIER", "1"), List.of(), data, "en-US", "America/Sao_Paulo"), t);
        get(t.browser.start());
        for (Map.Entry<String, Test> e : TESTS.entrySet()) {
            if (only != null && !e.getKey().equals(only)) continue;
            System.out.println(e.getKey());
            try {
                e.getValue().run(t);
            } catch (Exception | AssertionError x) {
                check(false, x.toString());
                if (x.getStackTrace().length > 0) for (StackTraceElement s : x.getStackTrace()) if (s.getClassName().startsWith("CoreTest")) System.out.println("          at line " + s.getLineNumber());
            }
        }
        t.browser.stop();
        Thread.sleep(700);
        String log = Files.readString(new File(data, "engine.log").toPath());
        if (!log.isBlank()) System.out.println("engine: " + log.substring(0, Math.min(2000, log.length())));
        System.out.println(failures == 0 ? "All passed" : failures + " failed");
        System.exit(failures == 0 ? 0 : 1);
    }
}
