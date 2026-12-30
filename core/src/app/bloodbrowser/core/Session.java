package app.bloodbrowser.core;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

/** One page of the engine: a tab, or a page of an extension that has no tab. */
public abstract class Session {
    /** A script world in a frame. Who a message is from is decided by this, never by the message. */
    static final class Context {
        final Session session;
        final int id;
        final String frame, origin;
        /** The extension it belongs to; null for a page's own world and the app's. */
        final Extension extension;
        /** An extension's own page, as opposed to its content script. */
        final boolean page;
        final Set<String> listens = new HashSet<>();
        boolean api;
        boolean live = true;

        Context(Session session, int id, String frame, String origin, Extension extension, boolean page) {
            this.session = session;
            this.id = id;
            this.frame = frame;
            this.origin = origin;
            this.extension = extension;
            this.page = page;
        }

        void tell(JSONObject m) {
            if (live) session.send("Runtime.evaluate", "contextId", id, "expression", "globalThis.__bloodIn?.(" + Json.js(m) + ")", "silent", true);
        }
    }

    static final class Frame {
        final String id, parent;
        final int number;
        String url = "";
        int main, tools;

        Frame(String id, String parent, int number) {
            this.id = id;
            this.parent = parent;
            this.number = number;
        }
    }

    /** What the screen shows of a page. Called on the browser's thread. */
    public interface Screen {
        void picture(byte[] jpeg);

        /** A field takes text now; null when none does. */
        void field(JSONObject field);

        /** A list opened that the engine draws no window for. */
        void choose(JSONObject list);
    }

    static final String TOOLS = "blood";

    final Browser browser;
    String target;
    String session;
    boolean closed;
    final Map<Integer, Context> contexts = new LinkedHashMap<>();
    final Map<String, Frame> frames = new LinkedHashMap<>();
    private final List<Runnable> waiting = new ArrayList<>();
    private final List<String> ownedFiles = new ArrayList<>();
    private int nextFrame = 1;

    Screen screen;
    int width = 412, height = 780;
    double scale = 2;
    private boolean casting, taking, again;
    private long busyUntil;

    Session(Browser browser) {
        this.browser = browser;
    }

    CompletableFuture<JSONObject> send(String method, Object... params) {
        if (session == null) {
            CompletableFuture<JSONObject> f = new CompletableFuture<>();
            f.completeExceptionally(new Cdp.Failure(method + ": the page isn't open"));
            return f;
        }
        return browser.cdp.send(session, method, params);
    }

    /** Everything a page needs before its first script runs. */
    void begin(String target, String session) {
        this.target = target;
        this.session = session;
        closed = false;
        contexts.clear();
        frames.clear();
        casting = taking = again = false;
        send("Page.enable");
        send("Runtime.enable");
        send("Fetch.enable", "patterns", Json.arr(Json.obj("urlPattern", "https://*" + Extension.HOST + "/*")));
        size();
        send("Emulation.setTouchEmulationEnabled", "enabled", true, "maxTouchPoints", 5);
        if (browser.setup.zone() != null) send("Emulation.setTimezoneOverride", "timezoneId", browser.setup.zone());
        scheme();
        send("Page.setInterceptFileChooserDialog", "enabled", true);
        send("Runtime.addBinding", "name", "__tools", "executionContextName", TOOLS);
        send("Page.addScriptToEvaluateOnNewDocument", "source", Browser.TOOLS_JS, "worldName", TOOLS);
    }

    void end() {
        closed = true;
        session = null;
        for (Context c : new ArrayList<>(contexts.values())) drop(c);
        contexts.clear();
        frames.clear();
        List<String> files = new ArrayList<>(ownedFiles);
        ownedFiles.clear();
        // Uploads may still be closing in the engine; only remove their copies once it has let go.
        if (!files.isEmpty()) {
            try {
                browser.loop.schedule(() -> deleteFiles(files), 5, TimeUnit.SECONDS);
            } catch (RejectedExecutionException e) {
                deleteFiles(files);
            }
        }
    }

    /** Temporary copies made for this page's file inputs, deleted once the page has ended. */
    public void ownFiles(List<String> files) {
        if (files.isEmpty()) return;
        Runnable add = () -> {
            if (closed) deleteFiles(files);
            else ownedFiles.addAll(files);
        };
        try {
            browser.loop.execute(add);
        } catch (RejectedExecutionException e) {
            add.run();
        }
    }

