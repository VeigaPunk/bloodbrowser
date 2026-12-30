package app.bloodbrowser;

import android.app.AlertDialog;
import android.content.Intent;
import android.net.Uri;
import android.view.View;
import android.webkit.CookieManager;
import android.webkit.WebStorage;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;

import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import app.bloodbrowser.core.Browser;
import app.bloodbrowser.core.Extensions;
import app.bloodbrowser.core.Installer;
import app.bloodbrowser.core.Tab;

/** The menu and what's behind it. */
final class Menus {
    static final String[] ENGINES = {"https://www.google.com/search?q=%s", "https://duckduckgo.com/?q=%s", "https://www.bing.com/search?q=%s", "https://search.brave.com/search?q=%s", "https://www.startpage.com/sp/search?query=%s"};
    private static final String[] NAMES = {"Google", "DuckDuckGo", "Bing", "Brave", "Startpage"};

    private final MainActivity a;
    private final Tab tab;

    Menus(MainActivity a) {
        this.a = a;
        tab = a.tab;
    }

    private Sheet sheet(String title, float part) {
        Sheet s = new Sheet(a, title, part, true, null);
        a.root.addView(s);
        return s;
    }

    private View item(Sheet s, int icon, String title, String more, Runnable then) {
        return Ui.roomy(Ui.item(a, icon, title, more, v -> {
            s.close();
            then.run();
        }));
    }

    void main() {
        if (tab == null) {
            a.ensureTab();
            return;
        }
        String url = tab.url();
        boolean blank = url.equals("about:blank");
        Sheet s = sheet(blank ? "Menu" : tab.title(), 0);
        LinearLayout l = s.list();
        LinearLayout top = Ui.row(a);
        top.setPadding(a.dp(8), 0, a.dp(8), a.dp(4));
        quick(s, top, R.drawable.ic_back, "Back", tab.canGoBack(), () -> tab.go(-1));
        quick(s, top, R.drawable.ic_forward, "Forward", tab.canGoForward(), () -> tab.go(1));
        quick(s, top, R.drawable.ic_reload, "Reload", !blank, tab::reload);
        quick(s, top, R.drawable.ic_share, "Share", !blank, () -> a.share(url));
        quick(s, top, R.drawable.ic_find, "Find in page", !blank, a::find);
        l.addView(top);
        l.addView(Ui.line(a));
        l.addView(item(s, R.drawable.ic_add, "New tab", null, () -> a.browser.open("about:blank", true)));
        l.addView(item(s, R.drawable.ic_puzzle, "Extensions and scripts", null, () -> new ExtensionSheets(a).list()));
        if (Installer.canInstall(url) || Installer.isGitHub(url)) {
            l.addView(item(s, R.drawable.ic_download, "Install from this page", null, () -> new ExtensionSheets(a).fetch(url)));
        }
        if (!blank) {
            l.addView(check(R.drawable.ic_desktop, "Desktop site", null, tab.isDesktop(), on -> {
                tab.setDesktop(on);
                s.close();
            }));
            l.addView(tab.isChromium() ? item(s, R.drawable.ic_drop, "Open in Blood", "Lighter, with your extensions", () -> tab.setChromium(false))
                    : item(s, R.drawable.ic_play, "Open in Chromium", "For video, sound and pages that don't work", () -> tab.setChromium(true)));
            if (!tab.isChromium()) l.addView(item(s, R.drawable.ic_page, "Save or read this page", "Markdown, text, screenshot, PDF", this::pageTools));
        }
        l.addView(item(s, R.drawable.ic_agent, "Agent access", a.app.agent.isOn() ? "On" : "Playwright, Bloodwright and MCP", this::agent));
        l.addView(item(s, R.drawable.ic_gear, "Settings", null, this::settings));
    }

    private void quick(Sheet s, LinearLayout in, int icon, String says, boolean on, Runnable then) {
        View b = Ui.icon(a, icon, says, v -> {
            s.close();
            then.run();
        });
        Ui.able(b, on);
        in.addView(b, new LinearLayout.LayoutParams(0, a.dp(52), 1));
    }

    interface Turned {
        void to(boolean on);
    }

