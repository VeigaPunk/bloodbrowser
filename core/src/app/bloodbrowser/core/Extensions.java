package app.bloodbrowser.core;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import app.bloodbrowser.core.Session.Context;
import app.bloodbrowser.core.Session.Frame;

/**
 * The part of Chrome that extensions talk to. api.js in their pages and content scripts sends
 * calls here; this class decides what they may do and answers. Runs on the browser's thread.
 */
public final class Extensions {
    /** An entry for the menu of a long press or of an extension's button. */
    public record MenuItem(Extension extension, String id, String title, boolean checked, boolean enabled) {}

    private static final class Refused extends RuntimeException {
        Refused(String message) {
            super(message);
        }
    }

    private static final class Pending {
        final CompletableFuture<Object> answer = new CompletableFuture<>();
        final Set<Context> waiting = new HashSet<>();
        boolean told;
    }

    /** Two ends, or one end and those that listen at the other. */
    private static final class Port {
        final Context from;
        final Set<Context> to = new HashSet<>();

        Port(Context from) {
            this.from = from;
        }
    }

    private static final class Fetch {
        final Context context;
        final HttpURLConnection[] live = new HttpURLConnection[1];
        volatile boolean stopped;

        Fetch(Context context) {
            this.context = context;
        }
    }

    private static final Set<String> CONTENT = new HashSet<>(List.of("runtime.sendMessage", "runtime.connect"));
    private static final String GONE = "Could not establish connection. Receiving end does not exist.";
    private static final long MOST_DOWNLOAD = 512L << 20, BLOB_PART = 2L << 20;

    private final Browser browser;
    private final Installer installer;
    private final Map<String, Extension> all;
    private final Map<String, Pending> messages = new HashMap<>();
    private final Map<String, Port> ports = new HashMap<>();
    private final Map<String, Fetch> fetches = new HashMap<>();
    private final Map<String, ScheduledFuture<?>> alarms = new HashMap<>();
    private final Map<String, List<String>> joined = new HashMap<>();
    private int nextToken;
    private int nextGeneration;

    Extensions(Browser browser, Installer installer) {
        this.browser = browser;
        this.installer = installer;
        all = installer.installed();
        for (Extension e : all.values()) e.generation = ++nextGeneration;
    }

    /* For the app's screens */

    public CompletableFuture<List<Extension>> list() {
        return browser.on(() -> CompletableFuture.completedFuture(new ArrayList<>(all.values())));
    }

    /** From a store page, a GitHub repository, or a link to a .zip, .crx, .xpi or .js file. */
    public CompletableFuture<Installer.Candidate> fetch(String address) {
        return browser.work(() -> installer.fetch(address));
    }

    /** From a file; its name tells a plain script from the rest. */
    public CompletableFuture<Installer.Candidate> open(byte[] file, String name) {
        return browser.work(() -> installer.unpack(file, name, null));
    }

    public CompletableFuture<Extension> install(Installer.Candidate c) {
        return browser.on(() -> {
            Extension old = all.get(c.extension.id);
            String version = old == null ? null : old.version();
            if (old != null) stop(old);
            Extension e;
            try {
                e = installer.place(c);
            } catch (IOException x) {
                if (old != null) start(old, null);
                return Io.failed(x);
            }
            all.put(e.id, e);
            if (e.enabled()) start(e, version == null ? Json.obj("reason", "install") : Json.obj("reason", "update", "previousVersion", version));
            browser.listener.extensionsChanged();
            return CompletableFuture.completedFuture(e);
        });
    }

    public void discard(Installer.Candidate c) {
        browser.work(() -> {
            installer.discard(c);
            return null;
        });
    }

    /** Looks for a newer version where it came from; null when there is none. */
    public CompletableFuture<Installer.Candidate> update(Extension e) {
        if (!e.source().contains("://")) return CompletableFuture.completedFuture(null);
        return browser.work(() -> {
            Installer.Candidate c = installer.fetch(e.source());
            if (c.extension.id.equals(e.id) && c.extension.version().equals(e.version())) {
                installer.discard(c);
                return null;
            }
            return c;
        });
    }

    public void remove(Extension e) {
        browser.loop.execute(() -> {
            stop(e);
            all.remove(e.id);
            for (Tab t : browser.tabs) if (t.url.startsWith(e.origin)) browser.closeTab(t);
            Io.delete(e.root);
            browser.listener.extensionsChanged();
        });
    }

    public void enable(Extension e, boolean on) {
        browser.loop.execute(() -> {
            if (on == e.enabled()) return;
            if (!on) stop(e);
            Json.put(e.state, "enabled", on);
            e.save();
            if (on) start(e, null);
            browser.listener.extensionsChanged();
        });
    }

    public void setSites(Extension e, List<String> sites) {
        List<String> clean = new ArrayList<>();
        for (String s : sites) if (s != null && !s.trim().isEmpty()) clean.add(s.trim());
        browser.loop.execute(() -> {
            if (clean.isEmpty()) e.state.remove("sites");
            else Json.put(e.state, "sites", clean);
            e.save();
            if (e.enabled()) {
                stop(e);
                start(e, null);
            }
            browser.listener.extensionsChanged();
        });
    }

    /** Scripts that run in the page's own world, for Chromium tabs, which have no other. Each checks the address itself. */
    public CompletableFuture<List<String>> pageScripts() {
        return browser.on(() -> {
            List<String> list = new ArrayList<>();
            for (Extension e : running()) {
                String own = sources(e)[1];
                if (own != null) list.add(own);
            }
            return CompletableFuture.completedFuture(list);
        });
    }

    public void openOptions(Extension e) {
        browser.loop.execute(() -> options(e));
    }

    private void options(Extension e) {
        String page = e.optionsPage();
        if (page == null) return;
        String url = e.origin + "/" + page.replaceFirst("^/+", "");
        for (Tab t : browser.tabs) {
            if (t.url.replaceFirst("[?#].*", "").equals(url)) {
                browser.activate(t);
                return;
            }
        }
        browser.openTab(url, true);
    }

    /** Its button was tapped: the page's address is its to see from now, then popup, panel or event. */
    public void click(Extension e) {
        browser.loop.execute(() -> {
            Tab t = browser.active;
            if (t == null) return;
            grant(e, t);
            String popup = e.popup(t.id);
            if (popup != null) {
                browser.showPage(e, "popup", popup);
                return;
            }
            if (e.state.optBoolean("panelOnClick") || e.manifest.has("sidebar_action") && !e.manifest.has("action")) {
                String panel = e.panelPage(t.id);
                if (panel != null) {
                    browser.showPage(e, "panel", panel);
                    return;
                }
            }
            if (listens(e, "action.onClicked")) emit(e, "action.onClicked", Json.arr(tab(e, t)));
            else if (e.panelPage(t.id) != null) browser.showPage(e, "panel", e.panelPage(t.id));
            else if (e.hasOptions()) options(e);
        });
    }

    /** Names of its commands with what they do. */
    public Map<String, String> commands(Extension e) {
        Map<String, String> m = new LinkedHashMap<>();
        JSONObject c = Json.at(e.manifest, "commands");
        for (String n : Json.names(c)) {
            if (n.startsWith("_execute_")) continue;
            String d = Json.str(c.optJSONObject(n), "description");
            m.put(n, d.isEmpty() ? n : d);
        }
        return m;
    }

    public void command(Extension e, String name) {
        browser.loop.execute(() -> {
            if (browser.active == null) return;
            grant(e, browser.active);
            emit(e, "commands.onCommand", Json.arr(name, tab(e, browser.active)));
        });
    }

    /** What extensions add to the menu for a thing on the page, as {@link Session#at} describes it. */
    public CompletableFuture<List<MenuItem>> menu(JSONObject thing) {
        return browser.on(() -> {
            List<MenuItem> list = new ArrayList<>();
            Set<String> kinds = new HashSet<>();
            kinds.add("all");
            if (thing.has("link")) kinds.add("link");
            if (thing.has("image")) kinds.add("image");
            if (thing.has("field")) kinds.add("editable");
            if (!Json.str(thing, "text").isEmpty()) kinds.add("selection");
            if (kinds.size() == 1) kinds.add("page");
            String page = browser.active == null ? "" : browser.active.url;
            for (Extension e : all.values()) if (e.enabled()) items(e, kinds, page, thing, list);
            return CompletableFuture.completedFuture(list);
        });
    }

    /** Entries for its button's own menu. */
    public CompletableFuture<List<MenuItem>> actionMenu(Extension e) {
        return browser.on(() -> {
            List<MenuItem> list = new ArrayList<>();
            items(e, Set.of("action", "browser_action", "page_action", "script"), browser.active == null ? "" : browser.active.url, new JSONObject(), list);
            return CompletableFuture.completedFuture(list);
        });
    }

    private void items(Extension e, Set<String> kinds, String page, JSONObject thing, List<MenuItem> list) {
        for (JSONObject m : e.menus.values()) {
            if (!m.optBoolean("visible", true) || Json.str(m, "type").equals("separator")) continue;
            List<String> contexts = Json.strings(m.optJSONArray("contexts"));
            if (contexts.isEmpty()) contexts.add("page");
            boolean fits = false;
            for (String c : contexts) fits |= kinds.contains(c) && !(c.equals("all") && kinds.contains("action"));
            if (!fits) continue;
            List<String> where = Json.strings(m.optJSONArray("documentUrlPatterns"));
            if (!where.isEmpty() && !Match.any(where, page)) continue;
            List<String> targets = Json.strings(m.optJSONArray("targetUrlPatterns"));
            if (!targets.isEmpty() && !Match.any(targets, thing.optString("link", thing.optString("image")))) continue;
            boolean parent = false;
            for (JSONObject x : e.menus.values()) parent |= x.optString("parentId").equals(m.optString("id"));
            if (parent) continue;
            String title = Json.str(m, "title").replace("%s", Json.str(thing, "text")).replace("&&", "\u0000").replace("&", "").replace('\u0000', '&');
            JSONObject up = e.menus.get(m.optString("parentId"));
            if (up != null) title = Json.str(up, "title") + " \u203A " + title;
            list.add(new MenuItem(e, m.optString("id"), title, m.optBoolean("checked"), m.optBoolean("enabled", true)));
        }
    }