    private void deleteFiles(List<String> files) {
        Runnable clean = () -> {
            for (String path : files) {
                File f = new File(path);
                if (f.delete()) {
                    File dir = f.getParentFile();
                    if (dir != null) {
                        dir.delete();
                        File root = dir.getParentFile();
                        if (root != null) root.delete();
                    }
                }
            }
        };
        try {
            browser.io.execute(clean);
        } catch (RejectedExecutionException e) {
            clean.run();
        }
    }

    /** Tells the page which colors its reader prefers. */
    void scheme() {
        send("Emulation.setEmulatedMedia", "features", Json.arr(Json.obj("name", "prefers-color-scheme", "value", browser.dark ? "dark" : "light")));
    }

    private void size() {
        send("Emulation.setDeviceMetricsOverride", "width", width, "height", height, "deviceScaleFactor", scale, "mobile", !desktop(),
                "screenWidth", width, "screenHeight", height, "screenOrientation",
                Json.obj("type", height >= width ? "portraitPrimary" : "landscapePrimary", "angle", height >= width ? 0 : 90));
    }

    boolean desktop() {
        return false;
    }

    /* Frames and worlds */

    Frame frame(String id) {
        return frames.get(id);
    }

    Frame top() {
        for (Frame f : frames.values()) if (f.parent.isEmpty()) return f;
        return null;
    }

    int frameNumber(String id) {
        Frame f = frames.get(id);
        return f == null || f.parent.isEmpty() ? 0 : f.number;
    }

    Frame frameByNumber(int n) {
        for (Frame f : frames.values()) if (f.parent.isEmpty() ? n == 0 : f.number == n) return f;
        return null;
    }

    /** The address whose rights a frame has: about:blank and the like have their parent's. */
    String urlOf(Frame f) {
        for (int i = 0; f != null && i < 64; i++) {
            if (!f.url.isEmpty() && !f.url.startsWith("about:")) return f.url;
            f = f.parent.isEmpty() ? null : frames.get(f.parent);
        }
        return "about:blank";
    }

    private Frame seen(String id, String parent) {
        Frame f = frames.get(id);
        if (f == null) frames.put(id, f = new Frame(id, parent == null ? "" : parent, nextFrame++));
        return f;
    }

    void event(String method, JSONObject p) {
        switch (method) {
            case "Page.frameAttached" -> seen(Json.str(p, "frameId"), Json.str(p, "parentFrameId"));
            case "Page.frameDetached" -> {
                if (!Json.str(p, "reason").equals("swap")) frames.remove(Json.str(p, "frameId"));
            }
            case "Page.frameNavigated" -> {
                JSONObject f = Json.at(p, "frame");
                Frame x = seen(Json.str(f, "id"), Json.str(f, "parentId"));
                x.url = Json.str(f, "url") + Json.str(f, "urlFragment");
                navigated(x, f);
            }
            case "Page.navigatedWithinDocument" -> {
                Frame x = frames.get(Json.str(p, "frameId"));
                if (x != null) {
                    x.url = Json.str(p, "url");
                    moved(x);
                }
            }
            case "Runtime.executionContextCreated" -> created(Json.at(p, "context"));
            case "Runtime.executionContextDestroyed" -> {
                Context c = contexts.remove(p.optInt("executionContextId"));
                if (c != null) drop(c);
            }
            case "Runtime.executionContextsCleared" -> {
                List<Context> all = new ArrayList<>(contexts.values());
                contexts.clear();
                for (Context c : all) drop(c);
            }
            case "Runtime.bindingCalled" -> called(p);
            case "Fetch.requestPaused" -> paused(p);
            case "Page.screencastFrame" -> {
                send("Page.screencastFrameAck", "sessionId", p.optInt("sessionId"));
                if (System.nanoTime() > busyUntil) show(p);
            }
            case "Page.javascriptDialogOpening" -> dialog(p);
            case "Page.fileChooserOpened" -> {
                boolean many = Json.str(p, "mode").equals("selectMultiple");
                int node = p.optInt("backendNodeId");
                browser.listener.chooseFiles(this, many, files -> browser.loop.execute(() -> {
                    if (!files.isEmpty()) send("DOM.setFileInputFiles", "files", new JSONArray(files), "backendNodeId", node);
                }));
            }
            default -> { }
        }
    }