    private View check(int icon, String title, String more, boolean on, Turned then) {
        return check(a, Ui.roomy(Ui.item(a, icon, title, more, null)), on, then);
    }

    static View check(MainActivity a, LinearLayout row, boolean on, Turned then) {
        Switch w = new Switch(a);
        w.setChecked(on);
        w.setOnCheckedChangeListener((b, yes) -> then.to(yes));
        w.setMinHeight(a.dp(48));
        w.setPadding(a.dp(8), 0, a.dp(8), 0);
        row.addView(w);
        row.setTag(w);
        row.setBackground(Ui.press(a, null, 0));
        row.setOnClickListener(v -> w.toggle());
        return row;
    }

    /* The page as something to keep */

    private void pageTools() {
        Sheet s = sheet("This page", 0);
        LinearLayout l = s.list();
        l.addView(item(s, R.drawable.ic_page, "Read as Markdown", null, () -> read("markdown", "Markdown", ".md")));
        l.addView(item(s, R.drawable.ic_text, "Read as plain text", null, () -> read("text", "Text", ".txt")));
        l.addView(item(s, R.drawable.ic_link, "All links", null, () -> read("links", "Links", ".txt")));
        l.addView(item(s, R.drawable.ic_code, "Source", null, () -> read("html", "Source", ".html")));
        l.addView(item(s, R.drawable.ic_image, "Screenshot of the whole page", "Saved to Downloads", () -> keep(tab.screenshot(true), ".png")));
        l.addView(item(s, R.drawable.ic_download, "Save as PDF", "Saved to Downloads", () -> keep(tab.pdf(), ".pdf")));
    }

    private String fileName(String end) {
        String t = tab.title().startsWith("http") ? MainActivity.host(tab.url()) : tab.title();
        t = t.replaceAll("[\\p{Cntrl}/\\\\:*?\"<>|]+", " ").trim();
        return (t.length() > 80 ? t.substring(0, 80).trim() : t.isEmpty() ? "page" : t) + end;
    }

    private void keep(CompletableFuture<byte[]> file, String end) {
        String name = fileName(end);
        a.toast("Saving " + name);
        App.main(file, bytes -> write(name, bytes), x -> a.toast("That didn't work: " + x.getMessage()));
    }

    private void write(String name, byte[] bytes) {
        new Thread(() -> {
            try {
                Uri u = a.save(name, new ByteArrayInputStream(bytes));
                App.MAIN.post(() -> a.toast("Saved " + name, "Open", () -> a.view(u)));
            } catch (IOException e) {
                App.MAIN.post(() -> a.toast(name + " couldn't be saved"));
            }
        }, "save").start();
    }

    private void read(String how, String title, String end) {
        String name = fileName(end);
        App.main(tab.read(how), text -> {
            Sheet s = sheet(title, 0.85f);
            s.tool(Ui.icon(a, R.drawable.ic_copy, "Copy", v -> a.copy(text)));
            s.tool(Ui.icon(a, R.drawable.ic_share, "Share", v -> a.share(text)));
            s.tool(Ui.icon(a, R.drawable.ic_download, "Save", v -> write(name, text.getBytes(StandardCharsets.UTF_8))));
            ScrollView scroll = new ScrollView(a);
            // Laying out a book's worth of text at once would stall the screen.
            TextView t = Ui.text(a, text.length() > 200_000 ? text.substring(0, 200_000) + "\n…" : text, 14, R.color.ink);
            t.setTextIsSelectable(true);
            t.setPadding(a.dp(20), a.dp(8), a.dp(20), a.dp(24));
            if (!how.equals("text")) t.setTypeface(android.graphics.Typeface.MONOSPACE);
            scroll.addView(t);
            s.body(scroll);
        }, x -> a.toast("That didn't work: " + x.getMessage()));
    }

    /* A long press */

