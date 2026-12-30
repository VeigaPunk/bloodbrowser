package app.bloodbrowser.core;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * A browser around one engine process: its tabs, and the extensions that run beside them.
 * Everything happens on one thread, {@link #loop}, which never waits; public methods may be
 * called from any thread, and the listener is called on the loop.
 */
public final class Browser {
    public static final String VERSION = "0.1.1";
    static final int QUALITY = 82;
    static final String USER_AGENT = "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/151.0.0.0 Mobile Safari/537.36 blood-browser/0.1";
    static final String DESKTOP_AGENT = "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/151.0.0.0 Safari/537.36 blood-browser/0.1";
    static final String API_JS = Io.resource("api.js");
    static final String CONTENT_JS = Io.resource("content.js");
    static final String TOOLS_JS = Io.resource("tools.js");

    /** What the app's screens hear. */
    public interface Listener {
        void tabsChanged();

        void tabChanged(Tab tab);

        /** A popup or a panel opened, or with null the open one closed. */
        void pageShown(ExtensionPage page);

        void extensionsChanged();

        /** An extension's badge or title changed. */
        void actionChanged(Extension extension);

        /** An extension or a script wants more than it has. */
        void ask(Extension extension, List<String> wants, Consumer<Boolean> answer);

        /** A notification; without a title it goes away. */
        void notify(Extension extension, String id, String title, String text);

        /** alert, confirm, prompt or beforeunload. */
        void dialog(Session page, String type, String message, String text, BiConsumer<Boolean, String> answer);

        void chooseFiles(Session page, boolean several, Consumer<List<String>> answer);

        /** A file arrived in the downloads folder, or failed when null. */
        void downloaded(String name, File file);

        void copy(String text);

        /** The engine ended by itself and was started again. */
        void restarted();
    }

    /** How to start an engine: where it is and what it needs. */
    public record Setup(File dir, String program, Map<String, String> env, List<String> args, File data, String lang, String zone) {}

    final Setup setup;
    final Listener listener;
    final String lang;
    final ScheduledThreadPoolExecutor loop;
    final ExecutorService io;
    public final Extensions extensions;
    final List<Tab> tabs = new ArrayList<>();
    private volatile List<Tab> snapshot = List.of();
    Tab active;
    ExtensionPage sheet;
    Cdp cdp;
    boolean started;

    private final Map<String, Session> sessions = new HashMap<>();
    private final List<ExtensionPage> pages = new ArrayList<>();
    private final Map<String, String> strangers = new HashMap<>();
    private final Map<String, Session> expected = new HashMap<>();
    private final Map<String, String> files = new HashMap<>();
    private final File downloads;
    private int opening;
    private int nextTab = 1;
    private Process process;
    private Socks socks;
    private boolean closing, stopping, remembering;
    private int falls;
    private int width = 412, height = 780;
    private double scale = 2;

    public Browser(Setup setup, Listener listener) {
        this.setup = setup;
        this.listener = listener;
        lang = setup.lang;
        downloads = new File(setup.data, "downloads");
        loop = new ScheduledThreadPoolExecutor(1, r -> {
            Thread t = new Thread(r, "blood-loop");
            t.setDaemon(true);
            return t;
        });
        loop.setRemoveOnCancelPolicy(true);
        io = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "blood-io");
            t.setDaemon(true);
            return t;
        });
        extensions = new Extensions(this, new Installer(new File(setup.data, "extensions"), lang));
    }

    /** Starts the engine and brings back the tabs of the last time. */
    public CompletableFuture<Void> start() {
        CompletableFuture<Void> result = new CompletableFuture<>();
        try {
            loop.execute(() -> {
                if (closing) {
                    result.completeExceptionally(new IOException("The browser is closed"));
                    return;
                }
                try {
                    Io.delete(downloads);
                    if (!downloads.mkdirs() && !downloads.isDirectory()) throw new IOException("Cannot create " + downloads);
                    socks = new Socks();
                    recall();
                    launch();
                } catch (Exception e) {
                    failStart(result, e);
                    return;
                }
                CompletableFuture<JSONObject> version = cdp.send(null, "Browser.getVersion");
                ScheduledFuture<?> timeout = loop.schedule(() -> failStart(result, new IOException("The engine did not start in time")), 30, TimeUnit.SECONDS);
                version.whenComplete((v, x) -> {
                    timeout.cancel(false);
                    if (x != null) {
                        failStart(result, x);
                        return;
                    }
                    if (closing || result.isDone()) return;
                    started = true;
                    result.complete(null);
                    listener.tabsChanged();
                    listener.extensionsChanged();
                });
            });
        } catch (RejectedExecutionException e) {
            result.completeExceptionally(e);
        }
        return result;
    }

    /** On the loop: a start that failed must not bring the engine back or leave its threads running. */
    private void failStart(CompletableFuture<Void> result, Throwable x) {
        if (result.isDone()) return;
        closing = true;
        result.completeExceptionally(x);
        stop();
    }

    private void launch() throws IOException {
        File profile = new File(setup.data, "profile");
        if (!profile.isDirectory() && !profile.mkdirs()) throw new IOException("Cannot create " + profile);
        List<String> args = new ArrayList<>(List.of("--remote-debugging-pipe", "--no-startup-window", "--user-data-dir=" + profile, "--user-agent=" + USER_AGENT,
                "--lang=" + lang, "--proxy-server=" + socks.url()));
        args.addAll(setup.args);
        process = Engine.pipe(setup.dir, setup.program, args, setup.env, new File(setup.data, "engine.log"));
        Process mine = process;
        cdp = new Cdp(process.getInputStream(), process.getOutputStream(), loop);
        cdp.start(this::event, () -> { if (process == mine) ended(); });
        cdp.send(null, "Target.setAutoAttach", "autoAttach", true, "waitForDebuggerOnStart", true, "flatten", true);
        cdp.send(null, "Browser.setDownloadBehavior", "behavior", "allowAndName", "downloadPath", downloads.getPath(), "eventsEnabled", true);
        extensions.startAll();
        if (active != null) wake(active);
    }

    /** The engine is gone. Tabs keep their addresses, so a new one can go on. */
    private void ended() {
        for (Session s : new ArrayList<>(sessions.values())) s.end();
        sessions.clear();
        strangers.clear();
        expected.clear();
        pages.clear();
        opening = 0;
        if (sheet != null) {
            sheet = null;
            listener.pageShown(null);
        }
        if (closing) return;
        for (Tab t : tabs) {
            t.loading = false;
            t.pending = t.url;
        }
        // Not at once for ever: one that can't run would spin.
        loop.schedule(() -> {
            if (closing) return;
            try {
                launch();
                listener.restarted();
            } catch (IOException e) {
                ended();
            }
        }, Math.min(30000, 200L << Math.min(falls++, 8)), TimeUnit.MILLISECONDS);
    }

    public void stop() {
        try {
            loop.execute(() -> {
                closing = true;
                if (stopping) return;
                stopping = true;
                try {
                    write();
                    if (cdp != null) cdp.send(null, "Browser.close");
                } catch (RuntimeException e) {
                    // Cleaned up below anyway.
                }
                loop.schedule(() -> {
                    if (process != null) process.destroy();
                    try {
                        if (socks != null) socks.close();
                    } catch (IOException e) {
                        // The process ends anyway.
                    }
                    loop.shutdown();
                    io.shutdown();
                }, 500, TimeUnit.MILLISECONDS);
            });
        } catch (RejectedExecutionException e) {
            // Already stopped.
        }
    }

    <T> CompletableFuture<T> on(Supplier<CompletableFuture<T>> work) {
        CompletableFuture<T> result = new CompletableFuture<>();
        loop.execute(() -> {
            try {
                work.get().whenComplete((v, x) -> { if (x != null) result.completeExceptionally(x); else result.complete(v); });
            } catch (RuntimeException e) {
                result.completeExceptionally(e);
            }
        });
        return result;
    }

    /** Work that waits for the network or the disk. */
    <T> CompletableFuture<T> work(Callable<T> work) {
        CompletableFuture<T> result = new CompletableFuture<>();
        io.execute(() -> {
            try {
                result.complete(work.call());
            } catch (Exception e) {
                result.completeExceptionally(e);
            }
        });
        return result;
    }

    /* Pages of the engine */

    private void event(String session, String method, JSONObject p) {
        if (!session.isEmpty()) {
            Session s = sessions.get(session);
            if (s != null) s.event(method, p);
            return;
        }
        switch (method) {
            case "Target.attachedToTarget" -> {
                JSONObject info = Json.at(p, "targetInfo");
                String id = Json.str(p, "sessionId"), target = Json.str(info, "targetId");
                if (!Json.str(info, "type").equals("page")) {
                    cdp.send(id, "Runtime.runIfWaitingForDebugger");
                    return;
                }
                Session s = expected.remove(target);
                if (s != null) begin(s, target, id);
                else if (opening > 0 && !info.has("openerId")) strangers.put(target, id);
                else adopt(target, id, info);
            }
            case "Target.detachedFromTarget" -> {
                Session s = sessions.remove(Json.str(p, "sessionId"));
                if (s != null && !s.closed) {
                    s.end();
                    if (s instanceof Tab t && tabs.contains(t)) forget(t);
                    else if (s instanceof ExtensionPage x) dropPage(x);
                }
            }
            case "Browser.downloadWillBegin" -> files.put(Json.str(p, "guid"), Json.str(p, "suggestedFilename"));
            case "Browser.downloadProgress" -> {
                String state = Json.str(p, "state"), guid = Json.str(p, "guid");
                if (state.equals("inProgress")) return;
                String name = files.remove(guid);
                File f = new File(downloads, guid);
                listener.downloaded(name == null || name.isEmpty() ? "download" : name, state.equals("completed") && f.isFile() ? f : null);
            }
            default -> { }
        }
    }

    private void begin(Session s, String target, String id) {
        sessions.put(id, s);
        s.width = width;
        s.height = height;
        s.scale = scale;
        s.begin(target, id);
    }

    /** A page the engine opened itself: window.open or a link for a new window. */
    private void adopt(String target, String id, JSONObject info) {
        Tab t = new Tab(this, nextTab++, "about:blank");
        for (Tab o : tabs) if (Json.str(info, "openerId").equals(o.target)) t.opener = o.id;
        int at = active == null ? tabs.size() : tabs.indexOf(active) + 1;
        tabs.add(at, t);
        snapshot = List.copyOf(tabs);
        begin(t, target, id);
        extensions.tabCreated(t);
        activate(t);
    }

    void open(Session s) {
        if (s instanceof ExtensionPage p && !pages.contains(p)) pages.add(p);
        opening++;
        cdp.send(null, "Target.createTarget", "url", "about:blank", "width", width, "height", height).whenComplete((r, x) -> {
            opening--;
            String target = r == null ? "" : Json.str(r, "targetId");
            String id = strangers.remove(target);
            boolean wanted = s instanceof Tab t ? tabs.contains(t) && t.session == null : pages.contains(s);
            if (x != null) {
                if (s instanceof Tab t) {
                    t.error = "The engine can't open another page";
                    t.loading = false;
                    t.changed();
                }
            } else if (!wanted) cdp.send(null, "Target.closeTarget", "targetId", target);
            else if (id != null) begin(s, target, id);
            else expected.put(target, s);
            if (opening == 0) {
                Map<String, String> rest = new HashMap<>(strangers);
                strangers.clear();
                for (Map.Entry<String, String> e : rest.entrySet()) adopt(e.getKey(), e.getValue(), new JSONObject());
            }
        });
    }

    List<Session> sessions() {
        List<Session> list = new ArrayList<>(tabs);
        list.addAll(pages);
        return list;
    }

    /** A session for what isn't about one page, such as cookies. */
    String anySession() {
        for (Session s : sessions()) if (s.session != null) return s.session;
        throw new Cdp.Failure("No page is open");
    }

    /* Tabs */

    public List<Tab> tabs() {
        return snapshot;
    }

    public CompletableFuture<Tab> active() {
        return on(() -> CompletableFuture.completedFuture(active));
    }

    public CompletableFuture<Tab> open(String url, boolean front) {
        return on(() -> CompletableFuture.completedFuture(openTab(url, front)));
    }

    Tab openTab(String url, boolean front) {
        Tab t = new Tab(this, nextTab++, url);
        int at = active == null ? tabs.size() : tabs.indexOf(active) + 1;
        if (active != null) t.opener = active.id;
        tabs.add(at, t);
        snapshot = List.copyOf(tabs);
        extensions.tabCreated(t);
        t.load(url);
        if (front || active == null) activate(t);
        else listener.tabsChanged();
        remember();
        return t;
    }

    private volatile Predicate<String> video = u -> false;

    /** Which addresses go to Chromium tabs by themselves. Without this none do. */
    public void setVideo(Predicate<String> sites) {
        video = sites;
    }

    boolean plays(String url) {
        return url.startsWith("http") && video.test(url);
    }

    /** Closes the engine's page of a tab that goes on elsewhere. */
    void release(Tab t) {
        if (t.asleep()) return;
        String target = t.target;
        sessions.remove(t.session);
        t.end();
        cdp.send(null, "Target.closeTarget", "targetId", target);
    }

    /** Gives a sleeping tab a page. */
    void wake(Tab t) {
        if (t.isChromium()) return;
        if (cdp == null || t.session != null || expected.containsValue(t)) return;
        if (t.pending == null) t.pending = t.url;
        if (t.waking) return;
        t.waking = true;
        open(t);
    }

    void activate(Tab t) {
        if (!tabs.contains(t)) return;
        boolean changed = active != t;
        active = t;
        if (t.asleep()) wake(t);
        else cdp.send(t.session, "Page.bringToFront", new JSONObject());
        if (changed) extensions.tabActivated(t);
        listener.tabsChanged();
        remember();
    }

    void closeTab(Tab t) {
        if (!tabs.contains(t)) return;
        String target = t.target;
        boolean open = !t.asleep();
        if (open) sessions.remove(t.session);
        t.end();
        forget(t);
        if (open) cdp.send(null, "Target.closeTarget", "targetId", target);
    }

    private void forget(Tab t) {
        int at = tabs.indexOf(t);
        tabs.remove(t);
        snapshot = List.copyOf(tabs);
        extensions.tabRemoved(t);
        if (active == t) {
            active = null;
            Tab next = null;
            for (Tab o : tabs) if (o.id == t.opener) next = o;
            if (next == null && !tabs.isEmpty()) next = tabs.get(Math.min(at, tabs.size() - 1));
            if (next != null) activate(next);
        }
        listener.tabsChanged();
        remember();
    }

    void crashed(Tab t) {
        sessions.remove(t.session);
        cdp.send(null, "Target.closeTarget", "targetId", t.target);
        t.end();
        t.crashed = true;
        t.loading = false;
        t.error = "This page stopped working";
        t.changed();
    }

    volatile boolean dark;

    /** Whether pages are told that their reader prefers dark colors. */
    public void setDark(boolean on) {
        loop.execute(() -> {
            if (dark == on) return;
            dark = on;
            for (Session s : new ArrayList<>(sessions.values())) {
                s.scheme();
                s.busy();
            }
        });
    }

    /** The size every page is laid out for, in CSS pixels, and device pixels to each. */
    public void resize(int width, int height, double scale) {
        loop.execute(() -> {
            this.width = width;
            this.height = height;
            this.scale = scale;
            for (Tab t : tabs) t.resize(width, height, scale);
        });
    }

    /* Pages of extensions */

    void showPage(Extension e, String kind, String page) {
        if (sheet != null && sheet.extension == e && sheet.kind.equals(kind) && kind.equals("panel")) return;
        if (sheet != null) closePage(sheet);
        sheet = new ExtensionPage(this, e, kind, page);
        open(sheet);
        listener.pageShown(sheet);
    }

    void closePage(ExtensionPage p) {
        if (!pages.contains(p)) return;
        String target = p.target;
        boolean open = p.session != null;
        if (open) sessions.remove(p.session);
        p.end();
        dropPage(p);
        if (open) cdp.send(null, "Target.closeTarget", "targetId", target);
    }

    private void dropPage(ExtensionPage p) {
        pages.remove(p);
        if (sheet == p) {
            sheet = null;
            listener.pageShown(null);
        }
    }

    /* Files */

    File downloadTarget() throws IOException {
        if (!downloads.isDirectory() && !downloads.mkdirs() && !downloads.isDirectory()) throw new IOException("Cannot create " + downloads);
        return new File(downloads, java.util.UUID.randomUUID().toString());
    }

    String saved(String name, byte[] bytes) throws IOException {
        File f = downloadTarget();
        Io.write(f, bytes);
        return saved(name, f);
    }

    String saved(String name, File file) throws IOException {
        if (!file.isFile()) throw new IOException("The download did not finish");
        String safe = name.replaceFirst(".*[/\\\\]", "").replaceAll("[\\p{Cntrl}:*?\"<>|]", "_");
        listener.downloaded(safe.isEmpty() ? "download" : safe, file);
        return file.getName();
    }

    public CompletableFuture<Void> clearData() {
        return clearData(List.of());
    }

    public CompletableFuture<Void> clearData(List<String> urls) {
        return on(() -> {
            Set<String> origins = new TreeSet<>();
            for (Tab t : tabs) if (t.url.startsWith("http://") || t.url.startsWith("https://")) origins.add(Extension.originOf(t.url));
            for (String url : urls) if (url != null && (url.startsWith("http://") || url.startsWith("https://"))) origins.add(Extension.originOf(url));
            List<CompletableFuture<JSONObject>> all = new ArrayList<>();
            all.add(cdp.send(null, "Storage.clearCookies"));
            String pageSession = sessions.isEmpty() ? null : sessions.keySet().iterator().next();
            all.add(cdp.send(pageSession, "Network.clearBrowserCache").exceptionally(x -> null));
            // The engine answers this on a page only: a site's own tab where there is one, otherwise any page.
            for (String origin : origins) {
                if (origin.endsWith(Extension.HOST)) continue;
                Tab own = null;
                for (Tab t : tabs) if (!t.asleep() && Extension.originOf(t.url).equals(origin)) own = t;
                CompletableFuture<JSONObject> clear = own != null ? own.send("Storage.clearDataForOrigin", "origin", origin, "storageTypes", "all")
                        : pageSession != null ? cdp.send(pageSession, "Storage.clearDataForOrigin", "origin", origin, "storageTypes", "all") : null;
                if (clear != null) all.add(clear.exceptionally(x -> null));
            }
            return CompletableFuture.allOf(all.toArray(new CompletableFuture<?>[0])).thenApply(x -> null);
        });
    }

    /** Keeps the open tabs' addresses for the next start, a little later. */
    void remember() {
        if (remembering) return;
        remembering = true;
        loop.schedule(() -> {
            remembering = false;
            write();
        }, 1, TimeUnit.SECONDS);
    }

    private void write() {
        JSONArray list = new JSONArray();
        for (Tab t : tabs) if (!t.url.startsWith("about:")) list.put(Json.obj("url", t.url, "title", t.title, "icon", t.icon, "desktop", t.desktop, "active", t == active, "chromium", t.isChromium()));
        byte[] bytes = Json.obj("tabs", list).toString().getBytes(StandardCharsets.UTF_8);
        try {
            Io.write(new File(setup.data, "tabs.json"), bytes);
        } catch (IOException e) {
            // The next change tries again.
        }
    }

    private void recall() {
        try {
            for (JSONObject o : Json.objects(Json.parse(Io.text(new File(setup.data, "tabs.json"))).optJSONArray("tabs"))) {
                Tab t = new Tab(this, nextTab++, Json.str(o, "url"));
                t.title = Json.str(o, "title");
                t.icon = Json.str(o, "icon");
                t.desktop = o.optBoolean("desktop");
                t.recall(o.optBoolean("chromium"));
                tabs.add(t);
                if (o.optBoolean("active")) active = t;
            }
        } catch (IOException | IllegalArgumentException e) {
            // The first start.
        }
        snapshot = List.copyOf(tabs);
    }
}