    abstract void navigated(Frame f, JSONObject details);

    void moved(Frame f) {}

    private void dialog(JSONObject p) {
        String type = Json.str(p, "type");
        browser.listener.dialog(this, type, Json.str(p, "message"), Json.str(p, "defaultPrompt"), (yes, text) -> browser.loop.execute(() ->
                send("Page.handleJavaScriptDialog", "accept", yes, "promptText", text)));
    }

    private void created(JSONObject x) {
        JSONObject aux = Json.at(x, "auxData");
        String frameId = Json.str(aux, "frameId");
        String origin = Json.str(x, "origin");
        String name = Json.str(x, "name");
        int id = x.optInt("id");
        Frame f = seen(frameId, null);
        boolean main = aux.optBoolean("isDefault");
        Extension e = main ? browser.extensions.byOrigin(origin) : browser.extensions.byWorld(name);
        Context c = new Context(this, id, frameId, origin, e, main);
        contexts.put(id, c);
        if (main) f.main = id;
        else if (name.equals(TOOLS)) f.tools = id;
        for (Runnable r : new ArrayList<>(waiting)) r.run();
    }

    private void drop(Context c) {
        c.live = false;
        Frame f = frames.get(c.frame);
        if (f != null && f.main == c.id) f.main = 0;
        if (f != null && f.tools == c.id) f.tools = 0;
        if (c.extension != null) browser.extensions.gone(c);
    }

    private void called(JSONObject p) {
        Context c = contexts.get(p.optInt("executionContextId"));
        if (c == null) return;
        JSONObject m;
        try {
            m = Json.parse(Json.str(p, "payload"));
        } catch (IllegalArgumentException e) {
            return;
        }
        if (Json.str(p, "name").equals("__tools")) {
            Frame f = frames.get(c.frame);
            if (f != null && f.tools == c.id) tool(f, m);
        } else if (c.extension != null && c.extension.enabled()) {
            browser.extensions.called(c, m);
        }
    }

    /** News from the app's own script in a page. */
    void tool(Frame f, JSONObject m) {
        switch (Json.str(m, "what")) {
            case "field" -> { if (screen != null) screen.field(Json.put(m, "frame", f.id)); }
            case "blur" -> { if (screen != null) screen.field(null); }
            case "choose" -> { if (screen != null) screen.choose(Json.put(m, "frame", f.id)); }
            default -> { }
        }
    }

    /** The world of an extension's content scripts in a frame, made when it isn't there. */
    CompletableFuture<Context> world(Extension e, Frame f) {
        for (Context c : contexts.values()) if (c.extension == e && !c.page && c.frame.equals(f.id)) return CompletableFuture.completedFuture(c);
        String name = browser.extensions.world(e);
        CompletableFuture<Context> result = new CompletableFuture<>();
        send("Runtime.addBinding", "name", "__blood", "executionContextName", name);
        send("Page.createIsolatedWorld", "frameId", f.id, "worldName", name).whenComplete((r, x) -> {
            if (x != null) {
                result.completeExceptionally(x);
                return;
            }
            int id = r.optInt("executionContextId");
            Context c = contexts.computeIfAbsent(id, n -> new Context(this, id, f.id, Extension.originOf(urlOf(f)), e, false));
            send("Runtime.evaluate", "contextId", id, "expression", browser.extensions.api(e, "content"), "silent", true);
            result.complete(c);
        });
        return result;
    }

    /** Runs an expression and gives its value; a value JSON can't hold gives null. */
    CompletableFuture<Object> evaluate(int context, String expression) {
        CompletableFuture<Object> result = new CompletableFuture<>();
        send("Runtime.evaluate", "contextId", context, "expression", expression, "returnByValue", true, "awaitPromise", true, "userGesture", true).whenComplete((r, x) -> {
            if (x != null) {
                if (String.valueOf(x.getMessage()).contains("by value")) result.complete(JSONObject.NULL);
                else result.completeExceptionally(x);
                return;
            }
            JSONObject thrown = r.optJSONObject("exceptionDetails");
            if (thrown != null) {
                String text = Json.str(Json.at(thrown, "exception"), "description");
                result.completeExceptionally(new Cdp.Failure(text.isEmpty() ? thrown.optString("text") : text.split("\n")[0]));
                return;
            }
            Object v = Json.at(r, "result").opt("value");
            result.complete(v == null ? JSONObject.NULL : v);
        });
        return result;
    }

