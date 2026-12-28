package app.bloodbrowser;

import android.annotation.SuppressLint;
import android.app.DownloadManager;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.MutableContextWrapper;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.view.View;
import android.webkit.CookieManager;
import android.webkit.URLUtil;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import java.util.ArrayList;
import java.util.List;

import app.bloodbrowser.core.Tab;

/**
 * A tab in the system's Chromium, for pages with sound and video. Scripts that ask for no
 * special functions run in it as they do in the engine; extensions can't.
 */
final class WebTab implements Tab.Outside {
    /** Asks a page whether something with sound is on. */
    private static final String PLAYING = "[...document.querySelectorAll('video,audio')].some(m=>!m.paused&&!m.ended&&!m.muted&&m.readyState>2)";
    private static final long LOOK = 2000;

    /** Chromium stops the video of a view it thinks is out of sight, so this one never says so. */
    static final class Page extends WebView {
        boolean stays;

        Page(Context c) {
            super(c);
        }

        @Override
        protected void onWindowVisibilityChanged(int visibility) {
            super.onWindowVisibilityChanged(stays ? View.VISIBLE : visibility);
        }
    }

    final Tab tab;
    final Page view;
    final MutableContextWrapper context;
    private final App app;
    private final List<Runnable> scripts = new ArrayList<>();
    private boolean loading, playing, held, ended, shown;
    private String error, icon = "";
    /** A video that fills the screen, and how to end it. */
    View full;
    private WebChromeClient.CustomViewCallback fullEnd;

    @SuppressLint("SetJavaScriptEnabled")
    WebTab(App app, Tab tab) {
        this.app = app;
        this.tab = tab;
        context = new MutableContextWrapper(app.themed());
        view = new Page(context);
        view.stays = app.settings().getBoolean("background", true);
        WebSettings s = view.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setUseWideViewPort(true);
        s.setLoadWithOverviewMode(true);
        s.setBuiltInZoomControls(true);
        s.setDisplayZoomControls(false);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        colors();
        agent();
        view.setWebViewClient(new Client());
        view.setWebChromeClient(new Chrome());
        view.setDownloadListener((url, agent, disposition, type, length) -> download(url, agent, disposition, type));
        renew(() -> tab.outside(this));
        App.MAIN.postDelayed(this::look, LOOK);
    }

    /** Tells pages whether dark is preferred. From Android 13 the view goes by its context's theme. */
    @SuppressWarnings("deprecation")
    void colors() {
        if (!shown) view.setBackgroundColor(context.getColor(R.color.surface));
        if (Build.VERSION.SDK_INT >= 33) return;
        view.getSettings().setForceDark(app.isDark() ? WebSettings.FORCE_DARK_ON : WebSettings.FORCE_DARK_OFF);
        StartScripts.darkByThePageOnly(view.getSettings());
    }

    private void agent() {
        String own = WebSettings.getDefaultUserAgent(app).replace("; wv", "").replaceFirst("Version/\\S+ ", "");
        view.getSettings().setUserAgentString(tab.isDesktop() ? own.replaceFirst("\\([^)]*\\)", "(X11; Linux x86_64)").replace(" Mobile", "") : own);
    }

    /**
     * Scripts for a WebView too old to run them before a page's own (before version 89, on phones
     * that get no updates). They run as soon as it tells of a new page, once in each.
     */
    private final List<String> late = new ArrayList<>();

    private void runLate() {
        for (int i = 0; i < late.size(); i++) {
            view.evaluateJavascript("if(!window.__bloodRan" + i + "){Object.defineProperty(window,'__bloodRan" + i + "',{value:true});\n" + late.get(i) + "\n}", null);
        }
    }

    /** Takes over the scripts that are on now. They run from the next page on. */
    void renew(Runnable then) {
        App.main(app.browser.extensions.pageScripts(), list -> {
            if (ended) return;
            for (Runnable r : scripts) r.run();
            scripts.clear();
            late.clear();
            for (String js : list) {
                Runnable remove = StartScripts.add(view, js);
                if (remove != null) scripts.add(remove);
                else late.add(js);
            }
            if (then != null) then.run();
        }, x -> { if (then != null) then.run(); });
    }

    public void load(String url) {
        App.MAIN.post(() -> {
            if (ended) return;
            agent();
            view.loadUrl(url);
        });
    }

    public void reload() {
        App.MAIN.post(() -> {
            if (ended) return;
            agent();
            view.reload();
        });
    }

    public void stop() {
        App.MAIN.post(() -> { if (!ended) view.stopLoading(); });
    }

    public void go(int steps) {
        App.MAIN.post(() -> { if (!ended) view.goBackOrForward(steps); });
    }

    void end() {
        ended = true;
        PlayService.quiet(app, this);
        view.stopLoading();
        view.destroy();
    }

    private void tell() {
        if (ended) return;
        String url = view.getUrl();
        if (url == null) return;
        tab.outsideChanged(url, view.getTitle(), icon, loading, view.canGoBack(), view.canGoForward(), error);
    }