    public void choose(MenuItem item, JSONObject thing) {
        browser.loop.execute(() -> {
            Extension e = item.extension;
            JSONObject m = e.menus.get(item.id);
            Tab t = browser.active;
            if (m == null || t == null) return;
            if (e.isScript()) {
                Object context = m.opt("context");
                if (context instanceof Context c) c.tell(Json.obj("ev", "gm.onMenu", "args", Json.arr(item.id)));
                return;
            }
            grant(e, t);
            JSONObject info = Json.obj("menuItemId", m.opt("id"), "parentMenuItemId", m.opt("parentId"), "editable", thing.has("field"), "pageUrl", t.url,
                    "frameId", thing.has("frame") ? t.frameNumber(Json.str(thing, "frame")) : 0);
            if (thing.has("link")) Json.put(Json.put(info, "linkUrl", thing.opt("link")), "linkText", Json.str(thing, "label"));
            if (thing.has("image")) Json.put(Json.put(info, "srcUrl", thing.opt("image")), "mediaType", "image");
            if (!Json.str(thing, "text").isEmpty()) Json.put(info, "selectionText", thing.opt("text"));
            String type = Json.str(m, "type");
            if (type.equals("checkbox") || type.equals("radio")) {
                boolean was = m.optBoolean("checked");
                if (type.equals("radio")) {
                    for (JSONObject x : e.menus.values()) if (Json.str(x, "type").equals("radio") && x.optString("parentId").equals(m.optString("parentId"))) Json.put(x, "checked", false);
                }
                Json.put(m, "checked", type.equals("radio") || !was);
                Json.put(Json.put(info, "wasChecked", was), "checked", m.optBoolean("checked"));
            }
            emit(e, "contextMenus.onClicked", Json.arr(info, tab(e, t)));
        });
    }

    /** A notification an extension showed was tapped or swiped away. */
    public void notified(String extension, String id, boolean tapped) {
        browser.loop.execute(() -> {
            Extension e = all.get(extension);
            if (e == null || !e.enabled()) return;
            if (tapped) emit(e, "notifications.onClicked", Json.arr(id));
            emit(e, "notifications.onClosed", Json.arr(id, true));
        });
    }

    /* Starting and stopping */

    Collection<Extension> running() {
        List<Extension> list = new ArrayList<>();
        for (Extension e : all.values()) if (e.enabled()) list.add(e);
        return list;
    }

    void startAll() {
        for (Extension e : running()) start(e, null);
    }

    private void start(Extension e, JSONObject installed) {
        e.generation = ++nextGeneration;
        e.ready = !e.hasBackground();
        for (Tab t : browser.tabs) if (!t.asleep()) {
            join(t, e);
            if (installed != null || browser.started) into(t, e);
        }
        if (e.hasBackground()) {
            e.background = new ExtensionPage(browser, e, "background", e.backgroundPage());
            browser.open(e.background);
            int g = e.generation;
            // A background that never finishes loading must not hold its events for ever.
            browser.loop.schedule(() -> { if (e.generation == g) ready(e); }, 10, TimeUnit.SECONDS);
        }
        if (installed != null) emit(e, "runtime.onInstalled", Json.arr(installed));
        else emit(e, "runtime.onStartup", new JSONArray());
        JSONObject saved = Json.at(e.state, "alarms");
        for (String n : Json.names(saved)) alarm(e, n, saved.optJSONObject(n));
    }

    private void stop(Extension e) {
        for (Session s : browser.sessions()) {
            if (s instanceof ExtensionPage p && p.extension == e) browser.closePage(p);
            for (Context c : new ArrayList<>(s.contexts.values())) if (c.extension == e) {
                gone(c);
                c.live = false;
            }
            if (s instanceof Tab t && !t.asleep()) leave(t, e);
        }
        for (String key : new ArrayList<>(alarms.keySet())) if (key.startsWith(e.id + "\n")) alarms.remove(key).cancel(false);
        e.background = null;
        e.ready = false;
        e.held.clear();
        e.menus.clear();
        e.actions.clear();
        e.panels.clear();
        e.grants.clear();
        e.generation = ++nextGeneration;
    }

    private void ready(Extension e) {
        if (e.ready) return;
        e.ready = true;
        List<Runnable> held = new ArrayList<>(e.held);
        e.held.clear();
        for (Runnable r : held) r.run();
    }

    /** Runs once the background has its listeners in place. */
    private void whenReady(Extension e, Runnable r) {
        if (e.ready) r.run();
        else e.held.add(r);
    }

    /* Content scripts */

    String world(Extension e) {
        return "ext:" + e.id + ":" + e.generation;
    }

    Extension byWorld(String name) {
        String[] w = name.split(":");
        Extension e = w.length == 3 && w[0].equals("ext") ? all.get(w[1]) : null;
        return e != null && e.enabled() && w[2].equals(String.valueOf(e.generation)) ? e : null;
    }

    Extension byOrigin(String origin) {
        if (!origin.startsWith("https://") || !origin.endsWith(Extension.HOST)) return null;
        return all.get(origin.substring(8, origin.length() - Extension.HOST.length()));
    }

    /** api.js with everything one kind of context needs to know. */
    String api(Extension e, String kind) {
        JSONObject config = Json.obj("id", e.id, "base", e.origin, "manifest", e.manifest, "kind", kind, "messages", e.messages, "lang", browser.lang,
                "permissions", e.permissions(), "hosts", Match.regexes(e.hosts()), "firefox", e.firefox(), "script", e.isScript(), "version", Browser.VERSION);
        if (!kind.equals("content")) Json.put(config, "origin", e.origin);
        return "(" + Browser.API_JS + "\n)(" + Json.js(config) + ");";
    }

    void join(Tab t) {
        for (Extension e : running()) join(t, e);
    }

    private void join(Tab t, Extension e) {
        String[] sources = sources(e);
        List<String> ids = new ArrayList<>();
        joined.put(t.session + e.id, ids);
        if (sources[0] != null) {
            t.send("Runtime.addBinding", "name", "__blood", "executionContextName", world(e));
            t.send("Page.addScriptToEvaluateOnNewDocument", "source", sources[0], "worldName", world(e)).thenAccept(r -> ids.add(Json.str(r, "identifier")));
        }
        if (sources[1] != null) t.send("Page.addScriptToEvaluateOnNewDocument", "source", sources[1]).thenAccept(r -> ids.add(Json.str(r, "identifier")));
    }

    private void leave(Tab t, Extension e) {
        List<String> ids = joined.remove(t.session + e.id);
        if (ids != null) for (String id : ids) t.send("Page.removeScriptToEvaluateOnNewDocument", "identifier", id);
    }

    /** Its content scripts for pages that are open already. */
    private void into(Tab t, Extension e) {
        String[] sources = sources(e);
        for (Frame f : new ArrayList<>(t.frames.values())) {
            if (!t.urlOf(f).startsWith("http") || Extension.originOf(t.urlOf(f)).endsWith(Extension.HOST)) continue;
            if (sources[0] != null) t.world(e, f).thenAccept(c -> t.send("Runtime.evaluate", "contextId", c.id, "expression", sources[0], "silent", true));
            if (sources[1] != null && f.main != 0) t.send("Runtime.evaluate", "contextId", f.main, "expression", sources[1], "silent", true);
        }
    }

    private void rejoin(Extension e) {
        for (Tab t : browser.tabs) if (!t.asleep()) {
            leave(t, e);
            join(t, e);
        }
    }

    /** What runs in its isolated world and what runs in the page's own; null for nothing. */
    private String[] sources(Extension e) {
        StringBuilder isolated = new StringBuilder(), main = new StringBuilder();
        List<JSONObject> list = Json.objects(e.manifest.optJSONArray("content_scripts"));
        list.addAll(Json.objects(e.state.optJSONArray("scripts")));
        list.addAll(Json.objects(e.session.optJSONArray("\u0000scripts")));
        for (JSONObject s : list) {
            StringBuilder css = new StringBuilder(), js = new StringBuilder();
            try {
                for (String f : Json.strings(s.optJSONArray("css"))) if (e.file(f) != null) css.append(Io.text(e.file(f)).replace("__MSG_@@extension_id__", e.id)).append('\n');
                for (String f : Json.strings(s.optJSONArray("js"))) if (e.file(f) != null) js.append(Io.text(e.file(f))).append("\n;\n");
            } catch (IOException x) {
                continue;
            }
            List<String> include = new ArrayList<>(), exclude = Match.regexes(Json.strings(s.has("excludeMatches") ? s.optJSONArray("excludeMatches") : s.optJSONArray("exclude_matches")));
            for (String g : Json.strings(s.optJSONArray("include_globs"))) include.add(Match.globs(g));
            for (String g : Json.strings(s.optJSONArray("exclude_globs"))) exclude.add(Match.globs(g));
            boolean own = Json.str(s, "world").equals("MAIN");
            entry(own ? main : isolated, Match.regexes(Json.strings(s.optJSONArray("matches"))), exclude, include,
                    s.optBoolean("allFrames", s.optBoolean("all_frames")), css.toString(), js.toString(), s.optString("runAt", s.optString("run_at", "document_idle")));
        }
        if (e.isScript()) {
            JSONObject s = Json.at(e.manifest, "user_script");
            List<String> where = new ArrayList<>();
            for (String p : e.sites()) {
                String r = p.length() > 2 && p.startsWith("/") && p.endsWith("/") ? p.substring(1, p.length() - 1) : Match.regex(p);
                if (r != null) where.add(r);
            }
            try {
                entry(Json.str(s, "world").equals("MAIN") ? main : isolated, where, Json.strings(s.optJSONArray("exclude")), List.of(), s.optBoolean("frames"), "", UserScript.body(e), Json.str(s, "at"));
            } catch (IOException x) {
                // Its files are gone; the list of extensions offers to install it again.
            }
        }
        return new String[] {
                isolated.length() == 0 ? null : api(e, "content") + "\n(" + Browser.CONTENT_JS + "\n)([" + isolated + "]);\n//# sourceURL=" + e.origin + "/content-scripts.js",
                main.length() == 0 ? null : "(" + Browser.CONTENT_JS + "\n)([" + main + "]);"
        };
    }