    /** Calls one of the app's own functions in the frame that has the given id, or the top one. */
    CompletableFuture<Object> tools(String frameId, String call) {
        Frame f = frameId == null ? top() : frames.get(frameId);
        if (f == null || f.tools == 0) return CompletableFuture.completedFuture(JSONObject.NULL);
        return evaluate(f.tools, "globalThis.__bt." + call);
    }

    /* Files of extensions */

    /** Whether the app itself, not a page, sent a document to an extension's address. */
    boolean sent(Frame f, String url) {
        return false;
    }

    private void paused(JSONObject p) {
        String request = Json.str(p, "requestId");
        String url = Json.str(Json.at(p, "request"), "url");
        String type = Json.str(p, "resourceType");
        Extension e = browser.extensions.byOrigin(Extension.originOf(url));
        Frame f = frames.get(Json.str(p, "frameId"));
        String path;
        try {
            path = java.net.URI.create(url).getPath();
        } catch (IllegalArgumentException x) {
            path = "/";
        }
        String asker = "";
        if (type.equals("Document") && f != null) {
            Frame parent = f.parent.isEmpty() ? null : frames.get(f.parent);
            asker = parent != null ? urlOf(parent) : sent(f, url) ? url : urlOf(f);
        } else if (f != null) {
            asker = urlOf(f);
        }
        boolean own = e != null && Extension.originOf(asker).equals(e.origin);
        if (e == null || !e.enabled() || !own && !e.accessible(path, asker)) {
            send("Fetch.failRequest", "requestId", request, "errorReason", "BlockedByClient");
            return;
        }
        if (own && path.equals(Extension.API) && f != null) {
            api(e, f, request);
            return;
        }
        String place = path;
        boolean foreign = !own;
        browser.io.execute(() -> {
            byte[] body = null;
            String mime = mime(place);
            try {
                if (place.equals(Extension.BACKGROUND)) body = e.generatedBackground().getBytes(StandardCharsets.UTF_8);
                else {
                    File file = e.file(place);
                    if (file != null) body = Io.read(file);
                }
                if (body != null && mime.startsWith("text/html")) body = withApi(body);
                if (body != null && mime.startsWith("text/css")) body = new String(body, StandardCharsets.UTF_8).replace("__MSG_@@extension_id__", e.id).getBytes(StandardCharsets.UTF_8);
            } catch (IOException x) {
                body = null;
            }
            JSONArray headers = Json.arr(Json.obj("name", "content-type", "value", body == null ? "text/plain" : mime), Json.obj("name", "cache-control", "value", "no-store"));
            if (mime.startsWith("text/html")) headers.put(Json.obj("name", "content-security-policy", "value", e.csp()));
            if (foreign) headers.put(Json.obj("name", "access-control-allow-origin", "value", "*"));
            send("Fetch.fulfillRequest", "requestId", request, "responseCode", body == null ? 404 : 200, "responseHeaders", headers,
                    "body", body == null ? "" : Base64.getEncoder().encodeToString(body));
        });
    }

    /** An extension's page asks for its API first of all; its world must be known by then. */
    private void api(Extension e, Frame f, String request) {
        Runnable[] self = new Runnable[1];
        self[0] = () -> {
            Context c = contexts.get(f.main);
            if (c == null || c.extension != e || c.api) return;
            waiting.remove(self[0]);
            c.api = true;
            send("Runtime.addBinding", "name", "__blood", "executionContextId", c.id);
            String kind = this instanceof ExtensionPage x && x.kind.equals("background") && f.parent.isEmpty() ? "background" : "page";
            send("Fetch.fulfillRequest", "requestId", request, "responseCode", 200,
                    "responseHeaders", Json.arr(Json.obj("name", "content-type", "value", "text/javascript"), Json.obj("name", "cache-control", "value", "no-store")),
                    "body", Base64.getEncoder().encodeToString(browser.extensions.api(e, kind).getBytes(StandardCharsets.UTF_8)));
        };
        waiting.add(self[0]);
        self[0].run();
    }

