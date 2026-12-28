package app.bloodbrowser.core;

import org.json.JSONObject;

import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

/** A tab. Without a page in the engine it still knows its address, and opens it when shown. */
public final class Tab extends Session {
    public final int id;
    volatile String url;
    volatile String title = "";
    volatile String icon = "";
    volatile int theme;
    volatile boolean loading, crashed, back, forward, desktop;
    volatile String error;
    int opener = -1;
    private final Set<String> allowed = new HashSet<>();
    String pending;
    boolean waking;
    private boolean committed;

    Tab(Browser browser, int id, String url) {
        super(browser);
        this.id = id;
        this.url = url;
    }

    public String url() { return url; }
    public String title() { return title.isEmpty() ? url : title; }
    public String icon() { return icon; }
    /** The page's theme color as 0xAARRGGBB, 0 without one. */
    public int theme() { return theme; }
    public boolean loading() { return loading; }
    public boolean canGoBack() { return back; }
    public boolean canGoForward() { return forward; }
    /** Why the last page didn't load; null when it did. */
    public String error() { return error; }
    public boolean crashed() { return crashed; }
    public boolean isDesktop() { return desktop; }

    @Override
    boolean desktop() {
        return desktop;
    }

    /** True for a tab whose page isn't in the engine now. */
    boolean asleep() {
        return session == null;
    }

    @Override
    void begin(String target, String session) {
        super.begin(target, session);
        crashed = waking = false;
        committed = false;
        if (desktop) agent();
        browser.extensions.join(this);
        browser.cdp.send(session, "Runtime.runIfWaitingForDebugger");
        cast();
        String go = pending;
        pending = null;
        if (go != null) load(go);
    }

    private void agent() {
        send("Emulation.setUserAgentOverride", "userAgent", desktop ? Browser.DESKTOP_AGENT : Browser.USER_AGENT);
    }

    public void navigate(String to) {
        browser.loop.execute(() -> load(to));
    }

    void load(String to) {
        error = null;
        if (session == null) {
            url = to;
            pending = to;
            browser.wake(this);
            return;
        }
        if (Extension.originOf(to).endsWith(Extension.HOST)) allowed.add(to.replaceFirst("#.*", ""));
        loading = true;
        if (!committed) url = to;
        changed();
        send("Page.navigate", "url", to).whenComplete((r, x) -> {
            String e = x != null ? x.getMessage() : Json.str(r, "errorText");
            if (e.isEmpty() || e.contains("ERR_ABORTED") || r != null && r.optBoolean("isDownload")) {
                if (!e.isEmpty()) stopped();
                return;
            }
            error = e;
            url = to;
            stopped();
        });
    }

    public void reload() {
        browser.loop.execute(() -> {
            if (session == null || error != null) load(url);
            else send("Page.reload");
        });
    }

    public void stop() {
        browser.loop.execute(() -> {
            send("Page.stopLoading");
            stopped();
        });
    }

    public void go(int steps) {
        browser.loop.execute(() -> {
            if (error != null && steps < 0 && committed) {
                error = null;
                Frame f = top();
                if (f != null) url = f.url;
                changed();
                busy();
                return;
            }
            send("Page.getNavigationHistory").thenAccept(h -> {
                int at = h.optInt("currentIndex") + steps;
                JSONObject entry = h.optJSONArray("entries") == null ? null : h.optJSONArray("entries").optJSONObject(at);
                if (entry == null) return;
                String to = Json.str(entry, "url");
                if (Extension.originOf(to).endsWith(Extension.HOST)) allowed.add(to.replaceFirst("#.*", ""));
                send("Page.navigateToHistoryEntry", "entryId", entry.optInt("id"));
            });
        });
    }

    public void setDesktop(boolean on) {
        browser.loop.execute(() -> {
            desktop = on;
            if (session == null) return;
            agent();
            int w = width;
            width = 0;
            resize(w, height, scale);
            send("Page.reload");
            changed();
        });
    }

    @Override
    public void resize(int width, int height, double scale) {
        // A desktop page is laid out wide and shown smaller.
        if (desktop && width > 0 && width < 980) {
            double by = 980.0 / width;
            super.resize(980, (int) Math.round(height * by), scale / by);
        } else super.resize(width, height, scale);
    }