    private static void entry(StringBuilder into, List<String> matches, List<String> exclude, List<String> include, boolean frames, String css, String js, String at) {
        if (matches.isEmpty()) return;
        into.append("{matches:").append(Json.js(new JSONArray(matches))).append(",exclude:").append(Json.js(new JSONArray(exclude))).append(",include:")
                .append(Json.js(new JSONArray(include))).append(",frames:").append(frames).append(",at:").append(Json.js(at)).append(",css:").append(Json.js(css));
        if (!js.isEmpty()) into.append(",js:function(){").append(js).append("\n}");
        into.append("},\n");
    }

    /* Events */

    private List<Context> contexts(Extension e) {
        List<Context> list = new ArrayList<>();
        for (Session s : browser.sessions()) for (Context c : s.contexts.values()) if (c.extension == e && c.live) list.add(c);
        return list;
    }

    private boolean listens(Extension e, String name) {
        for (Context c : contexts(e)) if (c.page && c.listens.contains(name)) return true;
        return !e.ready;
    }

    void emit(Extension e, String name, JSONArray args) {
        whenReady(e, () -> {
            for (Context c : contexts(e)) if (c.page && c.listens.contains(name)) c.tell(Json.obj("ev", name, "args", args));
        });
    }

    /** The tab went somewhere: what one tap allowed ends with the site it was for. */
    void left(Tab t, String origin) {
        for (Extension e : all.values()) if (e.grants.containsKey(t.id) && !e.grants.get(t.id).equals(origin)) e.grants.remove(t.id);
        for (Extension e : all.values()) if (e.isScript()) e.menus.values().removeIf(m -> !(m.opt("context") instanceof Context c) || !c.live);
        for (Extension e : all.values()) {
            JSONObject o = e.actions.get(t.id);
            if (o == null) continue;
            e.actions.remove(t.id);
            browser.listener.actionChanged(e);
        }
    }

    void tabUpdated(Tab t, JSONObject change) {
        for (Extension e : running()) {
            JSONObject c = Json.copy(change);
            if (!sees(e, t)) {
                c.remove("url");
                c.remove("title");
            }
            if (c.length() > 0) emit(e, "tabs.onUpdated", Json.arr(t.id, c, tab(e, t)));
        }
    }

    void tabCreated(Tab t) {
        for (Extension e : running()) emit(e, "tabs.onCreated", Json.arr(tab(e, t)));
    }

    void tabActivated(Tab t) {
        for (Extension e : running()) emit(e, "tabs.onActivated", Json.arr(Json.obj("tabId", t.id, "windowId", 1)));
    }

    void tabRemoved(Tab t) {
        for (Extension e : all.values()) {
            e.grants.remove(t.id);
            e.actions.remove(t.id);
            e.panels.remove(t.id);
            if (e.enabled()) emit(e, "tabs.onRemoved", Json.arr(t.id, Json.obj("windowId", 1, "isWindowClosing", false)));
        }
    }

    void navigation(String name, Tab t, Frame f, JSONObject more) {
        if (f.url.isEmpty()) return;
        for (Extension e : running()) {
            if (!e.may("webNavigation")) continue;
            JSONObject d = Json.obj("tabId", t.id, "url", f.url, "frameId", t.frameNumber(f.id), "parentFrameId", f.parent.isEmpty() ? -1 : t.frameNumber(f.parent),
                    "processId", 1, "timeStamp", (double) System.currentTimeMillis(), "documentLifecycle", "active", "frameType", f.parent.isEmpty() ? "outermost_frame" : "sub_frame");
            if (more != null) for (String k : Json.names(more)) Json.put(d, k, more.opt(k));
            if (name.equals("onCommitted")) emit(e, "webNavigation.onBeforeNavigate", Json.arr(d));
            emit(e, "webNavigation." + name, Json.arr(d));
        }
    }

    /** A world went away: whoever waits for it hears so. */
    void gone(Context c) {
        for (Map.Entry<String, Pending> x : new ArrayList<>(messages.entrySet())) {
            Pending p = x.getValue();
            if (p.waiting.remove(c) && p.waiting.isEmpty()) finish(x.getKey(), p);
        }
        for (Map.Entry<String, Port> x : new ArrayList<>(ports.entrySet())) {
            Port p = x.getValue();
            if (p.from == c) {
                ports.remove(x.getKey());
                for (Context t : p.to) t.tell(Json.obj("ev", "portClose", "key", x.getKey()));
            } else if (p.to.remove(c) && p.to.isEmpty()) {
                ports.remove(x.getKey());
                p.from.tell(Json.obj("ev", "portClose", "key", x.getKey()));
            }
        }
        for (Map.Entry<String, Fetch> x : new ArrayList<>(fetches.entrySet())) if (x.getValue().context == c) stopFetch(x.getKey());
    }

    private void finish(String token, Pending p) {
        messages.remove(token);
        if (!p.answer.isDone()) p.answer.complete(JSONObject.NULL);
    }

    /* Calls */

    void called(Context c, JSONObject m) {
        int id = m.optInt("id");
        String api = Json.str(m, "api");
        JSONArray args = m.optJSONArray("args") == null ? new JSONArray() : m.optJSONArray("args");
        Object r;
        try {
            r = c.page ? handle(c, c.extension, api, args) : content(c, c.extension, api, args);
        } catch (Refused | IllegalArgumentException | Cdp.Failure x) {
            r = Io.failed(x);
        }
        if (r instanceof CompletableFuture<?> f) f.whenComplete((v, x) -> browser.loop.execute(() -> answer(c, id, v, x)));
        else answer(c, id, r, null);
    }

    private void answer(Context c, int id, Object value, Throwable error) {
        if (id == 0) return;
        while (error instanceof java.util.concurrent.CompletionException && error.getCause() != null) error = error.getCause();
        if (error != null) c.tell(Json.obj("re", id, "error", String.valueOf(error.getMessage())));
        else c.tell(Json.obj("re", id, "value", value == null ? JSONObject.NULL : value));
    }

    /** What a content script may call: messages and storage. */
    private Object content(Context c, Extension e, String api, JSONArray args) {
        if (api.startsWith("_") || CONTENT.contains(api)) {
            if ((api.equals("_fetch") || api.equals("_fetchStop")) && !e.isScript()) throw new Refused("Not available to content scripts");
            return handle(c, e, api, args);
        }
        if (api.startsWith("storage.")) {
            String area = api.split("\\.")[1];
            boolean open = area.equals("session") ? e.sessionOpen : !(area.equals("local") && e.localClosed);
            if (!open || api.endsWith("setAccessLevel")) throw new Refused("Access to storage is not allowed from this context.");
            return handle(c, e, api, args);
        }
        if (e.isScript() && api.startsWith("gm.")) return script(c, e, api, args);
        throw new Refused(api + " is not available to content scripts");
    }

    private Object script(Context c, Extension e, String api, JSONArray args) {
        switch (api) {
            case "gm.openTab" -> {
                String url = args.optString(0);
                if (!url.matches("(?i)https?://.*")) throw new Refused("Only web addresses open in a tab");
                browser.openTab(url, args.optBoolean(1, true));
            }
            case "gm.clipboard" -> browser.listener.copy(args.optString(0));
            case "gm.menu" -> {
                if (args.isNull(1)) e.menus.remove(args.optString(0));
                else e.menus.put(args.optString(0), Json.obj("id", args.optString(0), "title", args.optString(1), "contexts", Json.arr("script"), "context", c));
            }
            case "gm.notify" -> browser.listener.notify(e, UUID.randomUUID().toString(), args.optString(0), args.optString(1));
            case "gm.download" -> { return download(c, args.optString(0), args.optString(1)); }
            default -> throw new Refused("Not supported: " + api);
        }
        return null;
    }

    private JSONObject sender(Context c) {
        Frame f = c.session.frame(c.frame);
        String url = f == null ? "" : c.page ? f.url : c.session.urlOf(f);
        JSONObject s = Json.obj("id", c.extension.id, "url", url, "origin", Extension.originOf(url), "documentLifecycle", "active");
        if (c.session instanceof Tab t) Json.put(Json.put(s, "tab", tab(c.extension, t)), "frameId", t.frameNumber(c.frame));
        return s;
    }

