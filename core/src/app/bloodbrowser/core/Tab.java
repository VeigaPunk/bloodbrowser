package app.bloodbrowser.core;

import org.json.JSONObject;

import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

/** A tab. Without a page in the engine it still knows its address, and opens it when shown. */
public final class Tab extends Session {
    /** A tab's page outside the engine: the system's Chromium, for what the engine can't play. */
    public interface Outside {
        void load(String url);

        void reload();

        void stop();

        void go(int steps);
    }

    public final int id;
    volatile String url;
    volatile String title = "";
    volatile String icon = "";
    volatile int theme;
    volatile boolean loading, crashed, back, forward, desktop;
    volatile String error;
    int opener = -1;
    private volatile boolean chromium;
    private Outside outside;
    private final Set<String> allowed = new HashSet<>();
    String pending;
    boolean waking;
    private boolean committed;
    private volatile int viewWidth = 412, viewHeight = 780;
    private volatile double viewScale = 2;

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
    /** Shown by the system's Chromium instead of the engine. */
    public boolean isChromium() { return chromium; }

    @Override
    boolean desktop() {
        return desktop;
    }

    /** True for a tab whose page isn't in the engine now. */
    boolean asleep() {
        return session == null;
    }

    /** Moves the tab to the other browser at the same address. */
    public void setChromium(boolean on) {
        browser.loop.execute(() -> move(on, url));
    }

    void move(boolean on, String to) {
        if (on == chromium) {
            load(to);
            return;
        }
        error = null;
        icon = "";
        theme = 0;
        loading = back = forward = false;
        if (on) browser.release(this);
        chromium = on;
        outside = null;
        url = to;
        if (on) browser.listener.tabsChanged();
        load(to);
        if (!on) browser.listener.tabsChanged();
    }

    void recall(boolean on) {
        chromium = on;
    }

    /** The view that shows a Chromium tab takes over; it's told where to go. */
    public void outside(Outside view) {
        browser.loop.execute(() -> {
            outside = view;
            if (view != null && chromium) view.load(url);
        });
    }

    /** News of the page in that view. */
    public void outsideChanged(String url, String title, String icon, boolean loading, boolean back, boolean forward, String error) {
        browser.loop.execute(() -> {
            if (!chromium) return;
            boolean went = !url.equals(this.url), done = this.loading && !loading;
            this.url = url;
            this.title = title == null || title.equals(url) ? "" : title;
            this.icon = icon == null ? "" : icon;
            this.loading = loading;
            this.back = back;
            this.forward = forward;
            this.error = error;
            changed();
            if (went) browser.extensions.tabUpdated(this, Json.obj("status", "loading", "url", url));
            if (done) browser.extensions.tabUpdated(this, Json.obj("status", "complete"));
        });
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
        if (!chromium && browser.plays(to)) {
            move(true, to);
            return;
        }
        if (chromium) {
            url = to;
            loading = true;
            if (outside != null) outside.load(to);
            changed();
            return;
        }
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
            if (chromium && outside != null) outside.reload();
            else if (session == null || error != null) load(url);
            else send("Page.reload");
        });
    }

    public void stop() {
        browser.loop.execute(() -> {
            if (chromium) {
                if (outside != null) outside.stop();
                return;
            }
            send("Page.stopLoading");
            stopped();
        });
    }

    public void go(int steps) {
        browser.loop.execute(() -> {
            if (chromium) {
                if (outside != null) outside.go(steps);
                return;
            }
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
            if (session == null) {
                changed();
                if (chromium && outside != null) outside.reload();
                return;
            }
            agent();
            width = 0;
            resize(viewWidth, viewHeight, viewScale);
            send("Page.reload");
            changed();
        });
    }

    @Override
    public void resize(int width, int height, double scale) {
        if (width > 0 && height > 0) {
            viewWidth = width;
            viewHeight = height;
            viewScale = scale;
        }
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
            if (browser.plays(url)) {
                String to = url;
                browser.loop.execute(() -> move(true, to));
                return;
            }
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
        if (how.equals("markdown")) return read("html").thenCompose(html -> browser.work(() -> markdown(html)));
        return browser.on(() -> tools(null, "read(" + Json.js(how) + ")").thenApply(v -> v instanceof String s ? s : ""));
    }

    /** The engine writes Markdown of a file, so the page as it is now becomes one. */
    private String markdown(String html) throws java.io.IOException {
        java.io.File f = java.io.File.createTempFile("page", ".html", browser.setup.data());
        try {
            Io.write(f, ("<!doctype html><meta charset=utf-8><base href=\"" + Extension.attribute(url) + "\">" + html).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            java.util.List<String> args = new java.util.ArrayList<>(java.util.List.of("markdown", "--no-js", f.toURI().toString().replaceFirst("^file:/+", "file:///")));
            for (String kind : new String[] {"image", "font", "script", "media", "style"}) args.addAll(java.util.List.of("--block", kind));
            return Engine.run(browser.setup.dir(), browser.setup.program(), args, browser.setup.env(), new java.io.File(browser.setup.data(), "tool.log"));
        } finally {
            Io.delete(f);
        }
    }

    public CompletableFuture<byte[]> pdf() {
        return browser.on(() -> send("Page.printToPDF", "printBackground", true, "preferCSSPageSize", true).thenApply(Session::bytes));
    }
}