    void thing(PageView v, JSONObject thing, double x, double y) {
        App.main(a.browser.extensions.menu(thing), items -> {
            String link = thing.optString("link"), image = thing.optString("image");
            if (link.isEmpty() && image.isEmpty() && items.isEmpty()) return;
            Sheet s = sheet(link.isEmpty() ? image.isEmpty() ? "Here" : "Image" : thing.optString("label").isEmpty() ? link : thing.optString("label"), 0);
            LinearLayout l = s.list();
            if (link.startsWith("http")) {
                if (Installer.canInstall(link)) l.addView(item(s, R.drawable.ic_puzzle, "Install", link, () -> new ExtensionSheets(a).fetch(link)));
                l.addView(item(s, R.drawable.ic_add, "Open in a new tab", null, () -> {
                    a.browser.open(link, false);
                    a.toast("Opened in a new tab");
                }));
            }
            if (!link.isEmpty()) {
                l.addView(item(s, R.drawable.ic_copy, "Copy the address", link, () -> a.copy(link)));
                l.addView(item(s, R.drawable.ic_share, "Share the link", null, () -> a.share(link)));
            }
            if (image.startsWith("http")) {
                l.addView(item(s, R.drawable.ic_page, "Open the image", null, () -> a.browser.open(image, true)));
                l.addView(item(s, R.drawable.ic_copy, "Copy the image's address", null, () -> a.copy(image)));
            }
            if (thing.optBoolean("hasText")) {
                l.addView(item(s, R.drawable.ic_text, "Select text", null, () -> App.main(v.page().selectWord(x, y), r -> { if (!r.optString("text").isEmpty()) a.selecting.begin(v, thing, r); }, null)));
            }
            for (Extensions.MenuItem i : items) {
                View r = Ui.item(a, Ui.icon(a, i.extension(), 24), (i.checked() ? "✓ " : "") + i.title(), i.extension().name(), w -> {
                    s.close();
                    a.browser.extensions.choose(i, thing);
                });
                Ui.able(r, i.enabled());
                l.addView(r);
            }
        }, null);
    }

    /* Agents */

    private void agent() {
        Agent agent = a.app.agent;
        Sheet s = sheet("Agent access", 0);
        LinearLayout l = s.list();
        View[] details = {null};
        Runnable fill = () -> {
            if (details[0] != null) l.removeView(details[0]);
            details[0] = null;
            if (!agent.isOn()) return;
            LinearLayout d = Ui.column(a);
            d.addView(code("On your computer, with the phone connected by USB", "adb forward tcp:9222 tcp:9222\nadb forward tcp:9223 tcp:9223"));
            d.addView(code("Bloodwright or Playwright", "import { chromium } from 'bloodwright-core';\nconst browser = await chromium.launch({\n  cdpUrl: 'ws://127.0.0.1:9222/?token=" + agent.token() + "'\n});"));
            d.addView(code("MCP, here for Claude Code", "claude mcp add --transport http blood http://127.0.0.1:9223/mcp --header \"Authorization: Bearer " + agent.token() + "\""));
            details[0] = d;
            l.addView(d);
        };
        Switch[] toggle = new Switch[1];
        boolean[] resetting = {false};
        View row = check(R.drawable.ic_agent, "Let a computer use a browser here", "A separate one, without your tabs, sign-ins or extensions", agent.isOn(), on -> {
            if (resetting[0]) return;
            if (on) a.mayNotify();
            new Thread(() -> {
                String wrong = null;
                try {
                    if (on) agent.start();
                    else agent.stop();
                } catch (IOException | RuntimeException e) {
                    wrong = e.getMessage();
                }
                String w = wrong;
                App.MAIN.post(() -> {
                    resetting[0] = true;
                    toggle[0].setChecked(agent.isOn());
                    resetting[0] = false;
                    if (w != null) a.toast("It didn't start: " + w);
                    fill.run();
                });
            }, "agent").start();
        });
        toggle[0] = (Switch) row.getTag();
        l.addView(row);
        fill.run();
    }

    private View code(String title, String text) {
        LinearLayout l = Ui.column(a);
        l.setPadding(a.dp(20), a.dp(12), a.dp(20), 0);
        LinearLayout head = Ui.row(a);
        head.addView(Ui.text(a, title, 13, R.color.muted), new LinearLayout.LayoutParams(0, Ui.WRAP, 1));
        head.addView(Ui.icon(a, R.drawable.ic_copy, "Copy", v -> a.copy(text)));
        l.addView(head);
        HorizontalScrollView h = new HorizontalScrollView(a);
        h.setBackground(Ui.round(a.getColor(R.color.field), a.dp(10)));
        TextView t = Ui.text(a, text, 12, R.color.ink);
        t.setTypeface(android.graphics.Typeface.MONOSPACE);
        t.setPadding(a.dp(12), a.dp(10), a.dp(12), a.dp(10));
        h.addView(t);
        l.addView(h);
        return l;
    }