    private Object handle(Context c, Extension e, String api, JSONArray args) {
        int dot = api.indexOf('.');
        if (dot > 0) {
            switch (api.substring(0, dot)) {
                case "storage" -> { return storage(c, e, api.split("\\."), args); }
                case "tabs" -> { return tabs(c, e, api.substring(5), args); }
                case "windows" -> { return windows(e, api.substring(8), args); }
                case "action" -> { return action(e, api.substring(7), args); }
                case "scripting" -> { return scripting(e, api.substring(10), args); }
                case "contextMenus" -> { return menus(e, api.substring(13), args); }
                case "sidePanel", "sidebarAction" -> { return panel(e, api.substring(dot + 1), args, api.startsWith("sidebar")); }
                case "alarms" -> { return alarms(e, api.substring(7), args); }
                case "permissions" -> { return permissions(e, api.substring(12), args); }
                case "cookies" -> { return cookies(e, api.substring(8), args); }
                default -> { }
            }
        }
        switch (api) {
            case "_listen" -> {
                if (args.optBoolean(1)) c.listens.add(args.optString(0));
                else c.listens.remove(args.optString(0));
                return null;
            }
            case "_ready" -> {
                if (c.session == e.background && c.session.frameNumber(c.frame) == 0) ready(e);
                return null;
            }
            case "_reply" -> {
                Pending p = messages.get(args.optString(0));
                if (p == null || !p.waiting.remove(c)) return null;
                if (args.optBoolean(1)) {
                    messages.remove(args.optString(0));
                    if (args.length() > 3 && !args.isNull(3)) p.answer.completeExceptionally(new Refused(args.optString(3)));
                    else p.answer.complete(args.opt(2));
                } else if (p.waiting.isEmpty()) finish(args.optString(0), p);
                return null;
            }
            case "runtime.sendMessage" -> {
                if (!args.optString(0).equals(e.id)) throw new Refused(GONE);
                CompletableFuture<Object> r = new CompletableFuture<>();
                whenReady(e, () -> {
                    List<Context> to = new ArrayList<>();
                    for (Context x : contexts(e)) if (x != c && x.page) to.add(x);
                    message(to, args.opt(1), sender(c)).whenComplete((v, x) -> { if (x != null) r.completeExceptionally(x); else r.complete(v); });
                });
                return r;
            }
            case "runtime.connect" -> {
                String key = args.optString(0);
                if (ports.containsKey(key)) return null;
                Port p = new Port(c);
                ports.put(key, p);
                whenReady(e, () -> {
                    if (ports.get(key) != p) return;
                    List<Context> to = new ArrayList<>();
                    for (Context x : contexts(e)) if (x != c && x.page) to.add(x);
                    connect(key, p, to, args.optString(1), sender(c));
                });
                return null;
            }
            case "_port" -> {
                Port p = ports.get(args.optString(0));
                if (p == null) return null;
                JSONObject m = Json.obj("ev", "port", "key", args.optString(0), "message", args.opt(1));
                if (p.from == c) whenReady(e, () -> { for (Context x : p.to) x.tell(m); });
                else if (p.to.contains(c)) p.from.tell(m);
                return null;
            }
            case "_portClose" -> {
                String key = args.optString(0);
                Port p = ports.get(key);
                if (p == null) return null;
                JSONObject m = Json.obj("ev", "portClose", "key", key);
                if (p.from == c) {
                    ports.remove(key);
                    for (Context x : p.to) x.tell(m);
                } else if (p.to.remove(c) && p.to.isEmpty()) {
                    ports.remove(key);
                    p.from.tell(m);
                }
                return null;
            }
            case "_fetch" -> {
                startFetch(c, e, args.optString(0), args.optJSONObject(1));
                return null;
            }
            case "_fetchStop" -> {
                if (fetches.containsKey(args.optString(0)) && fetches.get(args.optString(0)).context == c) stopFetch(args.optString(0));
                return null;
            }
            case "runtime.openOptionsPage" -> {
                if (e.optionsPage() == null) throw new Refused("Could not create an options page.");
                options(e);
                return null;
            }
            case "runtime.getPlatformInfo" -> { return Json.obj("os", "android", "arch", System.getProperty("os.arch", "").contains("64") && !System.getProperty("os.arch", "").contains("86") ? "arm64" : "x86-64", "nacl_arch", "arm"); }
            case "runtime.setUninstallURL" -> { return null; }
            case "runtime.requestUpdateCheck" -> { return Json.obj("status", "no_update"); }
            case "runtime.reload" -> {
                stop(e);
                start(e, null);
                return null;
            }
            case "runtime.getContexts" -> {
                JSONArray list = new JSONArray();
                List<String> types = Json.strings(Json.at(args.optJSONObject(0) == null ? new JSONObject() : Json.obj("f", args.optJSONObject(0)), "f").optJSONArray("contextTypes"));
                for (Context x : contexts(e)) {
                    if (!x.page) continue;
                    String kind = x.session instanceof ExtensionPage p ? p.kind : "tab";
                    String type = switch (kind) { case "popup" -> "POPUP"; case "panel" -> "SIDE_PANEL"; case "offscreen" -> "OFFSCREEN_DOCUMENT"; case "background" -> "BACKGROUND"; default -> "TAB"; };
                    if (!types.isEmpty() && !types.contains(type)) continue;
                    Frame f = x.session.frame(x.frame);
                    list.put(Json.obj("contextType", type, "contextId", x.session.target, "documentUrl", f == null ? "" : f.url, "documentOrigin", e.origin,
                            "tabId", x.session instanceof Tab t ? t.id : -1, "windowId", 1, "frameId", x.session.frameNumber(x.frame), "incognito", false));
                }
                return list;
            }
            case "offscreen.createDocument" -> {
                for (Session s : browser.sessions()) if (s instanceof ExtensionPage p && p.extension == e && p.kind.equals("offscreen")) throw new Refused("Only a single offscreen document may be created.");
                ExtensionPage p = new ExtensionPage(browser, e, "offscreen", Json.str(args.optJSONObject(0), "url"));
                browser.open(p);
                CompletableFuture<Object> r = new CompletableFuture<>();
                until(p, r, 100);
                return r;
            }
            case "offscreen.closeDocument" -> {
                for (Session s : browser.sessions()) if (s instanceof ExtensionPage p && p.extension == e && p.kind.equals("offscreen")) {
                    browser.closePage(p);
                    return null;
                }
                throw new Refused("No current offscreen document.");
            }
            case "offscreen.hasDocument" -> {
                for (Session s : browser.sessions()) if (s instanceof ExtensionPage p && p.extension == e && p.kind.equals("offscreen")) return true;
                return false;
            }
            case "commands.getAll" -> {
                JSONArray list = new JSONArray();
                for (Map.Entry<String, String> x : commands(e).entrySet()) list.put(Json.obj("name", x.getKey(), "description", x.getValue(), "shortcut", ""));
                return list;
            }
            case "notifications.create", "notifications.update" -> {
                need(e, "notifications");
                String id = args.optString(0);
                if (id.isEmpty()) id = UUID.randomUUID().toString();
                JSONObject o = args.optJSONObject(1);
                browser.listener.notify(e, id, Json.str(o, "title"), Json.str(o, "message"));
                return api.endsWith("update") ? true : id;
            }
            case "notifications.clear" -> {
                browser.listener.notify(e, args.optString(0), null, null);
                return true;
            }
            case "notifications.getAll" -> { return new JSONObject(); }
            case "notifications.getPermissionLevel" -> { return "granted"; }
            case "downloads.download" -> {
                need(e, "downloads");
                JSONObject o = args.optJSONObject(0);
                return download(c, Json.str(o, "url"), Json.str(o, "filename")).thenApply(x -> (Object) x.hashCode());
            }
            case "downloads.search" -> { return new JSONArray(); }
            case "downloads.cancel", "downloads.erase" -> { return null; }
            case "webNavigation.getFrame", "webNavigation.getAllFrames" -> {
                need(e, "webNavigation");
                JSONObject o = args.optJSONObject(0);
                Tab t = tabOf(o == null ? 0 : o.optInt("tabId"));
                JSONArray list = new JSONArray();
                for (Frame f : t.frames.values()) {
                    JSONObject x = Json.obj("frameId", t.frameNumber(f.id), "parentFrameId", f.parent.isEmpty() ? -1 : t.frameNumber(f.parent), "url", f.url, "errorOccurred", false, "processId", 1);
                    if (api.endsWith("getFrame") && x.optInt("frameId") == o.optInt("frameId")) return x;
                    list.put(x);
                }
                return api.endsWith("getFrame") ? null : list;
            }
            default -> throw new Refused(api + " is not supported in Blood Browser");
        }
    }

    private void until(ExtensionPage p, CompletableFuture<Object> r, int tries) {
        if (p.loaded) r.complete(JSONObject.NULL);
        else if (tries == 0) r.completeExceptionally(new Refused("The page did not load."));
        else browser.loop.schedule(() -> until(p, r, tries - 1), 50, TimeUnit.MILLISECONDS);
    }

    private static void need(Extension e, String permission) {
        if (!e.may(permission)) throw new Refused("The extension has no \"" + permission + "\" permission.");
    }

    /* Messages */

    private CompletableFuture<Object> message(List<Context> to, Object message, JSONObject sender) {
        Pending p = new Pending();
        String token = String.valueOf(++nextToken);
        for (Context x : to) if (x.live && x.listens.contains("runtime.onMessage")) p.waiting.add(x);
        if (p.waiting.isEmpty()) return Io.failed(new Refused(GONE));
        messages.put(token, p);
        JSONObject m = Json.obj("ev", "message", "token", token, "message", message == null ? JSONObject.NULL : message, "sender", sender);
        for (Context x : new ArrayList<>(p.waiting)) x.tell(m);
        return p.answer;
    }

    private void connect(String key, Port p, List<Context> to, String name, JSONObject sender) {
        for (Context x : to) if (x.live && x.listens.contains("runtime.onConnect")) p.to.add(x);
        if (p.to.isEmpty()) {
            ports.remove(key);
            p.from.tell(Json.obj("ev", "portClose", "key", key, "error", GONE));
            return;
        }
        for (Context x : p.to) x.tell(Json.obj("ev", "connect", "key", key, "name", name, "sender", sender));
    }

    /* Requests */

