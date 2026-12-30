package app.bloodbrowser;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.DatePickerDialog;
import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.TimePickerDialog;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.Insets;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.webkit.MimeTypeMap;
import android.widget.ArrayAdapter;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

import app.bloodbrowser.core.Browser;
import app.bloodbrowser.core.Extension;
import app.bloodbrowser.core.ExtensionPage;
import app.bloodbrowser.core.Installer;
import app.bloodbrowser.core.Session;
import app.bloodbrowser.core.Tab;

/** The browser's window: a page, and under it within a thumb's reach everything to handle it. */
public final class MainActivity extends Activity implements PageView.Host {
    private static final int PICK = 1, NOTIFY = 2;

    App app;
    Browser browser;
    Tab tab;
    FrameLayout root;
    private FrameLayout stage;
    PageView page;
    private View start, failed;
    private WebTab web;
    private LinearLayout column, bar, finder;
    private Progress progress;
    private TextView address, count, badge, offer;
    private ImageView lock;
    private ImageButton again;
    private Omnibox omnibox;
    private View note;
    Selecting selecting;
    private ExtensionPage shownPage;
    private Sheet pageSheet;
    private View full;
    private boolean keyboard;
    private Consumer<List<Uri>> picked;

    @Override
    protected void attachBaseContext(Context base) {
        super.attachBaseContext(base);
        Configuration look = App.of(base).look();
        if (look != null) applyOverrideConfiguration(look);
    }

    @Override
    protected void onCreate(Bundle saved) {
        setTheme(R.style.Blood);
        super.onCreate(saved);
        app = App.of(this);
        app.relay.screen = this;
        getWindow().setDecorFitsSystemWindows(false);
        build();
        begin();
        // A window that was turned or brought back has answered its intent already.
        if (saved == null) onNewIntent(getIntent());
    }

    private void begin() {
        App.main(app.start(), v -> {
            if (isDestroyed()) return;
            browser = app.browser;
            if (failed != null) stage.removeView(failed);
            failed = null;
            ensureTab();
            tabsChanged();
            extensionsChanged();
            Runnable then = waiting;
            waiting = null;
            if (then != null) then.run();
        }, x -> fail("The engine didn't start", x.getMessage(), "Try again", () -> {
            if (failed != null) stage.removeView(failed);
            failed = null;
            synchronized (app) {
                if (app.started != null && app.started.isDone()) app.started = null;
            }
            begin();
        }));
    }

    /** What an intent wants, until the engine is there to do it. */
    private Runnable waiting;

    private void later(Runnable r) {
        if (browser != null) r.run();
        else waiting = r;
    }

    @Override
    protected void onNewIntent(Intent i) {
        super.onNewIntent(i);
        String action = i.getAction() == null ? "" : i.getAction();
        Uri data = i.getData();
        if (action.equals(Intent.ACTION_SEND)) {
            Uri stream = i.getParcelableExtra(Intent.EXTRA_STREAM);
            String text = i.getStringExtra(Intent.EXTRA_TEXT);
            if (stream != null) data = stream;
            else if (text != null) {
                String url = text.replaceFirst("(?s).*?(https?://\\S+).*", "$1");
                later(() -> { if (Installer.isPackage(url)) new ExtensionSheets(this).fetch(url); else visit(text.contains("://") ? url : text, true); });
                return;
            }
        }
        if (action.equals(Intent.ACTION_WEB_SEARCH)) {
            String q = i.getStringExtra("query");
            if (q != null) later(() -> visit(q, true));
            return;
        }
        if (i.hasExtra("notified")) {
            later(() -> browser.extensions.notified(i.getStringExtra("extension"), i.getStringExtra("notified"), true));
            return;
        }
        if (data == null) return;
        Uri from = data;
        if ("http".equals(from.getScheme()) || "https".equals(from.getScheme())) later(() -> visit(from.toString(), true));
        else later(() -> new ExtensionSheets(this).open(from));
    }

    @Override
    protected void onDestroy() {
        if (app.relay.screen == this) app.relay.screen = null;
        page.show(null);
        if (web != null) web.context.setBaseContext(app.themed());
        super.onDestroy();
    }

    @Override
    protected void onStart() {
        super.onStart();
        if (tab != null && !tab.isChromium() && page.page() == null && start.getVisibility() != View.VISIBLE) page.show(tab);
    }

    @Override
    protected void onStop() {
        // No pictures for a screen nobody sees.
        page.show(null);
        super.onStop();
    }

    @Override
    public void onConfigurationChanged(Configuration c) {
        super.onConfigurationChanged(c);
        // Colors were read when the views were made.
        int night = getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
        if (night != lastNight) {
            app.applyTheme();
            recreate();
        }
    }

    private int lastNight;

    /* The window */