    private static final java.util.regex.Pattern START = java.util.regex.Pattern.compile("^(\\s|\\uFEFF|<!--.*?-->|<!doctype[^>]*>|<html[^>]*>|<head[^>]*>)*", java.util.regex.Pattern.CASE_INSENSITIVE | java.util.regex.Pattern.DOTALL);

    static byte[] withApi(byte[] html) {
        String s = new String(html, StandardCharsets.UTF_8);
        java.util.regex.Matcher m = START.matcher(s);
        int at = m.find() ? m.end() : 0;
        return (s.substring(0, at) + "<script src=\"" + Extension.API + "\"></script>" + s.substring(at)).getBytes(StandardCharsets.UTF_8);
    }

    private static final Map<String, String> MIME = new HashMap<>();
    static {
        String[] m = {"html", "text/html; charset=utf-8", "htm", "text/html; charset=utf-8", "js", "text/javascript; charset=utf-8", "mjs", "text/javascript; charset=utf-8",
                "css", "text/css; charset=utf-8", "json", "application/json", "map", "application/json", "svg", "image/svg+xml", "png", "image/png", "jpg", "image/jpeg",
                "jpeg", "image/jpeg", "gif", "image/gif", "webp", "image/webp", "avif", "image/avif", "ico", "image/x-icon", "woff", "font/woff", "woff2", "font/woff2",
                "ttf", "font/ttf", "otf", "font/otf", "wasm", "application/wasm", "txt", "text/plain; charset=utf-8", "xml", "text/xml", "mp3", "audio/mpeg", "mp4", "video/mp4"};
        for (int i = 0; i < m.length; i += 2) MIME.put(m[i], m[i + 1]);
    }