    private void startFetch(Context c, Extension e, String key, JSONObject request) {
        if (request == null || fetches.containsKey(key)) return;
        Fetch f = new Fetch(c);
        fetches.put(key, f);
        String url = Json.str(request, "url");
        Frame own = c.session.frame(c.frame);
        String page = own == null ? "" : Extension.originOf(c.session.urlOf(own));
        List<String> hosts = e.hosts();
        String csp = e.csp();
        java.util.function.Predicate<String> allowed = u -> e.isScript() ? Extension.originOf(u).equals(page) || Match.any(hosts, u) : Match.any(hosts, u) && Net.connects(csp, e.origin, u);
        java.util.function.Consumer<JSONObject> tell = m -> browser.loop.execute(() -> {
            if (f.stopped) return;
            if (m.has("done") || m.has("error")) fetches.remove(key);
            c.tell(Json.put(Json.put(m, "ev", "fetch"), "key", key));
        });
        CompletableFuture<Boolean> ask = CompletableFuture.completedFuture(true);
        String host = Extension.originOf(url).replaceFirst("^[^/]*//", "").replaceFirst(":\\d+$", "");
        if (e.isScript() && !allowed.test(url) && host.matches("[\\w.-]+")) {
            // A script names the sites it talks to with @connect. For others the person decides, once.
            ask = new CompletableFuture<>();
            CompletableFuture<Boolean> answer = ask;
            browser.listener.ask(e, List.of("Connect to " + host), yes -> browser.loop.execute(() -> {
                if (yes) {
                    grantAll(e, List.of("*://" + host + "/*"));
                    hosts.add("*://" + host + "/*");
                }
                answer.complete(yes);
            }));
        }
        ask.thenCompose(yes -> {
            if (!Json.str(request, "credentials").equals("include") || !allowed.test(url)) return CompletableFuture.completedFuture(null);
            return c.session.send("Network.getCookies", "urls", Json.arr(url)).thenApply(r -> {
                StringBuilder b = new StringBuilder();
                for (JSONObject k : Json.objects(r.optJSONArray("cookies"))) b.append(b.length() == 0 ? "" : "; ").append(Json.str(k, "name")).append('=').append(Json.str(k, "value"));
                return b.length() == 0 ? null : b.toString();
            }).exceptionally(x -> null);
        }).thenAccept(cookie -> browser.io.execute(() -> Net.stream(request, cookie, allowed, f.live, tell)));
    }

    private void stopFetch(String key) {
        Fetch f = fetches.remove(key);
        if (f == null) return;
        f.stopped = true;
        browser.io.execute(() -> {
            HttpURLConnection live = f.live[0];
            if (live != null) live.disconnect();
        });
    }

    private CompletableFuture<String> download(Context c, String url, String name) {
        String filename = name.isEmpty() ? "download" : name;
        if (url.startsWith("blob:")) return saveBlob(c, url, filename);
        if (url.startsWith("data:")) return browser.work(() -> {
            if (url.length() > (64L << 20)) throw new IOException("That download is too large");
            return browser.saved(filename, dataUrl(url));
        });
        String httpName = name.isEmpty() ? url.replaceFirst("[?#].*", "").replaceFirst(".*/", "") : name;
        HttpURLConnection[] live = new HttpURLConnection[1];
        CompletableFuture<String> cookie = !url.matches("(?i)https?://.*") ? CompletableFuture.completedFuture(null)
                : c.session.send("Network.getCookies", "urls", Json.arr(url)).thenApply(r -> {
                    StringBuilder b = new StringBuilder();
                    for (JSONObject k : Json.objects(r.optJSONArray("cookies"))) b.append(b.length() == 0 ? "" : "; ").append(Json.str(k, "name")).append('=').append(Json.str(k, "value"));
                    return b.length() == 0 ? null : b.toString();
                }).exceptionally(x -> null);
        return cookie.thenCompose(cookies -> browser.work(() -> {
            File to = browser.downloadTarget();
            try {
                Net.download(url, MOST_DOWNLOAD, cookies, to, live);
                return browser.saved(httpName, to);
            } catch (IOException | RuntimeException e) {
                to.delete();
                throw e;
            }
        }));
    }

