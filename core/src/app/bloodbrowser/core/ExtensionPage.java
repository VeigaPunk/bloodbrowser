package app.bloodbrowser.core;

import org.json.JSONObject;

import java.net.URI;

/** A page of an extension outside the tabs: background, popup, panel or offscreen document. */
public final class ExtensionPage extends Session {
    public final Extension extension;
    public final String kind;
    final String url;
    boolean loaded;

    ExtensionPage(Browser browser, Extension extension, String kind, String page) {
        super(browser);
        this.extension = extension;
        this.kind = kind;
        String u;
        try {
            u = URI.create(extension.origin + "/").resolve(page.replaceFirst("^/+", "/")).toString();
        } catch (IllegalArgumentException e) {
            u = extension.origin + "/";
        }
        url = u;
    }

    public boolean isPopup() {
        return kind.equals("popup");
    }

    @Override
    void begin(String target, String session) {
        super.begin(target, session);
        browser.cdp.send(session, "Runtime.runIfWaitingForDebugger");
        send("Page.navigate", "url", url);
        cast();
    }

    @Override
    boolean sent(Frame f, String to) {
        return Extension.originOf(to).equals(extension.origin);
    }

    @Override
    void navigated(Frame f, JSONObject details) {
        // A popup or a panel shows its extension's pages only.
        if (f.parent.isEmpty() && f.url.startsWith("http") && !Extension.originOf(f.url).equals(extension.origin)) {
            String away = f.url;
            browser.openTab(away, true);
            close();
        }
    }

    @Override
    void event(String method, JSONObject p) {
        super.event(method, p);
        if (method.equals("Page.loadEventFired")) {
            loaded = true;
            if (screen != null) busy();
        }
    }

    /** How tall the page would like to be, for a popup's sheet. */
    public java.util.concurrent.CompletableFuture<JSONObject> size() {
        return browser.on(() -> tools(null, "size()").thenApply(v -> v instanceof JSONObject o ? o : new JSONObject()));
    }

    public void close() {
        browser.loop.execute(() -> browser.closePage(this));
    }
}
