package app.bloodbrowser;

import android.app.Application;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

import app.bloodbrowser.core.Browser;
import app.bloodbrowser.core.Tab;

/** Holds the one browser, which outlives the screens that show it. */
public final class App extends Application {
    static final String CHANNEL = "extensions", WORKING = "working";
    static final Handler MAIN = new Handler(Looper.getMainLooper());
    /** Sites that are nothing without sound and video, which the engine doesn't play. */
    static final Set<String> VIDEO = Set.of("youtube.com", "youtu.be", "youtube-nocookie.com", "vimeo.com", "twitch.tv", "dailymotion.com", "netflix.com",
            "primevideo.com", "spotify.com", "soundcloud.com", "tiktok.com", "disneyplus.com");

    Browser browser;
    final Relay relay = new Relay();
    CompletableFuture<Void> started;
    Agent agent;

    static App of(android.content.Context c) {
        return (App) c.getApplicationContext();
    }

    @Override
    public void onCreate() {
        super.onCreate();
        NotificationManager n = getSystemService(NotificationManager.class);
        n.createNotificationChannel(new NotificationChannel(CHANNEL, "Extensions and downloads", NotificationManager.IMPORTANCE_DEFAULT));
        n.createNotificationChannel(new NotificationChannel(WORKING, "Working in the background", NotificationManager.IMPORTANCE_LOW));
        agent = new Agent(this);
    }

    SharedPreferences settings() {
        return getSharedPreferences("settings", MODE_PRIVATE);
    }

    /** Starts the engine with the first screen; later calls find it running. */
    synchronized CompletableFuture<Void> start() {
        if (started != null) return started;
        started = new CompletableFuture<>();
        new Thread(() -> {
            try {
                EngineFolder engine = EngineFolder.prepare(this);
                Browser b = new Browser(new Browser.Setup(engine.dir, "./blood", engine.env, List.of(), new File(getFilesDir(), "browser"),
                        Locale.getDefault().toLanguageTag(), engine.zone), relay);
                b.setVideo(this::isVideo);
                browser = b;
                b.start().whenComplete((v, x) -> { if (x != null) started.completeExceptionally(x); else started.complete(null); });
            } catch (Exception e) {
                started.completeExceptionally(e);
            }
        }, "start").start();
        return started;
    }

    private History history;

    History history() {
        if (history == null) history = new History(new File(getFilesDir(), "history.json"));
        return history;
    }

    /* Chromium tabs live here, so that they play on while no window is open. */

    private final Map<Tab, WebTab> webTabs = new HashMap<>();

    WebTab webTab(Tab t) {
        return webTabs.computeIfAbsent(t, x -> new WebTab(this, x));
    }

    void dropWebTab(Tab t) {
        WebTab w = webTabs.remove(t);
        if (w != null) w.end();
    }

    void keepWebTabs(List<Tab> tabs) {
        for (Tab t : new ArrayList<>(webTabs.keySet())) if (!tabs.contains(t) || !t.isChromium()) dropWebTab(t);
    }

    void renewWebTabs() {
        for (WebTab w : webTabs.values()) w.renew(null);
    }

    private boolean isVideo(String url) {
        if (!settings().getBoolean("video", true)) return false;
        String host = android.net.Uri.parse(url).getHost();
        if (host == null) return false;
        for (String v : VIDEO) if (host.equals(v) || host.endsWith("." + v)) return true;
        return false;
    }

    /** Hands a result to the main thread; a failure goes to the second taker. */
    static <T> void main(CompletableFuture<T> f, Consumer<T> done, Consumer<Throwable> failed) {
        f.whenComplete((v, x) -> MAIN.post(() -> {
            if (x == null) done.accept(v);
            else if (failed != null) failed.accept(x instanceof java.util.concurrent.CompletionException && x.getCause() != null ? x.getCause() : x);
        }));
    }
}