    private void build() {
        lastNight = getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
        root = new FrameLayout(this);
        root.setBackgroundColor(getColor(R.color.surface));
        column = Ui.column(this);
        root.addView(column, Ui.at(Ui.FILL, Ui.FILL, Gravity.FILL));
        stage = new FrameLayout(this);
        column.addView(stage, new LinearLayout.LayoutParams(Ui.FILL, 0, 1));
        page = new PageView(this, this);
        stage.addView(page, Ui.at(Ui.FILL, Ui.FILL, Gravity.FILL));
        start = startPage();
        stage.addView(start, Ui.at(Ui.FILL, Ui.FILL, Gravity.FILL));
        selecting = new Selecting(this, stage);

        offer = Ui.button(this, "Install in Blood Browser", true, v -> new ExtensionSheets(this).fetch(tab.url()));
        offer.setVisibility(View.GONE);
        LinearLayout.LayoutParams op = new LinearLayout.LayoutParams(Ui.FILL, Ui.WRAP);
        op.setMargins(dp(12), dp(8), dp(12), 0);
        column.addView(offer, op);

        progress = new Progress(this);
        column.addView(progress, new LinearLayout.LayoutParams(Ui.FILL, dp(2)));
        bar = Ui.row(this);
        bar.setPadding(dp(4), dp(4), dp(4), dp(4));
        FrameLayout puzzle = new FrameLayout(this);
        puzzle.addView(Ui.icon(this, R.drawable.ic_puzzle, "Extensions and scripts", v -> { if (browser != null) new ExtensionSheets(this).list(); }), Ui.at(dp(48), dp(48), Gravity.CENTER));
        badge = Ui.line(Ui.text(this, "", 10, R.color.on_accent));
        badge.setPadding(dp(4), 0, dp(4), 0);
        badge.setMinWidth(dp(16));
        badge.setMinHeight(dp(16));
        badge.setMaxWidth(dp(32));
        badge.setGravity(Gravity.CENTER);
        badge.setVisibility(View.GONE);
        FrameLayout.LayoutParams bp = Ui.at(Ui.WRAP, Ui.WRAP, Gravity.TOP | Gravity.END);
        bp.topMargin = dp(2);
        bp.setMarginEnd(dp(3));
        puzzle.addView(badge, bp);
        bar.addView(puzzle);

        LinearLayout pill = Ui.row(this);
        pill.setBackground(Ui.press(this, Ui.round(getColor(R.color.field), dp(22)), dp(22)));
        pill.setPadding(dp(14), 0, 0, 0);
        pill.setOnClickListener(v -> edit());
        pill.setContentDescription("Address");
        lock = new ImageView(this);
        lock.setImageTintList(ColorStateList.valueOf(getColor(R.color.muted)));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(16), dp(16));
        lp.setMarginEnd(dp(8));
        pill.addView(lock, lp);
        address = Ui.line(Ui.text(this, "", 15, R.color.ink));
        pill.addView(address, new LinearLayout.LayoutParams(0, Ui.WRAP, 1));
        again = Ui.icon(this, R.drawable.ic_reload, "Reload", v -> { if (tab != null) { if (tab.loading()) tab.stop(); else tab.reload(); } });
        pill.addView(again, new LinearLayout.LayoutParams(dp(48), dp(48)));
        bar.addView(pill, new LinearLayout.LayoutParams(0, dp(48), 1));

        FrameLayout tabs = new FrameLayout(this);
        tabs.setBackground(Ui.press(this, null, dp(24)));
        tabs.setOnClickListener(v -> { if (browser != null) tabList(); });
        count = Ui.text(this, "1", 12, R.color.ink);
        count.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        count.setGravity(Gravity.CENTER);
        android.graphics.drawable.GradientDrawable box = Ui.round(Color.TRANSPARENT, dp(6));
        box.setStroke(dp(2), getColor(R.color.ink));
        count.setBackground(box);
        tabs.addView(count, Ui.at(dp(22), dp(22), Gravity.CENTER));
        bar.addView(tabs, new LinearLayout.LayoutParams(dp(48), dp(48)));
        this.tabsButton = tabs;
        bar.addView(Ui.icon(this, R.drawable.ic_more, "Menu", v -> { if (browser != null) new Menus(this).main(); }), new LinearLayout.LayoutParams(dp(48), dp(48)));
        column.addView(bar);