    /* Playing on */

    /** Looks whether something plays, so that Android lets it go on when the app is left. */
    private void look() {
        if (ended) return;
        view.evaluateJavascript(PLAYING, v -> {
            if (ended || held) return;
            boolean now = "true".equals(v);
            if (now && view.stays) PlayService.playing(app, this);
            else if (playing && !now) PlayService.paused(app, this);
            playing = now;
        });
        App.MAIN.postDelayed(this::look, LOOK);
    }

    boolean isPlaying() {
        return playing && !held;
    }

    /**
     * From the notification. Pages and scripts may refuse to be paused, so this holds the whole
     * view as Android does for a hidden one, and Chromium picks up where it was.
     */
    void hold(boolean on) {
        if (ended || held == on) return;
        held = on;
        view.evaluateJavascript("document.querySelectorAll('video,audio').forEach(m=>{" + (on ? "if(!m.paused){m.__held=true;HTMLMediaElement.prototype.pause.call(m)}" : "if(m.__held){m.__held=false;m.play()}") + "})", v -> {
            if (ended) return;
            if (held) view.onPause();
        });
        if (!on) view.onResume();
        if (on) PlayService.paused(app, this);
        else PlayService.playing(app, this);
    }

    boolean leaveFull() {
        if (full == null) return false;
        WebChromeClient.CustomViewCallback end = fullEnd;
        full = null;
        fullEnd = null;
        MainActivity screen = app.relay.screen;
        if (screen != null) screen.showFull(null);
        if (end != null) end.onCustomViewHidden();
        return true;
    }

    private void download(String url, String agent, String disposition, String type) {
        MainActivity screen = app.relay.screen;
        if (!url.startsWith("http")) {
            if (screen != null) screen.toast("This can only be saved from a Blood tab");
            return;
        }
        String name = URLUtil.guessFileName(url, disposition, type);
        DownloadManager.Request r = new DownloadManager.Request(Uri.parse(url)).setMimeType(type).addRequestHeader("User-Agent", agent)
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED).setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name);
        String cookies = CookieManager.getInstance().getCookie(url);
        if (cookies != null) r.addRequestHeader("Cookie", cookies);
        app.getSystemService(DownloadManager.class).enqueue(r);
        if (screen != null) screen.toast("Saving " + name);
    }

    private final class Client extends WebViewClient {
        @Override
        public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
            // Links into other apps would leave the tab, and most ask to install one.
            String scheme = r.getUrl().getScheme();
            return !"https".equals(scheme) && !"http".equals(scheme) && !"about".equals(scheme) && !"data".equals(scheme) && !"blob".equals(scheme);
        }

        @Override
        public void onPageStarted(WebView v, String url, Bitmap favicon) {
            loading = true;
            error = null;
            icon = "";
            runLate();
            tell();
        }

        @Override
        public void onPageCommitVisible(WebView v, String url) {
            // The app's color was there for the wait. A page that names no background expects white under it.
            shown = true;
            v.setBackgroundColor(android.graphics.Color.WHITE);
            runLate();
        }

        @Override
        public void onPageFinished(WebView v, String url) {
            loading = false;
            runLate();
            v.evaluateJavascript("(document.querySelector('link[rel~=\"icon\"]')||{}).href||''", s -> {
                icon = s == null ? "" : s.replaceAll("^\"|\"$", "");
                tell();
            });
            tell();
        }

        @Override
        public void doUpdateVisitedHistory(WebView v, String url, boolean reload) {
            tell();
        }

        @Override
        public void onReceivedError(WebView v, WebResourceRequest r, WebResourceError e) {
            if (!r.isForMainFrame()) return;
            error = String.valueOf(e.getDescription());
            tell();
        }

        @Override
        public boolean onRenderProcessGone(WebView v, android.webkit.RenderProcessGoneDetail d) {
            app.dropWebTab(tab);
            MainActivity screen = app.relay.screen;
            if (screen != null) screen.tabsChanged();
            return true;
        }
    }

    private final class Chrome extends WebChromeClient {
        @Override
        public void onReceivedTitle(WebView v, String title) {
            tell();
        }

        @Override
        public void onShowCustomView(View v, CustomViewCallback end) {
            MainActivity screen = app.relay.screen;
            if (screen == null) {
                end.onCustomViewHidden();
                return;
            }
            full = v;
            fullEnd = end;
            screen.showFull(v);
        }

        @Override
        public void onHideCustomView() {
            leaveFull();
        }

        @Override
        public boolean onShowFileChooser(WebView v, ValueCallback<Uri[]> answer, FileChooserParams p) {
            MainActivity screen = app.relay.screen;
            if (screen == null) return false;
            try {
                screen.pick(p.getMode() == FileChooserParams.MODE_OPEN_MULTIPLE, uris -> answer.onReceiveValue(uris.toArray(new Uri[0])));
                return true;
            } catch (ActivityNotFoundException e) {
                return false;
            }
        }
    }
}