    /** Reads a blob a slice at a time and writes each slice to disk. */
    private CompletableFuture<String> saveBlob(Context c, String url, String name) {
        String key = UUID.randomUUID().toString();
        String hold = "(async()=>{const r=await fetch(" + Json.js(url) + ");if(!r.ok)throw new Error('The file is gone');const b=await r.blob();"
                + "globalThis.__bloodDl=globalThis.__bloodDl||new Map();globalThis.__bloodDl.set(" + Json.js(key) + ",b);return b.size})()";
        return c.session.evaluate(c.id, hold).thenCompose(size -> {
            long total = size instanceof Number n ? n.longValue() : 0;
            if (total > MOST_DOWNLOAD) return Io.failed(new IOException("That download is larger than " + (MOST_DOWNLOAD >> 20) + " MB"));
            return browser.work(() -> {
                File to = browser.downloadTarget();
                String drop = "globalThis.__bloodDl&&globalThis.__bloodDl.delete(" + Json.js(key) + ")";
                try (OutputStream out = new FileOutputStream(to)) {
                    for (long at = 0; at < total; at += BLOB_PART) {
                        long end = Math.min(total, at + BLOB_PART);
                        String part = "(async()=>{const b=globalThis.__bloodDl.get(" + Json.js(key) + ");if(!b)throw new Error('The file is gone');"
                                + "const u=new Uint8Array(await b.slice(" + at + "," + end + ").arrayBuffer());let s='';"
                                + "for(let i=0;i<u.length;i+=32768)s+=String.fromCharCode(...u.subarray(i,i+32768));return btoa(s)})()";
                        Object v;
                        try {
                            v = c.session.evaluate(c.id, part).get(60, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            throw new IOException("Download interrupted", e);
                        } catch (ExecutionException e) {
                            throw new IOException(e.getCause() != null ? String.valueOf(e.getCause().getMessage()) : e.getMessage(), e);
                        } catch (TimeoutException e) {
                            throw new IOException("The download timed out", e);
                        }
                        out.write(Base64.getDecoder().decode(String.valueOf(v)));
                    }
                } catch (IOException | RuntimeException e) {
                    to.delete();
                    c.session.evaluate(c.id, drop).exceptionally(x -> null);
                    throw e;
                }
                c.session.evaluate(c.id, drop).exceptionally(x -> null);
                return browser.saved(name, to);
            });
        });
    }

    static byte[] dataUrl(String url) throws IOException {
        int comma = url.indexOf(',');
        if (comma < 0) throw new IOException("Not a data address");
        String data = java.net.URLDecoder.decode(url.substring(comma + 1).replace("+", "%2B"), "UTF-8");
        return url.substring(0, comma).endsWith(";base64") ? Base64.getMimeDecoder().decode(data) : data.getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }

    /* storage */

    private Object storage(Context c, Extension e, String[] api, JSONArray args) {
        String area = api[1];
        if (area.equals("managed")) {
            if (api[2].equals("get")) return new JSONObject();
            throw new Refused("This is a read-only store.");
        }
        if (!e.isScript()) need(e, "storage");
        if (!area.equals("local") && !area.equals("sync") && !area.equals("session")) throw new Refused("No such area: " + area);
        JSONObject all = e.area(area);
        Object first = args.opt(0);
        JSONObject changes = new JSONObject();
        switch (api[2]) {
            case "get" -> {
                JSONObject r = new JSONObject();
                if (first == null || first == JSONObject.NULL) {
                    for (String k : Json.names(all)) if (!k.startsWith("\u0000")) Json.put(r, k, all.opt(k));
                } else if (first instanceof JSONObject o) {
                    for (String k : Json.names(o)) Json.put(r, k, all.has(k) ? all.opt(k) : o.opt(k));
                } else for (String k : keys(first)) if (all.has(k)) Json.put(r, k, all.opt(k));
                return r;
            }
            case "getKeys" -> { return new JSONArray(Json.names(all)); }
            case "getBytesInUse" -> {
                int n = 0;
                for (String k : first == null || first == JSONObject.NULL ? Json.names(all) : keys(first)) if (all.has(k)) n += k.length() + Json.js(all.opt(k)).length();
                return n;
            }
            case "set" -> {
                if (!(first instanceof JSONObject o)) throw new Refused("Expected an object to store");
                for (String k : Json.names(o)) change(changes, all, k, o.opt(k));
            }
            case "remove" -> { for (String k : keys(first)) change(changes, all, k, null); }
            case "clear" -> { for (String k : Json.names(all)) if (!k.startsWith("\u0000")) change(changes, all, k, null); }
            case "setAccessLevel" -> {
                boolean open = Json.str(args.optJSONObject(0), "accessLevel").equals("TRUSTED_AND_UNTRUSTED_CONTEXTS");
                if (area.equals("session")) e.sessionOpen = open;
                if (area.equals("local")) e.localClosed = !open;
                return null;
            }
            default -> throw new Refused("Not supported: " + String.join(".", api));
        }
        if (changes.length() == 0) return null;
        try {
            e.saveArea(area);
        } catch (IOException x) {
            throw new Refused("It could not be stored: " + x.getMessage());
        }
        boolean open = area.equals("session") ? e.sessionOpen : !(area.equals("local") && e.localClosed);
        for (Context x : contexts(e)) {
            if (!x.page && !open) continue;
            if (x.listens.contains("storage.onChanged")) x.tell(Json.obj("ev", "storage.onChanged", "args", Json.arr(changes, area)));
            if (x.listens.contains("storage." + area + ".onChanged")) x.tell(Json.obj("ev", "storage." + area + ".onChanged", "args", Json.arr(changes, area)));
        }
        return null;
    }

    private static List<String> keys(Object v) {
        return v instanceof JSONArray a ? Json.strings(a) : List.of(String.valueOf(v));
    }

    private static void change(JSONObject changes, JSONObject all, String key, Object value) {
        Object old = all.opt(key);
        if (old == null ? value == null : value != null && Json.js(old).equals(Json.js(value))) return;
        JSONObject c = new JSONObject();
        Json.put(c, "oldValue", old);
        Json.put(c, "newValue", value);
        Json.put(changes, key, c);
        if (value == null) all.remove(key);
        else Json.put(all, key, value);
    }

    /* tabs and windows */

    private boolean sees(Extension e, Tab t) {
        return e.may("tabs") || e.mayTouch(t.id, t.url) || t.url.startsWith(e.origin);
    }

    private void grant(Extension e, Tab t) {
        if (e.may("activeTab") || e.isScript()) e.grants.put(t.id, Extension.originOf(t.url));
    }

    JSONObject tab(Extension e, Tab t) {
        boolean on = t == browser.active;
        JSONObject o = Json.obj("id", t.id, "index", browser.tabs.indexOf(t), "windowId", 1, "active", on, "highlighted", on, "selected", on, "pinned", false, "incognito", false,
                "audible", false, "autoDiscardable", true, "discarded", t.asleep(), "groupId", -1, "mutedInfo", Json.obj("muted", false),
                "status", t.loading ? "loading" : "complete", "width", t.width, "height", t.height, "lastAccessed", (double) System.currentTimeMillis());
        if (t.opener >= 0) Json.put(o, "openerTabId", t.opener);
        if (sees(e, t)) {
            Json.put(Json.put(o, "url", t.url), "title", t.title());
            if (!t.icon.isEmpty()) Json.put(o, "favIconUrl", t.icon);
        }
        return o;
    }

    private Tab tabOf(int id) {
        for (Tab t : browser.tabs) if (t.id == id) return t;
        throw new Refused("No tab with id: " + id + ".");
    }

    private Tab tabOf(Object id) {
        if (id instanceof Number n) return tabOf(n.intValue());
        if (browser.active == null) throw new Refused("No active tab.");
        return browser.active;
    }

    private String address(Extension e, String url) {
        if (url.matches("(?i)(https?|about|data|blob):.*")) return url;
        if (url.contains(":") && url.indexOf(':') < 12 && url.matches("^[a-zA-Z][a-zA-Z0-9+.-]*:.*")) throw new Refused("Cannot open " + url);
        return e.origin + "/" + url.replaceFirst("^/+", "");
    }

    private Object tabs(Context c, Extension e, String api, JSONArray args) {
        switch (api) {
            case "query" -> {
                JSONObject q = args.optJSONObject(0) == null ? new JSONObject() : args.optJSONObject(0);
                JSONArray list = new JSONArray();
                for (Tab t : browser.tabs) {
                    JSONObject x = tab(e, t);
                    boolean fits = true;
                    for (String k : Json.names(q)) {
                        Object v = q.opt(k);
                        if (v == JSONObject.NULL) continue;
                        fits &= switch (k) {
                            case "active", "highlighted", "pinned", "audible", "status", "discarded", "index", "groupId" -> String.valueOf(v).equals(String.valueOf(x.opt(k)));
                            case "windowId" -> q.optInt(k) == 1 || q.optInt(k) == -2;
                            case "url" -> x.has("url") && Match.any(v instanceof JSONArray a ? Json.strings(a) : List.of(String.valueOf(v)), t.url);
                            case "title" -> x.has("title") && t.title().matches("(?s)" + Match.globs(String.valueOf(v)));
                            case "currentWindow", "lastFocusedWindow" -> q.optBoolean(k);
                            case "muted" -> !q.optBoolean(k);
                            default -> true;
                        };
                    }
                    if (fits) list.put(x);
                }
                return list;
            }
            case "get" -> { return tab(e, tabOf(args.opt(0))); }
            case "getCurrent" -> { return c.session instanceof Tab t ? tab(e, t) : null; }
            case "create" -> {
                JSONObject o = args.optJSONObject(0) == null ? new JSONObject() : args.optJSONObject(0);
                String url = Json.str(o, "url");
                Tab t = browser.openTab(url.isEmpty() ? "about:blank" : address(e, url), o.optBoolean("active", o.optBoolean("selected", true)));
                if (o.has("openerTabId")) t.opener = o.optInt("openerTabId");
                return tab(e, t);
            }
            case "duplicate" -> { return tab(e, browser.openTab(tabOf(args.opt(0)).url, true)); }
            case "update" -> {
                boolean given = args.opt(0) instanceof Number;
                Tab t = tabOf(given ? args.opt(0) : null);
                JSONObject o = args.optJSONObject(given ? 1 : args.length() > 1 ? 1 : 0);
                if (o == null) return tab(e, t);
                String url = Json.str(o, "url");
                if (!url.isEmpty()) {
                    if (url.toLowerCase(java.util.Locale.ROOT).startsWith("javascript:")) throw new Refused("Use scripting.executeScript to run code.");
                    t.load(address(e, url));
                }
                if (o.optBoolean("active") || o.optBoolean("highlighted") || o.optBoolean("selected")) browser.activate(t);
                return tab(e, t);
            }
            case "remove" -> {
                Object x = args.opt(0);
                List<Tab> gone = new ArrayList<>();
                if (x instanceof JSONArray a) for (int i = 0; i < a.length(); i++) gone.add(tabOf(a.optInt(i)));
                else gone.add(tabOf(x));
                for (Tab t : gone) browser.closeTab(t);
                return null;
            }
            case "reload" -> {
                tabOf(args.opt(0) instanceof Number ? args.opt(0) : null).reload();
                return null;
            }
            case "goBack", "goForward" -> {
                tabOf(args.opt(0)).go(api.equals("goBack") ? -1 : 1);
                return null;
            }
            case "getZoom" -> { return 1; }
            case "setZoom", "move" -> { return null; }
            case "detectLanguage" -> { return "und"; }
            case "captureVisibleTab" -> {
                Tab t = tabOf(null);
                if (t.asleep()) throw new Refused("The tab can't be captured.");
                if (!e.hosts().contains("<all_urls>") && !e.mayTouch(t.id, t.url) && !t.url.startsWith(e.origin)) throw new Refused("Either the '<all_urls>' or 'activeTab' permission is required.");
                JSONObject o = args.optJSONObject(args.length() - 1);
                String format = Json.str(o, "format").equals("png") ? "png" : "jpeg";
                JSONObject p = Json.obj("format", format);
                if (format.equals("jpeg")) Json.put(p, "quality", o == null ? 92 : o.optInt("quality", 92));
                return browser.cdp.send(t.session, "Page.captureScreenshot", p).thenApply(r -> (Object) ("data:image/" + format + ";base64," + Base64.getEncoder().encodeToString(Session.bytes(r))));
            }
            case "sendMessage" -> {
                Tab t = tabOf(args.opt(0));
                JSONObject o = args.optJSONObject(2);
                List<Context> to = new ArrayList<>();
                for (Context x : t.contexts.values()) {
                    if (x.extension != e || x == c || o != null && o.has("frameId") && t.frameNumber(x.frame) != o.optInt("frameId")) continue;
                    to.add(x);
                }
                return message(to, args.opt(1), sender(c));
            }
            case "connect" -> {
                String key = args.optString(0);
                if (ports.containsKey(key)) return null;
                Port p = new Port(c);
                ports.put(key, p);
                List<Context> to = new ArrayList<>();
                try {
                    Tab t = tabOf(args.opt(1));
                    for (Context x : t.contexts.values()) if (x.extension == e && x != c && (args.isNull(3) || t.frameNumber(x.frame) == args.optInt(3))) to.add(x);
                } catch (Refused x) {
                    // Nobody is there, and the port says so.
                }
                connect(key, p, to, args.optString(2), sender(c));
                return null;
            }
            case "executeScript", "insertCSS", "removeCSS" -> {
                boolean given = args.opt(0) instanceof Number;
                Tab t = tabOf(given ? args.opt(0) : null);
                JSONObject o = args.optJSONObject(1) != null ? args.optJSONObject(1) : args.optJSONObject(0);
                if (o == null) throw new Refused("Nothing to run");
                JSONObject target = Json.obj("tabId", t.id, "allFrames", o.optBoolean("allFrames"));
                if (o.has("frameId")) Json.put(target, "frameIds", Json.arr(o.optInt("frameId")));
                boolean script = api.equals("executeScript");
                JSONObject call = Json.obj("target", target);
                if (o.has("file")) Json.put(call, "files", Json.arr(o.optString("file")));
                else Json.put(call, script ? "code" : "css", o.optString("code"));
                Object r = scripting(e, api, Json.arr(call));
                if (!script) return r;
                return ((CompletableFuture<?>) r).thenApply(v -> {
                    JSONArray list = new JSONArray();
                    for (JSONObject x : Json.objects((JSONArray) v)) list.put(x.opt("result"));
                    return (Object) list;
                });
            }
            default -> throw new Refused("tabs." + api + " is not supported in Blood Browser");
        }
    }

    private Object windows(Extension e, String api, JSONArray args) {
        JSONObject o = args.optJSONObject(args.length() - 1);
        switch (api) {
            case "create" -> {
                Object u = o == null ? null : o.opt("url");
                List<String> urls = u instanceof JSONArray a ? Json.strings(a) : u instanceof String s ? List.of(s) : List.of("about:blank");
                for (String x : urls) browser.openTab(address(e, x), true);
            }
            case "remove" -> throw new Refused("The window can't be closed.");
            case "get", "getCurrent", "getLastFocused", "getAll", "update" -> { }
            default -> throw new Refused("windows." + api + " is not supported in Blood Browser");
        }
        Tab t = browser.active;
        JSONObject w = Json.obj("id", 1, "focused", true, "top", 0, "left", 0, "width", t == null ? 412 : t.width, "height", t == null ? 780 : t.height,
                "incognito", false, "type", "normal", "state", "maximized", "alwaysOnTop", false);
        if (api.equals("create") || o != null && o.optBoolean("populate")) {
            JSONArray list = new JSONArray();
            for (Tab x : browser.tabs) list.put(tab(e, x));
            Json.put(w, "tabs", list);
        }
        return api.equals("getAll") ? Json.arr(w) : w;
    }

    /* Its button and panel */

    private Object action(Extension e, String api, JSONArray args) {
        JSONObject o = args.optJSONObject(0) == null ? new JSONObject() : args.optJSONObject(0);
        int tab = o.optInt("tabId", args.opt(0) instanceof Number n ? n.intValue() : -1);
        JSONObject a = e.actionManifest();
        switch (api) {
            case "getBadgeText" -> { return e.badge(tab); }
            case "getTitle" -> { return e.title(tab); }
            case "getPopup" -> { return e.popup(tab) == null ? "" : e.origin + "/" + e.popup(tab).replaceFirst("^/+", ""); }
            case "getBadgeBackgroundColor", "getBadgeTextColor" -> { return e.actionDetail(tab, api.substring(3), Json.arr(0, 0, 0, 0)); }
            case "isEnabled" -> { return !Boolean.FALSE.equals(e.actionDetail(tab, "enabled", true)); }
            case "getUserSettings" -> { return Json.obj("isOnToolbar", true); }
            case "openPopup" -> {
                String p = e.popup(browser.active == null ? -1 : browser.active.id);
                if (p == null) throw new Refused("The extension has no popup.");
                browser.showPage(e, "popup", p);
                return null;
            }
            default -> { }
        }
        if (tab != -1) tabOf(tab);
        JSONObject set = e.actions.computeIfAbsent(tab, k -> new JSONObject());
        switch (api) {
            case "setBadgeText" -> {
                if (o.isNull("text")) set.remove("text");
                else Json.put(set, "text", o.optString("text"));
            }
            case "setTitle" -> Json.put(set, "title", o.optString("title"));
            case "setPopup" -> Json.put(set, "popup", o.optString("popup").replaceFirst("^" + java.util.regex.Pattern.quote(e.origin), ""));
            case "setBadgeBackgroundColor", "setBadgeTextColor" -> Json.put(set, api.substring(3), o.opt("color"));
            case "enable" -> Json.put(set, "enabled", true);
            case "disable" -> Json.put(set, "enabled", false);
            case "setIcon" -> { }
            default -> throw new Refused("action." + api + " is not supported in Blood Browser");
        }
        browser.listener.actionChanged(e);
        return null;
    }

    private Object panel(Extension e, String api, JSONArray args, boolean sidebar) {
        JSONObject o = args.optJSONObject(0) == null ? new JSONObject() : args.optJSONObject(0);
        int tab = o.optInt("tabId", -1);
        ExtensionPage open = browser.sheet != null && browser.sheet.extension == e && browser.sheet.kind.equals("panel") ? browser.sheet : null;
        switch (api) {
            case "open", "toggle" -> {
                if (api.equals("toggle") && open != null) {
                    browser.closePage(open);
                    return null;
                }
                String p = e.panelPage(tab == -1 && browser.active != null ? browser.active.id : tab);
                if (p == null) throw new Refused("No active side panel for tabId: " + tab);
                browser.showPage(e, "panel", p);
                return null;
            }
            case "close" -> {
                if (open != null) browser.closePage(open);
                return null;
            }
            case "isOpen" -> { return open != null; }
            case "setOptions", "setPanel" -> {
                JSONObject set = e.panels.computeIfAbsent(tab, k -> new JSONObject());
                String path = sidebar ? o.optString("panel") : Json.str(o, "path");
                if (!path.isEmpty()) Json.put(set, "path", path.replaceFirst("^" + java.util.regex.Pattern.quote(e.origin), ""));
                if (o.has("enabled")) Json.put(set, "enabled", o.optBoolean("enabled"));
                return null;
            }
            case "getOptions", "getPanel" -> {
                String p = e.panelPage(tab);
                return sidebar ? (Object) (e.origin + "/" + p) : Json.obj("path", p, "enabled", p != null, "tabId", tab == -1 ? null : (Object) tab);
            }
            case "setPanelBehavior" -> {
                if (o.has("openPanelOnActionClick")) Json.put(e.state, "panelOnClick", o.optBoolean("openPanelOnActionClick"));
                e.save();
                return null;
            }
            case "getPanelBehavior" -> { return Json.obj("openPanelOnActionClick", e.state.optBoolean("panelOnClick")); }
            case "setTitle", "setIcon" -> { return null; }
            case "getTitle" -> { return e.name(); }
            default -> throw new Refused("sidePanel." + api + " is not supported in Blood Browser");
        }
    }

    /* scripting */

    private static final String CSS = """
            ((css, on) => {
              const all = (globalThis.__bloodCss ??= new Map());
              if (!on) { all.get(css)?.remove(); all.delete(css); return; }
              if (all.has(css)) return;
              const s = document.createElement("style");
              s.textContent = css;
              (document.head ?? document.documentElement).append(s);
              all.set(css, s);
            })""";

    private Object scripting(Extension e, String api, JSONArray args) {
        JSONObject o = args.optJSONObject(0);
        switch (api) {
            case "executeScript", "insertCSS", "removeCSS" -> { }
            case "registerContentScripts", "updateContentScripts", "unregisterContentScripts", "getRegisteredContentScripts" -> { return registered(e, api, args); }
            default -> throw new Refused("scripting." + api + " is not supported in Blood Browser");
        }
        JSONObject target = Json.at(o, "target");
        Tab t = tabOf(target.opt("tabId"));
        if (t.isChromium()) throw new Refused("Cannot access a page in a Chromium tab.");
        if (t.asleep()) throw new Refused("The tab is not loaded.");
        JSONArray only = target.optJSONArray("frameIds");
        boolean every = target.optBoolean("allFrames") || only != null;
        List<Frame> frames = new ArrayList<>();
        for (Frame f : t.frames.values()) {
            if (!every && !f.parent.isEmpty()) continue;
            if (only != null) {
                boolean in = false;
                for (int i = 0; i < only.length(); i++) in |= only.optInt(i) == t.frameNumber(f.id);
                if (!in) continue;
            }
            if (e.mayTouch(t.id, t.urlOf(f))) frames.add(f);
            else if (f.parent.isEmpty()) {
                throw new Refused(t.url.startsWith("http") && !t.url.startsWith("https://chromewebstore.") ? "Cannot access contents of the page. Extension manifest must request permission to access the respective host."
                        : "Cannot access a page at \"" + t.url + "\"");
            }
        }
        if (frames.isEmpty()) throw new Refused("No frame to run in.");
        StringBuilder code = new StringBuilder();
        for (String f : Json.strings(o.optJSONArray("files"))) {
            java.io.File file = e.file(f);
            if (file == null) throw new Refused("Could not load file: '" + f + "'.");
            try {
                code.append(Io.text(file)).append('\n');
            } catch (IOException x) {
                throw new Refused("Could not load file: '" + f + "'.");
            }
        }
        boolean css = !api.equals("executeScript");
        if (css) {
            String text = code + Json.str(o, "css");
            code.setLength(0);
            code.append(CSS).append('(').append(Json.js(text)).append(',').append(api.equals("insertCSS")).append(')');
        } else if (o.has("func")) {
            StringBuilder list = new StringBuilder();
            JSONArray a = o.optJSONArray("args");
            for (int i = 0; a != null && i < a.length(); i++) list.append(i == 0 ? "" : ",").append(Json.js(a.opt(i)));
            code.append('(').append(o.optString("func")).append("\n)(").append(list).append(')');
        } else code.append(Json.str(o, "code"));
        boolean own = Json.str(o, "world").equals("MAIN");
        List<CompletableFuture<JSONObject>> runs = new ArrayList<>();
        for (Frame f : frames) {
            CompletableFuture<Integer> context = own ? CompletableFuture.completedFuture(f.main) : t.world(e, f).thenApply(x -> x.id);
            JSONObject r = Json.obj("frameId", t.frameNumber(f.id), "documentId", f.id);
            runs.add(context.thenCompose(id -> t.evaluate(id, code.toString())).handle((v, x) -> {
                if (x == null) return Json.put(r, "result", v);
                Throwable y = x.getCause() == null ? x : x.getCause();
                return Json.put(r, "error", String.valueOf(y.getMessage()));
            }));
        }
        return CompletableFuture.allOf(runs.toArray(new CompletableFuture<?>[0])).thenApply(x -> {
            JSONArray list = new JSONArray();
            for (CompletableFuture<JSONObject> r : runs) list.put(r.join());
            // One frame: its failure is the call's. Among several the rest still count.
            if (runs.size() == 1 && list.optJSONObject(0).has("error")) throw new Refused(list.optJSONObject(0).optString("error"));
            return css ? JSONObject.NULL : list;
        });
    }

    private Object registered(Extension e, String api, JSONArray args) {
        Map<String, JSONObject> scripts = new LinkedHashMap<>();
        for (JSONObject s : Json.objects(e.state.optJSONArray("scripts"))) scripts.put(Json.str(s, "id"), s);
        for (JSONObject s : Json.objects(e.session.optJSONArray("\u0000scripts"))) scripts.put(Json.str(s, "id"), s);
        JSONObject filter = args.optJSONObject(0);
        List<String> ids = filter == null || !filter.has("ids") ? null : Json.strings(filter.optJSONArray("ids"));
        switch (api) {
            case "getRegisteredContentScripts" -> {
                JSONArray list = new JSONArray();
                for (JSONObject s : scripts.values()) if (ids == null || ids.contains(Json.str(s, "id"))) list.put(s);
                return list;
            }
            case "unregisterContentScripts" -> {
                if (ids == null) scripts.clear();
                else for (String id : ids) if (scripts.remove(id) == null) throw new Refused("Nonexistent script ID '" + id + "'");
            }
            default -> {
                boolean update = api.startsWith("update");
                for (JSONObject s : Json.objects(args.optJSONArray(0))) {
                    String id = Json.str(s, "id");
                    JSONObject old = scripts.get(id);
                    if (update && old == null) throw new Refused("Nonexistent script ID '" + id + "'");
                    if (!update && old != null) throw new Refused("Duplicate script ID '" + id + "'");
                    if (update) for (String k : Json.names(s)) Json.put(old, k, s.opt(k));
                    else scripts.put(id, s);
                }
            }
        }
        JSONArray kept = new JSONArray(), brief = new JSONArray();
        for (JSONObject s : scripts.values()) (s.optBoolean("persistAcrossSessions", true) ? kept : brief).put(s);
        Json.put(e.state, "scripts", kept);
        Json.put(e.session, "\u0000scripts", brief);
        e.save();
        rejoin(e);
        return null;
    }

    /* contextMenus */

    private Object menus(Extension e, String api, JSONArray args) {
        need(e, e.may("menus") ? "menus" : "contextMenus");
        switch (api) {
            case "create" -> {
                JSONObject o = args.optJSONObject(0);
                String id = o == null ? "" : o.optString("id");
                if (e.menus.containsKey(id)) throw new Refused("Cannot create item with duplicate id " + id);
                if (o != null) e.menus.put(id, o);
            }
            case "update" -> {
                JSONObject m = e.menus.get(args.optString(0)), o = args.optJSONObject(1);
                if (m == null) throw new Refused("Cannot find menu item with id " + args.optString(0));
                if (o != null) for (String k : Json.names(o)) if (!o.isNull(k)) Json.put(m, k, o.opt(k));
            }
            case "remove" -> { if (e.menus.remove(args.optString(0)) == null) throw new Refused("Cannot find menu item with id " + args.optString(0)); }
            case "removeAll" -> e.menus.clear();
            default -> throw new Refused("contextMenus." + api + " is not supported in Blood Browser");
        }
        return null;
    }

    /* alarms */

    private void alarm(Extension e, String name, JSONObject a) {
        String key = e.id + "\n" + name;
        ScheduledFuture<?> old = alarms.remove(key);
        if (old != null) old.cancel(false);
        long wait = Math.max(0, a.optLong("scheduledTime") - System.currentTimeMillis());
        alarms.put(key, browser.loop.schedule(() -> {
            alarms.remove(key);
            JSONObject told = Json.copy(a);
            double period = a.optDouble("periodInMinutes", 0);
            if (period > 0) {
                Json.put(a, "scheduledTime", (double) (System.currentTimeMillis() + (long) (period * 60000)));
                alarm(e, name, a);
            } else Json.at(e.state, "alarms").remove(name);
            e.save();
            emit(e, "alarms.onAlarm", Json.arr(told));
        }, wait, TimeUnit.MILLISECONDS));
    }

    private Object alarms(Extension e, String api, JSONArray args) {
        need(e, "alarms");
        if (!e.state.has("alarms")) Json.put(e.state, "alarms", new JSONObject());
        JSONObject all = e.state.optJSONObject("alarms");
        String name = args.isNull(0) ? "" : args.optString(0);
        switch (api) {
            case "create" -> {
                JSONObject o = args.optJSONObject(1) == null ? new JSONObject() : args.optJSONObject(1);
                double period = o.optDouble("periodInMinutes", 0);
                if (period > 0) period = Math.max(period, 0.5);
                double when = o.optDouble("when", System.currentTimeMillis() + Math.max(o.optDouble("delayInMinutes", period), 0.01) * 60000);
                JSONObject a = Json.obj("name", name, "scheduledTime", when);
                if (period > 0) Json.put(a, "periodInMinutes", period);
                Json.put(all, name, a);
                e.save();
                alarm(e, name, a);
                return null;
            }
            case "get" -> { return all.opt(name); }
            case "getAll" -> {
                JSONArray list = new JSONArray();
                for (String n : Json.names(all)) list.put(all.opt(n));
                return list;
            }
            case "clear", "clearAll" -> {
                boolean any = false;
                for (String n : api.equals("clear") ? List.of(name) : Json.names(all)) {
                    any |= all.remove(n) != null;
                    ScheduledFuture<?> f = alarms.remove(e.id + "\n" + n);
                    if (f != null) f.cancel(false);
                }
                e.save();
                return any || api.equals("clearAll");
            }
            default -> throw new Refused("alarms." + api + " is not supported in Blood Browser");
        }
    }

    /* permissions */

    private void grantAll(Extension e, List<String> list) {
        Set<String> granted = new java.util.LinkedHashSet<>(Json.strings(e.state.optJSONArray("granted")));
        granted.addAll(list);
        Json.put(e.state, "granted", new ArrayList<>(granted));
        e.save();
    }

    private Object permissions(Extension e, String api, JSONArray args) {
        JSONObject o = args.optJSONObject(0);
        List<String> names = Json.strings(o == null ? null : o.optJSONArray("permissions")), origins = Json.strings(o == null ? null : o.optJSONArray("origins"));
        List<String> asked = new ArrayList<>(names);
        asked.addAll(origins);
        boolean has = e.permissions().containsAll(names);
        for (String h : origins) has &= e.hosts().contains(h) || e.hosts().contains("<all_urls>") || e.hosts().contains("*://*/*") || !h.contains("*.") && e.mayReach(h.replace("*://", "https://").replace("*", "x"));
        switch (api) {
            case "contains" -> { return has; }
            case "getAll" -> { return Json.obj("permissions", e.permissions(), "origins", e.hosts()); }
            case "request" -> {
                if (has) return true;
                List<String> may = e.optional();
                for (String p : asked) {
                    boolean ok = may.contains(p) || e.permissions().contains(p) || e.hosts().contains(p);
                    if (!ok && p.contains("://")) ok = may.contains("<all_urls>") || may.contains("*://*/*") || Match.any(may, p.replace("*://", "https://").replace("*", "x"));
                    if (!ok) throw new Refused("Only permissions specified in the manifest may be requested.");
                }
                CompletableFuture<Object> r = new CompletableFuture<>();
                List<String> words = new ArrayList<>();
                for (String p : names) words.add(Extension.grantInWords(p));
                for (String h : origins) words.add(h.equals("<all_urls>") || h.matches("(\\*|https?)://\\*/.*") ? "Read and change your data on all websites" : "Read and change your data on " + h.replaceFirst("^[^:]*://", "").replaceFirst("/.*", ""));
                browser.listener.ask(e, words, yes -> browser.loop.execute(() -> {
                    if (yes) {
                        grantAll(e, asked);
                        emit(e, "permissions.onAdded", Json.arr(Json.obj("permissions", names, "origins", origins)));
                    }
                    r.complete(yes);
                }));
                return r;
            }
            case "remove" -> {
                List<String> granted = Json.strings(e.state.optJSONArray("granted"));
                boolean any = granted.removeAll(asked);
                Json.put(e.state, "granted", granted);
                e.save();
                if (any) emit(e, "permissions.onRemoved", Json.arr(Json.obj("permissions", names, "origins", origins)));
                return any;
            }
            default -> throw new Refused("permissions." + api + " is not supported in Blood Browser");
        }
    }

    /* cookies */

    private Object cookies(Extension e, String api, JSONArray args) {
        need(e, "cookies");
        JSONObject o = args.optJSONObject(0) == null ? new JSONObject() : args.optJSONObject(0);
        String url = Json.str(o, "url");
        if (api.equals("getAllCookieStores")) return Json.arr(Json.obj("id", "0", "tabIds", new JSONArray()));
        if (!url.isEmpty() && !e.mayReach(url)) throw new Refused("No host permissions for cookies at url: \"" + url + "\".");
        String s = browser.anySession();
        switch (api) {
            case "get", "getAll" -> {
                return browser.cdp.send(s, url.isEmpty() ? "Network.getAllCookies" : "Network.getCookies", url.isEmpty() ? new JSONObject() : Json.obj("urls", Json.arr(url))).thenApply(r -> {
                    JSONArray list = new JSONArray();
                    for (JSONObject k : Json.objects(r.optJSONArray("cookies"))) {
                        String domain = Json.str(k, "domain"), host = domain.replaceFirst("^\\.", "");
                        if (o.has("name") && !Json.str(o, "name").equals(Json.str(k, "name"))) continue;
                        String asked = Json.str(o, "domain").replaceFirst("^\\.", "");
                        if (!asked.isEmpty() && !host.equals(asked) && !host.endsWith("." + asked)) continue;
                        if (!e.mayReach((k.optBoolean("secure") ? "https://" : "http://") + host + "/") && !e.mayReach("https://" + host + "/")) continue;
                        JSONObject x = Json.obj("name", k.opt("name"), "value", k.opt("value"), "domain", domain, "hostOnly", !domain.startsWith("."), "path", k.opt("path"),
                                "secure", k.optBoolean("secure"), "httpOnly", k.optBoolean("httpOnly"), "session", k.optBoolean("session"), "storeId", "0",
                                "sameSite", switch (Json.str(k, "sameSite")) { case "None" -> "no_restriction"; case "Lax" -> "lax"; case "Strict" -> "strict"; default -> "unspecified"; });
                        if (!k.optBoolean("session")) Json.put(x, "expirationDate", k.opt("expires"));
                        if (api.equals("get")) return (Object) x;
                        list.put(x);
                    }
                    return api.equals("get") ? JSONObject.NULL : list;
                });
            }
            case "set" -> {
                JSONObject p = Json.obj("url", url, "name", Json.str(o, "name"), "value", Json.str(o, "value"));
                for (String k : new String[] {"domain", "path", "secure", "httpOnly"}) if (o.has(k)) Json.put(p, k, o.opt(k));
                if (o.has("expirationDate")) Json.put(p, "expires", o.opt("expirationDate"));
                String same = switch (Json.str(o, "sameSite")) { case "no_restriction" -> "None"; case "lax" -> "Lax"; case "strict" -> "Strict"; default -> null; };
                Json.put(p, "sameSite", same);
                return browser.cdp.send(s, "Network.setCookie", p).thenApply(r -> (Object) o);
            }
            case "remove" -> { return browser.cdp.send(s, "Network.deleteCookies", Json.obj("url", url, "name", Json.str(o, "name"))).thenApply(r -> (Object) o); }
            default -> throw new Refused("cookies." + api + " is not supported in Blood Browser");
        }
    }
}