        root.setOnApplyWindowInsetsListener((v, insets) -> {
            Insets bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout()), ime = insets.getInsets(WindowInsets.Type.ime());
            keyboard = ime.bottom > bars.bottom;
            if (full != null) root.setPadding(0, 0, 0, 0);
            else root.setPadding(bars.left, bars.top, bars.right, Math.max(bars.bottom, ime.bottom));
            // The page gets the room while its own field is written in.
            bar.setVisibility(keyboard && page.typing() || finder != null ? View.GONE : View.VISIBLE);
            return WindowInsets.CONSUMED;
        });
        setContentView(root);
        if (Build.VERSION.SDK_INT >= 33) {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, this::back);
        }
    }

    private FrameLayout tabsButton;

    int dp(float v) {
        return Ui.dp(this, v);
    }

    /** A new tab: a place to type, and how to add what makes the browser one's own. */
    private View startPage() {
        ScrollView s = new ScrollView(this);
        s.setFillViewport(true);
        s.setBackgroundColor(getColor(R.color.surface));
        LinearLayout l = Ui.column(this);
        l.setGravity(Gravity.CENTER_HORIZONTAL | Gravity.BOTTOM);
        l.setPadding(dp(20), dp(24), dp(20), dp(16));
        ImageView drop = new ImageView(this);
        drop.setImageResource(R.drawable.ic_drop);
        drop.setImageTintList(ColorStateList.valueOf(getColor(R.color.accent)));
        l.addView(drop, new LinearLayout.LayoutParams(dp(56), dp(56)));
        TextView name = Ui.title(this, "Blood Browser");
        name.setTextSize(24);
        LinearLayout.LayoutParams np = new LinearLayout.LayoutParams(Ui.WRAP, Ui.WRAP);
        np.setMargins(0, dp(10), 0, dp(4));
        l.addView(name, np);
        TextView what = Ui.text(this, "A light browser that takes your extensions and scripts", 14, R.color.muted);
        what.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams wp = new LinearLayout.LayoutParams(Ui.WRAP, Ui.WRAP);
        wp.setMargins(0, 0, 0, dp(28));
        l.addView(what, wp);
        startList = Ui.column(this);
        l.addView(startList, new LinearLayout.LayoutParams(Math.min(getResources().getDisplayMetrics().widthPixels - dp(40), dp(560)), Ui.WRAP));
        s.addView(l);
        return s;
    }

    private LinearLayout startList;

    private void fillStart() {
        startList.removeAllViews();
        LinearLayout actions = Ui.row(this);
        TextView link = Ui.fit(Ui.button(this, "Add an extension", false, v -> new ExtensionSheets(this).add()));
        TextView file = Ui.fit(Ui.button(this, "Add a script", false, v -> new ExtensionSheets(this).choose()));
        actions.addView(link, new LinearLayout.LayoutParams(0, Ui.WRAP, 1));
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0, Ui.WRAP, 1);
        p.setMarginStart(dp(10));
        actions.addView(file, p);
        for (History.Page h : app.history().find("", 5)) {
            LinearLayout r = Ui.item(this, R.drawable.ic_page, h.title().isEmpty() ? host(h.url()) : h.title(), host(h.url()), v -> visit(h.url(), false));
            r.setPadding(dp(8), dp(8), dp(8), dp(8));
            startList.addView(r);
        }
        startList.addView(actions, Ui.wide(this, 16, 0));
    }

    private static final class Progress extends View {
        private final android.graphics.Paint paint = new android.graphics.Paint();
        private boolean on;
        private long since;

        Progress(Activity a) {
            super(a);
            paint.setColor(a.getColor(R.color.accent));
        }

        void set(boolean loading) {
            if (loading == on) return;
            on = loading;
            since = System.nanoTime();
            invalidate();
        }

        @Override
        protected void onDraw(android.graphics.Canvas c) {
            float t = (System.nanoTime() - since) / 1e9f;
            // There is no total to measure by: it slows down before the end and never lies there.
            if (on) c.drawRect(0, 0, getWidth() * (0.92f * (1 - (float) Math.exp(-t * 0.9))), getHeight(), paint);
            else if (t < 0.2f) {
                paint.setAlpha((int) (255 * (1 - t / 0.2f)));
                c.drawRect(0, 0, getWidth(), getHeight(), paint);
                paint.setAlpha(255);
            } else return;
            postInvalidateOnAnimation();
        }
    }

    /* Tabs */

    static String host(String url) {
        String h = Uri.parse(url).getHost();
        return h == null ? url : h.replaceFirst("^www\\.", "");
    }

    private boolean openingBlank;

    void ensureTab() {
        if (browser == null || openingBlank || !browser.tabs().isEmpty()) return;
        openingBlank = true;
        App.main(browser.open("about:blank", true), t -> openingBlank = false, x -> openingBlank = false);
    }

    void tabsChanged() {
        if (browser == null) return;
        ensureTab();
        if (browser.tabs().isEmpty()) return;
        App.main(browser.active(), t -> {
            if (browser == null) return;
            List<Tab> all = browser.tabs();
            if (all.isEmpty()) {
                ensureTab();
                return;
            }
            if (t == null) {
                all.get(0).activate();
                return;
            }
            count.setText(all.size() > 99 ? "∞" : "" + all.size());
            tabsButton.setContentDescription(all.size() == 1 ? "1 tab" : all.size() + " tabs");
            app.keepWebTabs(all);
            boolean other = t != tab;
            if (other) {
                closeFind();
                selecting.end();
            }
            tab = t;
            if (tabs != null) fillTabs();
            place();
        }, null);
    }

    /** Puts what the tab shows on the stage: the engine's page, Chromium's, or a new tab's. */
    private void place() {
        if (tab == null) return;
        WebTab w = tab.isChromium() ? app.webTab(tab) : null;
        if (web != w) {
            if (web != null) {
                stage.removeView(web.view);
                web.context.setBaseContext(app.themed());
            }
            web = w;
            if (w != null) {
                if (w.view.getParent() instanceof ViewGroup g) g.removeView(w.view);
                w.context.setBaseContext(this);
                stage.addView(w.view, 1, Ui.at(Ui.FILL, Ui.FILL, Gravity.FILL));
            }
        }
        boolean blank = w == null && tab.url().equals("about:blank") && !tab.loading();
        if (blank && start.getVisibility() != View.VISIBLE || blank && startList.getChildCount() == 0) fillStart();
        start.setVisibility(blank ? View.VISIBLE : View.GONE);
        page.setVisibility(w == null && !blank ? View.VISIBLE : View.INVISIBLE);
        page.show(w == null && !blank && !isStopped ? tab : null);
        tabChanged(tab);
    }

    private boolean isStopped;

    @Override
    protected void onResume() {
        super.onResume();
        isStopped = false;
        if (browser != null) place();
    }

    @Override
    protected void onPause() {
        super.onPause();
        isStopped = !isInMultiWindowMode();
    }

    void tabChanged(Tab t) {
        if (tabs != null) fillTabs();
        if (t != tab || tab == null) return;
        String url = tab.url();
        boolean blank = url.equals("about:blank");
        if ((start.getVisibility() == View.VISIBLE) != (blank && !tab.isChromium() && !tab.loading())) {
            place();
            return;
        }
        address.setText(blank ? getResources().getConfiguration().screenWidthDp < 380 ? "Search" : "Search or type an address" : host(url));
        address.setTextColor(getColor(blank ? R.color.muted : R.color.ink));
        boolean own = Uri.parse(url).getHost() != null && url.contains(".blood.invalid/");
        if (own) address.setText("Extension page");
        lock.setImageResource(blank ? R.drawable.ic_search : own ? R.drawable.ic_puzzle : url.startsWith("https:") ? R.drawable.ic_lock : R.drawable.ic_open_lock);
        lock.setContentDescription(blank ? null : url.startsWith("https:") ? "Encrypted connection" : "Not encrypted");
        again.setVisibility(blank ? View.INVISIBLE : View.VISIBLE);
        again.setImageResource(tab.loading() ? R.drawable.ic_close : R.drawable.ic_reload);
        again.setContentDescription(tab.loading() ? "Stop" : "Reload");
        progress.set(tab.loading());
        offer.setVisibility(Installer.canInstall(url) && !tab.loading() ? View.VISIBLE : View.GONE);
        if (tab.error() != null) fail("This page didn't load", explain(tab.error()), "Try again", tab::reload);
        else if (failed != null) {
            stage.removeView(failed);
            failed = null;
        }
        if (!tab.loading() && tab.error() == null && !own) app.history().add(url, tab.title().equals(url) ? "" : tab.title());
        actionChanged();
    }

    private static String explain(String error) {
        if (error.contains("PROXY_CONNECTION") || error.contains("NAME_NOT") || error.contains("SOCKS")) return "The address may be wrong, or this device is offline.";
        if (error.contains("CERT")) return "The site's certificate can't be trusted, so the connection was not made. (" + error + ")";
        return error.startsWith("net::") ? "The site didn't answer. (" + error + ")" : error;
    }

    private void fail(String title, String text, String again, Runnable then) {
        if (failed != null) stage.removeView(failed);
        LinearLayout l = Ui.column(this);
        l.setGravity(Gravity.CENTER);
        l.setBackgroundColor(getColor(R.color.surface));
        l.setPadding(dp(32), dp(32), dp(32), dp(32));
        l.setClickable(true);
        TextView t = Ui.title(this, title);
        t.setGravity(Gravity.CENTER);
        l.addView(t);
        TextView m = Ui.text(this, text == null ? "" : text, 15, R.color.muted);
        m.setGravity(Gravity.CENTER);
        l.addView(m, Ui.wide(this, 8, 0));
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(Ui.WRAP, Ui.WRAP);
        p.topMargin = dp(24);
        l.addView(Ui.button(this, again, true, v -> then.run()), p);
        failed = l;
        stage.addView(l, Ui.at(Ui.FILL, Ui.FILL, Gravity.FILL));
    }

    /** Goes to an address, or searches for what isn't one. */
    void visit(String text, boolean fresh) {
        String url = address(text);
        if (fresh && !(tab != null && tab.url().equals("about:blank")) || tab == null) browser.open(url, true);
        else tab.navigate(url);
    }

    private String address(String text) {
        String t = text.trim();
        if (t.matches("(?i)(https?|about|data|view-source):.*")) return t;
        if (!t.contains(" ") && (t.matches("(?i)localhost(:\\d+)?(/.*)?") || t.matches("\\d{1,3}(\\.\\d{1,3}){3}(:\\d+)?(/.*)?"))) return "http://" + t;
        if (!t.contains(" ") && t.matches("(?i)[\\p{L}\\p{N}-]+(\\.[\\p{L}\\p{N}-]+)*\\.\\p{L}{2,}(:\\d+)?([/?#].*)?")) return "https://" + t;
        return app.settings().getString("search", Menus.ENGINES[1]).replace("%s", Uri.encode(t));
    }

    private Sheet tabs;
    private LinearLayout tabRows;

    private void tabList() {
        tabs = new Sheet(this, "Tabs", 0, true, () -> tabs = null);
        tabs.tool(Ui.icon(this, R.drawable.ic_add, "New tab", v -> {
            close(tabs);
            browser.open("about:blank", true);
        }));
        tabRows = tabs.list();
        fillTabs();
        root.addView(tabs);
    }

    private void fillTabs() {
        List<Tab> all = browser.tabs();
        tabRows.removeAllViews();
        if (all.isEmpty()) {
            Runnable fresh = () -> {
                close(tabs);
                ensureTab();
            };
            LinearLayout r = Ui.item(this, R.drawable.ic_add, "No open tabs", null, v -> fresh.run());
            LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(Ui.WRAP, Ui.WRAP);
            p.setMarginStart(dp(8));
            r.addView(Ui.fit(Ui.button(this, "New tab", false, v -> fresh.run())), p);
            tabRows.addView(r);
            return;
        }
        for (Tab t : all) {
            boolean blank = t.url().equals("about:blank");
            ImageView i = new ImageView(this);
            i.setImageResource(blank ? R.drawable.ic_drop : R.drawable.ic_page);
            i.setImageTintList(ColorStateList.valueOf(getColor(R.color.muted)));
            Icons.show(t.icon(), i);
            LinearLayout r = Ui.item(this, i, blank ? "New tab" : t.title(), blank ? "" : (t.isChromium() ? "Chromium · " : "") + host(t.url()), v -> {
                close(tabs);
                t.activate();
            });
            if (t == tab) r.setBackground(Ui.press(this, Ui.round(getColor(R.color.field), 0), 0));
            r.addView(Ui.icon(this, R.drawable.ic_close, "Close " + t.title(), v -> t.close()));
            tabRows.addView(r);
        }
    }

    /** Null-safe: a sheet may have closed by itself in between. */
    void close(Sheet s) {
        if (s != null) s.close();
    }

    /* The address field */

    void edit() {
        if (browser == null) return;
        if (tab == null) {
            ensureTab();
            return;
        }
        omnibox = new Omnibox();
        root.addView(omnibox, Ui.at(Ui.FILL, Ui.FILL, Gravity.FILL));
        omnibox.field.requestFocus();
        omnibox.field.post(() -> getSystemService(InputMethodManager.class).showSoftInput(omnibox == null ? root : omnibox.field, 0));
    }

    private void endEdit() {
        if (omnibox == null) return;
        getSystemService(InputMethodManager.class).hideSoftInputFromWindow(omnibox.getWindowToken(), 0);
        root.removeView(omnibox);
        omnibox = null;
    }

    /** The field sits on the keyboard, and what it finds is right above it. */
    private final class Omnibox extends LinearLayout {
        final EditText field;
        private final LinearLayout found;

        Omnibox() {
            super(MainActivity.this);
            setOrientation(VERTICAL);
            setBackgroundColor(getColor(R.color.surface));
            setClickable(true);
            ScrollView s = new ScrollView(getContext());
            s.setFillViewport(true);
            found = Ui.column(getContext());
            found.setGravity(Gravity.BOTTOM);
            s.addView(found);
            addView(s, new LayoutParams(Ui.FILL, 0, 1));
            LinearLayout row = Ui.row(getContext());
            row.setPadding(dp(8), dp(4), dp(4), dp(8));
            field = new EditText(getContext());
            field.setBackground(Ui.round(getColor(R.color.field), dp(22)));
            field.setPadding(dp(18), 0, dp(18), 0);
            field.setSingleLine();
            field.setTextSize(16);
            field.setTextColor(getColor(R.color.ink));
            field.setHintTextColor(getColor(R.color.muted));
            field.setHint("Search or type an address");
            field.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
            field.setImeOptions(EditorInfo.IME_ACTION_GO | EditorInfo.IME_FLAG_NO_EXTRACT_UI);
            field.setSelectAllOnFocus(true);
            if (!tab.url().equals("about:blank")) field.setText(tab.url());
            field.setOnEditorActionListener((v, a, e) -> {
                String text = field.getText().toString().trim();
                endEdit();
                if (!text.isEmpty()) visit(text, false);
                return true;
            });
            field.addTextChangedListener(new TextWatcher() {
                public void beforeTextChanged(CharSequence c, int a, int b, int n) { }
                public void onTextChanged(CharSequence c, int a, int b, int n) { }
                public void afterTextChanged(Editable e) { suggest(e.toString().trim()); }
            });
            row.addView(field, new LayoutParams(0, dp(48), 1));
            row.addView(Ui.icon(getContext(), R.drawable.ic_close, "Cancel", v -> endEdit()));
            addView(row);
            suggest("");
        }

        private void suggest(String text) {
            found.removeAllViews();
            List<View> rows = new ArrayList<>();
            boolean typed = !text.isEmpty() && !text.equals(tab.url());
            if (typed) {
                boolean go = !address(text).startsWith(app.settings().getString("search", Menus.ENGINES[1]).replaceFirst("%s.*", ""));
                rows.add(Ui.item(getContext(), go ? R.drawable.ic_page : R.drawable.ic_search, text, go ? "Go to this address" : "Search the web", v -> take(() -> visit(text, false))));
                if (Installer.canInstall(text) || Installer.isGitHub(text) || text.matches("[\\w-]+/[\\w.-]+")) {
                    rows.add(Ui.item(getContext(), R.drawable.ic_puzzle, "Install " + text, "As an extension or a script", v -> take(() -> new ExtensionSheets(MainActivity.this).fetch(text))));
                }
                for (Tab t : browser.tabs()) {
                    if (t != tab && rows.size() < 5 && (t.title() + t.url()).toLowerCase(Locale.getDefault()).contains(text.toLowerCase(Locale.getDefault()))) {
                        rows.add(Ui.item(getContext(), R.drawable.ic_page, t.title(), "Open tab", v -> take(t::activate)));
                    }
                }
            } else if (!tab.url().equals("about:blank")) {
                rows.add(Ui.item(getContext(), R.drawable.ic_copy, "Copy the address", tab.url(), v -> take(() -> copy(tab.url()))));
            }
            for (History.Page h : app.history().find(typed ? text : "", 6)) {
                rows.add(Ui.item(getContext(), R.drawable.ic_page, h.title().isEmpty() ? host(h.url()) : h.title(), h.url(), v -> take(() -> visit(h.url(), false))));
            }
            // The best is nearest to the thumb.
            for (int i = rows.size() - 1; i >= 0; i--) found.addView(rows.get(i));
        }

        private void take(Runnable then) {
            endEdit();
            then.run();
        }
    }

    /* Find in page */

    void find() {
        if (finder != null) return;
        if (web != null) {
            findBar(text -> { if (text.isEmpty()) web.view.clearMatches(); else web.view.findAllAsync(text); }, back -> web.view.findNext(!back));
            web.view.setFindListener((at, n, done) -> { if (finder != null && done) found.setText(n == 0 ? "0" : at + 1 + "/" + n); });
        } else {
            Tab t = tab;
            String[] last = {""};
            Consumer<Boolean> go = back -> App.main(t.find(last[0], back), r -> { if (finder != null) found.setText(last[0].isEmpty() ? "" : "" + r.optInt("count")); }, null);
            findBar(text -> {
                last[0] = text;
                t.clearSelection();
                go.accept(false);
            }, go);
        }
    }

    private TextView found;

    private void findBar(Consumer<String> search, Consumer<Boolean> next) {
        finder = Ui.row(this);
        finder.setPadding(dp(8), dp(4), dp(4), dp(4));
        EditText f = new EditText(this);
        f.setBackground(Ui.round(getColor(R.color.field), dp(22)));
        f.setPadding(dp(18), 0, dp(18), 0);
        f.setSingleLine();
        f.setHint("Find in page");
        f.setHintTextColor(getColor(R.color.muted));
        f.setTextColor(getColor(R.color.ink));
        f.setTextSize(16);
        f.setImeOptions(EditorInfo.IME_ACTION_SEARCH | EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        f.setOnEditorActionListener((v, a, e) -> { next.accept(false); return true; });
        f.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence c, int a, int b, int n) { }
            public void onTextChanged(CharSequence c, int a, int b, int n) { }
            public void afterTextChanged(Editable e) { search.accept(e.toString()); }
        });
        found = Ui.text(this, "", 13, R.color.muted);
        found.setPadding(dp(10), 0, dp(4), 0);
        finder.addView(f, new LinearLayout.LayoutParams(0, dp(44), 1));
        finder.addView(found);
        finder.addView(Ui.icon(this, R.drawable.ic_up, "Previous", v -> next.accept(true)));
        finder.addView(Ui.icon(this, R.drawable.ic_down, "Next", v -> next.accept(false)));
        finder.addView(Ui.icon(this, R.drawable.ic_close, "Close", v -> closeFind()));
        bar.setVisibility(View.GONE);
        column.addView(finder);
        f.requestFocus();
        f.post(() -> getSystemService(InputMethodManager.class).showSoftInput(f, 0));
    }

    private void closeFind() {
        if (finder == null) return;
        getSystemService(InputMethodManager.class).hideSoftInputFromWindow(finder.getWindowToken(), 0);
        column.removeView(finder);
        finder = null;
        bar.setVisibility(View.VISIBLE);
        if (web != null) web.view.clearMatches();
        else if (tab != null) tab.clearSelection();
    }

    /* Back */

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        back();
    }

    private void back() {
        if (web != null && web.leaveFull()) return;
        if (omnibox != null) {
            endEdit();
            return;
        }
        for (int i = root.getChildCount() - 1; i >= 0; i--) {
            if (root.getChildAt(i) instanceof Sheet s && !s.isClosing()) {
                s.close();
                return;
            }
        }
        if (finder != null) closeFind();
        else if (selecting.isOn()) selecting.end();
        else if (tab != null && tab.canGoBack()) tab.go(-1);
        else if (tab != null && browser.tabs().size() > 1 && !tab.url().equals("about:blank")) tab.close();
        else moveTaskToBack(true);
    }

    /* Extensions */

    void extensionsChanged() {
        if (browser == null) return;
        app.renewWebTabs();
        actionChanged();
        if (ExtensionSheets.changed != null) ExtensionSheets.changed.run();
    }

    /** The puzzle piece carries the badge of the one extension that has something to say. */
    void actionChanged() {
        if (browser == null || tab == null) return;
        App.main(browser.extensions.list(), list -> {
            String text = "";
            for (Extension e : list) if (e.enabled() && !e.badge(tab.id).isEmpty()) text = text.isEmpty() ? e.badge(tab.id) : "•";
            badge.setText(text);
            badge.setVisibility(text.isEmpty() ? View.GONE : View.VISIBLE);
            badge.setBackground(Ui.round(getColor(R.color.accent), dp(8)));
        }, null);
    }

    void pageShown(ExtensionPage p) {
        if (pageSheet != null) {
            Sheet s = pageSheet;
            pageSheet = null;
            shownPage = null;
            s.close();
        }
        if (p == null) return;
        shownPage = p;
        PageView v = new PageView(this, this);
        // A panel lives beside the page; a popup is over it until it's done.
        Sheet s = new Sheet(this, p.extension.name(), p.isPopup() ? 0.7f : 0.55f, p.isPopup(), () -> {
            v.show(null);
            if (shownPage == p) {
                shownPage = null;
                pageSheet = null;
                p.close();
            }
        });
        s.body(v);
        pageSheet = s;
        root.addView(s);
        v.show(p);
    }

    void askPermission(Extension e, List<String> wants, Consumer<Boolean> answer) {
        new AlertDialog.Builder(this).setTitle("Allow " + e.name() + "?").setMessage(String.join("\n", wants))
                .setPositiveButton("Allow", (d, w) -> answer.accept(true)).setNegativeButton("Don't allow", (d, w) -> answer.accept(false))
                .setOnCancelListener(d -> answer.accept(false)).show();
    }

    void notifyFrom(Extension e, String id, String title, String text) {
        NotificationManager n = getSystemService(NotificationManager.class);
        String tag = e.id + "/" + id;
        if (title == null) {
            n.cancel(tag, 0);
            return;
        }
        mayNotify();
        Intent open = new Intent(this, MainActivity.class).putExtra("extension", e.id).putExtra("notified", id).setData(Uri.parse("blood:" + tag));
        n.notify(tag, 0, new Notification.Builder(this, App.CHANNEL).setSmallIcon(R.drawable.ic_puzzle).setContentTitle(title).setContentText(text).setSubText(e.name())
                .setStyle(new Notification.BigTextStyle().bigText(text)).setAutoCancel(true).setContentIntent(PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE)).build());
    }

    void mayNotify() {
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[] {Manifest.permission.POST_NOTIFICATIONS}, NOTIFY);
        }
    }

    /* What pages ask for */

    void pageDialog(Session p, String type, String message, String text, BiConsumer<Boolean, String> answer) {
        AlertDialog.Builder b = new AlertDialog.Builder(this);
        String from = p instanceof Tab t ? host(t.url()) : p instanceof ExtensionPage e ? e.extension.name() : "";
        b.setTitle(type.equals("beforeunload") ? "Leave this page?" : from + " says");
        b.setMessage(type.equals("beforeunload") ? "What you wrote may not be saved." : message);
        EditText field = type.equals("prompt") ? new EditText(this) : null;
        if (field != null) {
            field.setText(text);
            FrameLayout f = new FrameLayout(this);
            f.setPadding(dp(20), 0, dp(20), 0);
            f.addView(field);
            b.setView(f);
        }
        b.setPositiveButton(type.equals("beforeunload") ? "Leave" : "OK", (d, w) -> answer.accept(true, field == null ? "" : field.getText().toString()));
        if (!type.equals("alert")) b.setNegativeButton(type.equals("beforeunload") ? "Stay" : "Cancel", (d, w) -> answer.accept(false, ""));
        b.setOnCancelListener(d -> answer.accept(type.equals("alert"), "")).show();
    }

    @Override
    public void choose(Session p, JSONObject list) {
        String kind = list.optString("kind"), value = list.optString("value");
        JSONArray options = list.optJSONArray("options");
        AlertDialog.Builder b = new AlertDialog.Builder(this);
        b.setOnCancelListener(d -> p.chosen(list, null));
        if (options != null) {
            CharSequence[] names = new CharSequence[options.length()];
            boolean[] on = new boolean[names.length], disabled = new boolean[names.length];
            int chosen = -1;
            for (int i = 0; i < names.length; i++) {
                JSONObject o = options.optJSONObject(i);
                String group = o.optString("group");
                names[i] = group.isEmpty() ? o.optString("text") : group + " › " + o.optString("text");
                on[i] = o.optBoolean("selected");
                disabled[i] = o.optBoolean("disabled");
                if (on[i]) chosen = i;
            }
            if (kind.equals("multiple")) {
                b.setMultiChoiceItems(names, on, (d, i, yes) -> {
                    if (disabled[i]) ((AlertDialog) d).getListView().setItemChecked(i, on[i]);
                    else on[i] = yes;
                });
                b.setPositiveButton("Done", (d, w) -> {
                    JSONArray all = new JSONArray();
                    for (int i = 0; i < on.length; i++) if (on[i]) all.put(options.optJSONObject(i).optInt("index"));
                    p.chosen(list, all);
                });
                b.setNegativeButton("Cancel", (d, w) -> p.chosen(list, null));
                ListView listView = b.show().getListView();
                listView.setAdapter(choiceAdapter(b.getContext(), names, disabled, android.R.layout.select_dialog_multichoice));
                for (int i = 0; i < on.length; i++) listView.setItemChecked(i, on[i]);
            } else {
                b.setSingleChoiceItems(choiceAdapter(b.getContext(), names, disabled, android.R.layout.select_dialog_singlechoice), chosen, (d, i) -> {
                    if (disabled[i]) return;
                    p.chosen(list, options.optJSONObject(i).optInt("index"));
                    d.dismiss();
                });
                b.show();
            }
            return;
        }
        java.time.LocalDate day = java.time.LocalDate.now();
        java.time.LocalTime time = java.time.LocalTime.now();
        try {
            if (kind.equals("date")) day = java.time.LocalDate.parse(value);
            if (kind.equals("time")) time = java.time.LocalTime.parse(value);
            if (kind.equals("datetime-local")) {
                java.time.LocalDateTime both = java.time.LocalDateTime.parse(value);
                day = both.toLocalDate();
                time = both.toLocalTime();
            }
        } catch (java.time.format.DateTimeParseException e) {
            // Nothing chosen yet: now is a good start.
        }
        java.time.LocalTime hour = time;
        Consumer<String> askTime = prefix -> {
            TimePickerDialog d = new TimePickerDialog(this, (v, h, m) -> p.chosen(list, prefix + String.format(Locale.ROOT, "%02d:%02d", h, m)), hour.getHour(), hour.getMinute(), android.text.format.DateFormat.is24HourFormat(this));
            d.setOnCancelListener(x -> p.chosen(list, null));
            d.show();
        };
        switch (kind) {
            case "date", "datetime-local" -> {
                DatePickerDialog d = new DatePickerDialog(this, (v, y, m, n) -> {
                    String s = String.format(Locale.ROOT, "%04d-%02d-%02d", y, m + 1, n);
                    if (kind.equals("date")) p.chosen(list, s);
                    else askTime.accept(s + "T");
                }, day.getYear(), day.getMonthValue() - 1, day.getDayOfMonth());
                d.setOnCancelListener(x -> p.chosen(list, null));
                d.show();
            }
            case "time" -> askTime.accept("");
            default -> {
                EditText f = new EditText(this);
                f.setText(value);
                f.setHint(kind.equals("color") ? "#b1102b" : kind.equals("month") ? "2026-12" : "2026-W52");
                FrameLayout box = new FrameLayout(this);
                box.setPadding(dp(20), 0, dp(20), 0);
                box.addView(f);
                b.setTitle(kind.equals("color") ? "Color" : kind.equals("month") ? "Month" : "Week").setView(box);
                b.setPositiveButton("Set", (d, w) -> p.chosen(list, f.getText().toString().trim())).setNegativeButton("Cancel", (d, w) -> p.chosen(list, null)).show();
            }
        }
    }

    /** Rows of a page's select dialog: what is disabled is greyed out and can't be picked. */
    private ArrayAdapter<CharSequence> choiceAdapter(Context context, CharSequence[] names, boolean[] disabled, int layout) {
        return new ArrayAdapter<CharSequence>(context, layout, names) {
            @Override public boolean isEnabled(int position) {
                return !disabled[position];
            }

            @Override public View getView(int position, View convertView, ViewGroup parent) {
                View v = super.getView(position, convertView, parent);
                v.setAlpha(disabled[position] ? 0.35f : 1f);
                return v;
            }
        };
    }

    /** The engine wants files it can open, so what's chosen is copied to where it can. */
    void chooseFiles(Session p, boolean several, Consumer<List<String>> answer) {
        try {
            pick(several, uris -> new Thread(() -> {
                List<String> paths = new ArrayList<>();
                for (Uri u : uris) {
                    File to = new File(getCacheDir(), "chosen/" + java.util.UUID.randomUUID() + "/" + name(u).replace('/', '_'));
                    if (!to.getParentFile().mkdirs()) continue;
                    try (InputStream in = getContentResolver().openInputStream(u); OutputStream out = new FileOutputStream(to)) {
                        if (in == null) throw new IOException("No file");
                        android.os.FileUtils.copy(in, out);
                        paths.add(to.getPath());
                    } catch (IOException | SecurityException e) {
                        to.delete();
                        to.getParentFile().delete();
                        App.MAIN.post(() -> toast("That file can't be read"));
                    }
                }
                p.ownFiles(paths);
                answer.accept(paths);
            }, "copy").start());
        } catch (ActivityNotFoundException e) {
            answer.accept(List.of());
        }
    }

    /** Lets the user choose files; the answer is empty when they didn't. */
    void pick(boolean several, Consumer<List<Uri>> then) {
        picked = then;
        startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT).setType("*/*").addCategory(Intent.CATEGORY_OPENABLE).putExtra(Intent.EXTRA_ALLOW_MULTIPLE, several), PICK);
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        if (request != PICK || picked == null) return;
        List<Uri> all = new ArrayList<>();
        if (result == RESULT_OK && data != null) {
            ClipData c = data.getClipData();
            if (c != null) for (int i = 0; i < c.getItemCount(); i++) all.add(c.getItemAt(i).getUri());
            else if (data.getData() != null) all.add(data.getData());
        }
        Consumer<List<Uri>> then = picked;
        picked = null;
        then.accept(all);
    }

    String name(Uri u) {
        if (ContentResolver.SCHEME_CONTENT.equals(u.getScheme())) {
            try (Cursor c = getContentResolver().query(u, new String[] {OpenableColumns.DISPLAY_NAME}, null, null, null)) {
                if (c != null && c.moveToFirst() && c.getString(0) != null) return c.getString(0);
            } catch (RuntimeException e) {
                // The address has a name too.
            }
        }
        String s = u.getLastPathSegment();
        return s == null ? "file" : s.replaceFirst(".*/", "");
    }

    void downloaded(String name, File file) {
        if (file == null) {
            toast(name + " couldn't be downloaded");
            return;
        }
        new Thread(() -> {
            try {
                Uri u = save(name, new FileInputStream(file));
                App.MAIN.post(() -> toast("Saved " + name, "Open", () -> view(u)));
            } catch (IOException e) {
                App.MAIN.post(() -> toast(name + " couldn't be saved"));
            } finally {
                if (!file.delete()) file.deleteOnExit();
            }
        }, "save").start();
    }

    /** Puts a file into the device's Downloads. */
    Uri save(String name, InputStream from) throws IOException {
        String type = MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.replaceFirst(".*\\.", "").toLowerCase(Locale.ROOT));
        ContentValues v = new ContentValues();
        v.put(MediaStore.Downloads.DISPLAY_NAME, name);
        v.put(MediaStore.Downloads.MIME_TYPE, type == null ? "application/octet-stream" : type);
        v.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
        Uri u = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
        if (u == null) throw new IOException("Downloads can't be written");
        try (InputStream in = from; OutputStream out = getContentResolver().openOutputStream(u)) {
            android.os.FileUtils.copy(in, out);
        }
        return u;
    }

    void view(Uri u) {
        if (name(u).matches("(?i).*\\.(crx|xpi|user\\.js)")) {
            new ExtensionSheets(this).open(u);
            return;
        }
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, u).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
        } catch (ActivityNotFoundException e) {
            toast("No app here opens this file. It's in Downloads.");
        }
    }

    void copy(String text) {
        getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("", text));
        // Newer Androids say so themselves.
        if (Build.VERSION.SDK_INT < 33) toast("Copied");
    }

    void share(String text) {
        startActivity(Intent.createChooser(new Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text), null));
    }

    /** Takes the message away, for a sheet that would come up under it. */
    void hush() {
        if (note != null) root.removeView(note);
        note = null;
    }

    void toast(String text) {
        toast(text, null, null);
    }

    void toast(String text, String action, Runnable then) {
        hush();
        LinearLayout l = Ui.row(this);
        l.setBackground(Ui.round(getColor(R.color.ink), dp(12)));
        l.setPadding(dp(16), dp(4), dp(8), dp(4));
        l.setMinimumHeight(dp(52));
        l.setElevation(dp(16));
        TextView t = Ui.text(this, text, 14, R.color.surface);
        t.setMaxLines(3);
        l.addView(t, new LinearLayout.LayoutParams(0, Ui.WRAP, 1));
        View mine = l;
        if (action != null) {
            TextView b = Ui.button(this, action, false, v -> {
                root.removeView(mine);
                then.run();
            });
            b.setBackground(null);
            b.setTextColor(getColor(R.color.surface));
            l.addView(b);
        }
        l.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        FrameLayout.LayoutParams p = Ui.at(Ui.FILL, Ui.WRAP, Gravity.BOTTOM);
        p.setMargins(dp(12), 0, dp(12), dp(64));
        root.addView(l, p);
        note = l;
        l.setAlpha(0);
        l.animate().alpha(1).setDuration(150);
        App.MAIN.postDelayed(() -> root.removeView(mine), action == null ? 3500 : 7000);
    }

    /* Fingers on the page */

    @Override
    public void touched() {
        selecting.end();
    }

    @Override
    public void longPress(PageView v, float x, float y) {
        Session p = v.page();
        double px = v.x(x), py = v.y(y);
        App.main(p.at(px, py), thing -> {
            boolean target = thing.has("link") || thing.has("image");
            if (thing.optBoolean("field")) {
                App.main(p.selectField(px, py), s -> {
                    if (s.optBoolean("field")) selecting.begin(v, thing, s);
                    else new Menus(this).thing(v, thing, px, py);
                }, null);
            } else if (!target && thing.optBoolean("hasText")) {
                App.main(p.selectWord(px, py), s -> { if (!s.optString("text").isEmpty()) selecting.begin(v, thing, s); }, null);
            } else new Menus(this).thing(v, thing, px, py);
        }, null);
    }

    /* A video over everything */

    void showFull(View v) {
        Window w = getWindow();
        WindowInsetsController c = w.getInsetsController();
        if (full != null) root.removeView(full);
        full = v;
        column.setVisibility(v == null ? View.VISIBLE : View.INVISIBLE);
        if (v != null) {
            v.setBackgroundColor(Color.BLACK);
            root.addView(v, Ui.at(Ui.FILL, Ui.FILL, Gravity.FILL));
            w.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            c.hide(WindowInsets.Type.systemBars());
        } else {
            w.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            c.show(WindowInsets.Type.systemBars());
        }
        root.requestApplyInsets();
    }

    WebTab web() {
        return web;
    }
}