    /* Settings */

    private void settings() {
        Sheet s = sheet("Settings", 0);
        LinearLayout l = s.list();
        String now = a.app.settings().getString("search", ENGINES[1]);
        int at = java.util.Arrays.asList(ENGINES).indexOf(now);
        l.addView(item(s, R.drawable.ic_search, "Search with", at < 0 ? now : NAMES[at], () -> new AlertDialog.Builder(a).setTitle("Search with").setSingleChoiceItems(NAMES, at, (d, i) -> {
            a.app.settings().edit().putString("search", ENGINES[i]).apply();
            d.dismiss();
            settings();
        }).show()));
        String[] looks = {"dark", "light", "system"}, words = {"Dark", "Light", "Same as the device"};
        int look = java.util.Arrays.asList(looks).indexOf(a.app.theme());
        l.addView(item(s, R.drawable.ic_theme, "Colors", words[look] + ", for the app and for pages that have them", () -> new AlertDialog.Builder(a).setTitle("Colors").setSingleChoiceItems(words, look, (d, i) -> {
            d.dismiss();
            if (i == look) return;
            a.app.settings().edit().putString("theme", looks[i]).apply();
            a.app.applyTheme();
            a.recreate();
        }).show()));
        l.addView(check(R.drawable.ic_play, "Video sites in Chromium", "Blood has no video or sound, so YouTube and others open in Android's own Chromium", a.app.settings().getBoolean("video", true),
                on -> a.app.settings().edit().putBoolean("video", on).apply()));
        l.addView(check(R.drawable.ic_pause, "Keep playing in the background", "For Chromium tabs opened from now on", a.app.settings().getBoolean("background", true),
                on -> a.app.settings().edit().putBoolean("background", on).apply()));
        l.addView(item(s, R.drawable.ic_globe, "Make this the default browser", null, () -> a.startActivity(new Intent(android.provider.Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS))));
        l.addView(item(s, R.drawable.ic_trash, "Clear browsing data", "Cookies, cached files, site data and history", () -> new AlertDialog.Builder(a).setTitle("Clear browsing data?")
                .setMessage("Cookies, cached files and site data will be deleted and your history will be cleared. You'll be signed out of websites. Extensions, scripts and what they keep stay.").setNegativeButton("Cancel", null).setPositiveButton("Clear", (d, w) -> clear()).show()));
        TextView t = Ui.text(a, "Blood Browser for Android " + Browser.VERSION + "\nEngine: Blood Browser 0.1.12 by context.dev, MIT license", 12, R.color.muted);
        t.setPadding(a.dp(20), a.dp(16), a.dp(20), 0);
        l.addView(t);
        l.addView(item(s, R.drawable.ic_info, "Licenses", null, this::licenses));
    }

    private void clear() {
        List<String> urls = new ArrayList<>();
        for (History.Page p : a.app.history().find("", Integer.MAX_VALUE)) urls.add(p.url());
        a.app.history().clear();
        CookieManager.getInstance().removeAllCookies(null);
        WebStorage.getInstance().deleteAllData();
        App.main(a.browser.clearData(urls), v -> a.toast("Browsing data cleared"), x -> a.toast("That didn't work: " + x.getMessage()));
    }

    private void licenses() {
        Sheet s = sheet("Licenses", 0.85f);
        ScrollView scroll = new ScrollView(a);
        TextView t = Ui.text(a, "", 12, R.color.ink);
        t.setPadding(a.dp(20), a.dp(8), a.dp(20), a.dp(24));
        try (java.io.InputStream in = a.getAssets().open("licenses.txt")) {
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            android.os.FileUtils.copy(in, out);
            t.setText(out.toString());
        } catch (IOException e) {
            t.setText("This build has none.");
        }
        scroll.addView(t);
        s.body(scroll);
    }
}