    public void close() {
        browser.loop.execute(() -> browser.closeTab(this));
    }

    public void activate() {
        browser.loop.execute(() -> browser.activate(this));
    }

    @Override
    boolean sent(Frame f, String to) {
        return allowed.contains(to.replaceFirst("#.*", ""));
    }

    private void stopped() {
        loading = false;
        changed();
    }

    void changed() {
        browser.listener.tabChanged(this);
        browser.remember();
    }

    @Override
    void navigated(Frame f, JSONObject details) {
        if (f.parent.isEmpty()) {
            boolean first = !committed;
            committed = true;
            String unreachable = Json.str(details, "unreachableUrl");
            url = unreachable.isEmpty() ? f.url : unreachable;
            if (unreachable.isEmpty()) error = null;
            icon = "";
            theme = 0;
            title = "";
            loading = true;
            if (screen != null) screen.field(null);
            browser.extensions.left(this, Extension.originOf(url));
            changed();
            if (!(first && url.equals("about:blank"))) browser.extensions.tabUpdated(this, Json.obj("status", "loading", "url", url));
            history();
        }
        browser.extensions.navigation("onCommitted", this, f, Json.obj("transitionType", "link", "transitionQualifiers", new org.json.JSONArray()));
    }

    @Override
    void moved(Frame f) {
        if (f.parent.isEmpty()) {
            url = f.url;
            changed();
            browser.extensions.tabUpdated(this, Json.obj("url", url));
            history();
        }
        browser.extensions.navigation("onHistoryStateUpdated", this, f, Json.obj("transitionType", "link", "transitionQualifiers", new org.json.JSONArray()));
    }

    private void history() {
        send("Page.getNavigationHistory").thenAccept(h -> {
            int at = h.optInt("currentIndex");
            org.json.JSONArray list = h.optJSONArray("entries");
            int blank = list != null && list.length() > 0 && Json.str(list.optJSONObject(0), "url").equals("about:blank") ? 1 : 0;
            back = at > blank;
            forward = list != null && at < list.length() - 1;
            changed();
        });
    }

    @Override
    void event(String method, JSONObject p) {
        super.event(method, p);
        switch (method) {
            case "Page.frameStartedLoading" -> {
                Frame f = frame(Json.str(p, "frameId"));
                if (f != null && f.parent.isEmpty() && committed && !loading) {
                    loading = true;
                    changed();
                }
            }
            case "Page.domContentEventFired" -> {
                Frame f = top();
                if (f != null) browser.extensions.navigation("onDOMContentLoaded", this, f, null);
            }
            case "Page.frameStoppedLoading" -> {
                Frame f = frame(Json.str(p, "frameId"));
                if (f == null) return;
                browser.extensions.navigation("onCompleted", this, f, null);
                if (!f.parent.isEmpty()) return;
                boolean was = loading;
                stopped();
                if (was && committed) browser.extensions.tabUpdated(this, Json.obj("status", "complete"));
            }
            case "Inspector.targetCrashed" -> browser.crashed(this);
            default -> { }
        }
    }

    void titled(String t) {
        if (t.equals(title) || t.equals(url)) return;
        title = t;
        changed();
        browser.extensions.tabUpdated(this, Json.obj("title", t));
    }

    @Override
    void tool(Frame f, JSONObject m) {
        super.tool(f, m);
        if (!f.parent.isEmpty()) return;
        if (m.has("title")) titled(Json.str(m, "title"));
        if (Json.str(m, "what").equals("page")) {
            icon = Json.str(m, "icon");
            theme = m.optInt("theme");
            changed();
        }
    }

    /** The page for reading: markdown, text, html or its links. */
    public CompletableFuture<String> read(String how) {
        return browser.on(() -> tools(null, "read(" + Json.js(how) + ")").thenApply(v -> v instanceof String s ? s : ""));
    }

    public CompletableFuture<byte[]> pdf() {
        return browser.on(() -> send("Page.printToPDF", "printBackground", true, "preferCSSPageSize", true).thenApply(Session::bytes));
    }
}