    static String mime(String path) {
        String x = path.substring(path.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
        return MIME.getOrDefault(x, "application/octet-stream");
    }

    /* The screen */

    /** Shows this page on a screen, or stops with null. */
    public void show(Screen s) {
        browser.loop.execute(() -> {
            screen = s;
            cast();
            if (s != null) take();
        });
    }

    void cast() {
        if (session == null) return;
        if (screen != null && !casting) {
            casting = true;
            send("Page.startScreencast", "format", "jpeg", "quality", Browser.QUALITY);
        } else if (screen == null && casting) {
            casting = false;
            send("Page.stopScreencast");
        }
    }

    private void show(JSONObject answer) {
        Object b = answer.opt(Cdp.BYTES);
        byte[] picture = b instanceof byte[] x ? x : null;
        if (picture == null && !Json.str(answer, "data").isEmpty()) picture = Base64.getDecoder().decode(Json.str(answer, "data"));
        if (picture != null && screen != null) screen.picture(picture);
    }

    /** One picture after another while a finger moves: a screencast is slower than a screen. */
    private void take() {
        if (screen == null || session == null) return;
        if (taking) {
            again = true;
            return;
        }
        taking = true;
        again = false;
        send("Page.captureScreenshot", "format", "jpeg", "quality", Browser.QUALITY, "optimizeForSpeed", true).whenComplete((r, x) -> {
            taking = false;
            if (x == null) show(r);
            if (x == null && (again || System.nanoTime() < busyUntil)) take();
        });
    }

    void busy() {
        busyUntil = System.nanoTime() + 400_000_000L;
        take();
    }

    public void resize(int width, int height, double scale) {
        browser.loop.execute(() -> {
            if (width < 1 || height < 1 || width == this.width && height == this.height && scale == this.scale) return;
            this.width = width;
            this.height = height;
            this.scale = scale;
            if (session != null) {
                size();
                busy();
            }
        });
    }

    /** The whole of a page as PNG, or what's visible of it. */
    public CompletableFuture<byte[]> screenshot(boolean whole) {
        return browser.on(() -> {
            CompletableFuture<JSONObject> r = whole ? send("Page.getLayoutMetrics").thenCompose(m -> {
                JSONObject size = Json.at(m, "cssContentSize");
                return send("Page.captureScreenshot", "format", "png", "captureBeyondViewport", true,
                        "clip", Json.obj("x", 0, "y", 0, "width", size.optDouble("width", width), "height", Math.min(size.optDouble("height", height), 16000 / scale), "scale", 1));
            }) : send("Page.captureScreenshot", "format", "png");
            return r.thenApply(Session::bytes);
        });
    }

    static byte[] bytes(JSONObject r) {
        return r.opt(Cdp.BYTES) instanceof byte[] b ? b : Base64.getDecoder().decode(Json.str(r, "data"));
    }

    /* Hands */

    /** Fingers as x, y, id, x, y, id... in the page's pixels. */
    public void touch(String type, double... points) {
        JSONArray list = new JSONArray();
        for (int i = 0; i + 2 < points.length; i += 3) list.put(Json.obj("x", points[i], "y", points[i + 1], "id", (int) points[i + 2], "force", 1));
        browser.loop.execute(() -> {
            send("Input.dispatchTouchEvent", "type", type, "touchPoints", list);
            busy();
        });
    }

    /** Scrolls on after a finger has let go. */
    public void wheel(double x, double y, double dx, double dy) {
        browser.loop.execute(() -> {
            send("Input.dispatchMouseEvent", "type", "mouseWheel", "x", x, "y", y, "deltaX", dx, "deltaY", dy);
            busy();
        });
    }

    public void type(String text) {
        browser.loop.execute(() -> {
            send("Input.insertText", "text", text);
            busy();
        });
    }

    /** A key by its DOM name, such as Backspace, Enter or a. */
    public void key(String key, String code, int windows, String text, int modifiers) {
        browser.loop.execute(() -> {
            JSONObject down = Json.obj("type", text == null ? "rawKeyDown" : "keyDown", "key", key, "code", code, "windowsVirtualKeyCode", windows, "modifiers", modifiers, "text", text);
            browser.cdp.send(session, "Input.dispatchKeyEvent", down);
            send("Input.dispatchKeyEvent", "type", "keyUp", "key", key, "code", code, "windowsVirtualKeyCode", windows, "modifiers", modifiers);
            busy();
        });
    }

    /** What's under a point: link, image, text, field. */
    public CompletableFuture<JSONObject> at(double x, double y) {
        return ask(null, "at(" + x + "," + y + ")");
    }

    /** Selects the word there; answers with the selection's text and its two ends. */
    public CompletableFuture<JSONObject> selectWord(double x, double y) {
        return ask(null, "word(" + x + "," + y + ")");
    }

    /** Focuses the field at x, y and selects a word or its contents; a field with no text still answers. */
    public CompletableFuture<JSONObject> selectField(double x, double y) {
        return ask(null, "fieldAt(" + x + "," + y + ")");
    }

    public CompletableFuture<JSONObject> dragSelection(boolean end, double x, double y) {
        return ask(null, "drag(" + end + "," + x + "," + y + ")");
    }

    public CompletableFuture<JSONObject> selectAll() {
        return ask(null, "all()");
    }

    public CompletableFuture<JSONObject> selection() {
        return ask(null, "selection()");
    }

    public void clearSelection() {
        ask(null, "clear()");
    }

    public CompletableFuture<JSONObject> find(String text, boolean back) {
        return ask(null, "find(" + Json.js(text) + "," + back + ")");
    }

    /** Answers a list that {@link Screen#choose} was told of. */
    public void chosen(JSONObject list, Object value) {
        ask(Json.str(list, "frame"), "chosen(" + list.optInt("key") + "," + Json.js(value) + ")");
    }

    /** Replaces characters start to end of the field in use; n numbers the edits, and {@link Screen#field} tells which it has seen. */
    public void edit(String frame, int start, int end, String text, int n) {
        ask(frame, "range(" + start + "," + end + "," + n + ")");
        if (!text.isEmpty()) type(text);
        else if (end > start) key("Backspace", "Backspace", 8, null, 0);
    }

    /** Scrolls the field in use into what the keyboard leaves of the screen. */
    public void reveal() {
        ask(null, "reveal()");
    }

    public int width() { return width; }

    private CompletableFuture<JSONObject> ask(String frame, String call) {
        return browser.on(() -> {
            busy();
            return tools(frame, call).thenApply(v -> v instanceof JSONObject o ? o : new JSONObject());
        });
    }
}
