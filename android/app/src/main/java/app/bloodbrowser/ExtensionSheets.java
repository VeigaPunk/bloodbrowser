package app.bloodbrowser;

import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.net.Uri;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import app.bloodbrowser.core.Extension;
import app.bloodbrowser.core.Extensions;
import app.bloodbrowser.core.Installer;
import app.bloodbrowser.core.Match;

/** Everything about extensions and scripts: using, adding, checking and removing them. */
final class ExtensionSheets {
    /** Redraws the open list after a change. */
    static Runnable changed;

    private final MainActivity a;
    private final Extensions all;

    ExtensionSheets(MainActivity a) {
        this.a = a;
        all = a.browser.extensions;
    }

    /* Using */

    void list() {
        Sheet s = new Sheet(a, "Extensions and scripts", 0, true, () -> changed = null);
        a.root.addView(s);
        LinearLayout l = s.list();
        changed = () -> App.main(all.list(), list -> fill(s, l, list), null);
        changed.run();
    }

    private void fill(Sheet s, LinearLayout l, List<Extension> list) {
        l.removeAllViews();
        if (list.isEmpty()) {
            TextView t = Ui.text(a, "Extensions made for Chrome or Firefox, and userscripts, work on your pages here. Add one from a store, GitHub, Greasy Fork or a file.", 15, R.color.muted);
            t.setPadding(a.dp(20), a.dp(4), a.dp(20), a.dp(12));
            l.addView(t);
        }
        for (Extension e : list) {
            String badge = e.enabled() && a.tab != null ? e.badge(a.tab.id) : "";
            String more = !e.enabled() ? "Off" : e.isScript() ? "Script · " + String.join(", ", shorten(e.sites())) : badge.isEmpty() ? e.version() : badge;
            LinearLayout r = Ui.item(a, Ui.icon(a, e, 24), e.name(), more, v -> {
                if (e.enabled() && e.hasAction()) {
                    s.close();
                    all.click(e);
                } else details(e);
            });
            if (!e.enabled()) r.setAlpha(0.6f);
            r.addView(Ui.icon(a, R.drawable.ic_gear, "About " + e.name(), v -> details(e)));
            l.addView(r);
        }
        LinearLayout b = Ui.row(a);
        b.addView(Ui.fit(Ui.button(a, "Add from a link", true, v -> {
            s.close();
            add();
        })), new LinearLayout.LayoutParams(0, Ui.WRAP, 1));
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0, Ui.WRAP, 1);
        p.setMarginStart(a.dp(10));
        b.addView(Ui.fit(Ui.button(a, "Add from a file", false, v -> {
            s.close();
            choose();
        })), p);
        l.addView(b, Ui.wide(a, 12, 20));
    }

    private static List<String> shorten(List<String> sites) {
        return sites.stream().map(x -> x.equals("*://*/*") || x.equals("<all_urls>") || x.equals("*") ? "all sites" : x.replaceFirst("^[^:]*://", "").replaceFirst("/\\*?$", "")).distinct().limit(3).collect(java.util.stream.Collectors.toList());
    }

    /* Adding */

    void add() {
        Sheet s = new Sheet(a, "Add an extension or script", 0, true, null);
        LinearLayout l = s.list();
        EditText f = new EditText(a);
        f.setBackground(Ui.round(a.getColor(R.color.field), a.dp(14)));
        f.setPadding(a.dp(16), a.dp(12), a.dp(16), a.dp(12));
        f.setHint("Link, or a GitHub owner/repository");
        f.setHintTextColor(a.getColor(R.color.muted));
        f.setTextColor(a.getColor(R.color.ink));
        f.setTextSize(16);
        f.setSingleLine();
        f.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        f.setImeOptions(EditorInfo.IME_ACTION_GO | EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        Runnable go = () -> {
            String text = f.getText().toString().trim();
            if (text.isEmpty()) {
                ClipData c = a.getSystemService(ClipboardManager.class).getPrimaryClip();
                if (c != null && c.getItemCount() > 0) f.setText(String.valueOf(c.getItemAt(0).coerceToText(a)).trim());
                f.setSelection(f.length());
                return;
            }
            s.close();
            a.getSystemService(android.view.inputmethod.InputMethodManager.class).hideSoftInputFromWindow(f.getWindowToken(), 0);
            fetch(text);
        };
        f.setOnEditorActionListener((v, i, e) -> {
            go.run();
            return true;
        });
        l.addView(f, Ui.wide(a, 4, 20));
        TextView get = Ui.button(a, "Paste", true, v -> go.run());
        f.addTextChangedListener(new android.text.TextWatcher() {
            public void beforeTextChanged(CharSequence c, int x, int y, int z) { }
            public void onTextChanged(CharSequence c, int x, int y, int z) { }
            public void afterTextChanged(android.text.Editable e) { get.setText(e.length() == 0 ? "Paste" : "Get it"); }
        });
        l.addView(get, Ui.wide(a, 12, 20));
        TextView t = Ui.text(a, "Works with the Chrome Web Store, Edge Add-ons, Firefox Add-ons, GitHub, Greasy Fork, and links to .crx, .xpi, .zip and .js files.", 13, R.color.muted);
        l.addView(t, Ui.wide(a, 12, 20));
        LinearLayout.LayoutParams p = Ui.wide(a, 12, 0);
        l.addView(Ui.item(a, R.drawable.ic_file, "Choose a file", ".crx, .xpi, .zip or .js", v -> {
            s.close();
            choose();
        }), p);
        l.addView(Ui.item(a, R.drawable.ic_code, "Write a script", "Paste or type JavaScript", v -> {
            s.close();
            write();
        }));
        for (String[] store : new String[][] {{"Browse the Chrome Web Store", "https://chromewebstore.google.com/category/extensions"}, {"Browse Greasy Fork", "https://greasyfork.org/scripts"}}) {
            l.addView(Ui.item(a, R.drawable.ic_globe, store[0], MainActivity.host(store[1]), v -> {
                s.close();
                a.browser.open(store[1], true);
            }));
        }
        a.root.addView(s);
    }

    void choose() {
        a.pick(false, uris -> { if (!uris.isEmpty()) open(uris.get(0)); });
    }

    private void write() {
        Sheet s = new Sheet(a, "New script", 0.95f, true, null);
        EditText f = new EditText(a);
        f.setBackground(null);
        f.setTypeface(android.graphics.Typeface.MONOSPACE);
        f.setTextSize(14);
        f.setTextColor(a.getColor(R.color.ink));
        f.setHintTextColor(a.getColor(R.color.muted));
        f.setGravity(Gravity.TOP);
        f.setPadding(a.dp(20), a.dp(8), a.dp(20), a.dp(8));
        f.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        f.setHint("// ==UserScript==\n// @name   My script\n// @match  https://example.com/*\n// ==/UserScript==\n\ndocument.body.style.background = 'gold';");
        s.body(f);
        s.panel.addView(Ui.button(a, "Continue", true, v -> {
            String text = f.getText().toString();
            if (text.trim().isEmpty()) return;
            s.close();
            wait(all.open(text.getBytes(java.nio.charset.StandardCharsets.UTF_8), "My script.user.js"));
        }), Ui.wide(a, 8, 20));
        s.panel.setPadding(0, 0, 0, a.dp(16));
        a.root.addView(s);
        f.requestFocus();
    }

    void fetch(String address) {
        wait(all.fetch(address));
    }

    private static final long MOST_FILE = 128L << 20;

    /** From a file manager, a share sheet or the picker. */
    void open(Uri file) {
        String name = a.name(file);
        CompletableFuture<byte[]> bytes = new CompletableFuture<>();
        AtomicBoolean cancelled = new AtomicBoolean();
        AtomicReference<InputStream> live = new AtomicReference<>();
        new Thread(() -> {
            try (InputStream in = a.getContentResolver().openInputStream(file); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                if (in == null) throw new IOException("That file can't be read");
                live.set(in);
                if (cancelled.get()) throw new IOException("Cancelled");
                byte[] buffer = new byte[65536];
                long size = 0;
                for (int n; (n = in.read(buffer)) > 0; ) {
                    if (cancelled.get()) throw new IOException("Cancelled");
                    size += n;
                    if (size > MOST_FILE) throw new IOException("Files over 128 MB can't be added here");
                    out.write(buffer, 0, n);
                }
                if (cancelled.get()) throw new IOException("Cancelled");
                bytes.complete(out.toByteArray());
            } catch (IOException | SecurityException e) {
                bytes.completeExceptionally(e);
            } finally {
                live.set(null);
            }
        }, "read").start();
        wait(bytes.thenCompose(b -> {
            if (!cancelled.get()) return all.open(b, name);
            CompletableFuture<Installer.Candidate> no = new CompletableFuture<>();
            no.completeExceptionally(new IOException("Cancelled"));
            return no;
        }), () -> {
            cancelled.set(true);
            InputStream in = live.get();
            if (in != null) new Thread(() -> {
                try {
                    in.close();
                } catch (IOException e) {
                    // The reader closes it too.
                }
            }, "close").start();
        });
    }

    private void wait(CompletableFuture<Installer.Candidate> coming) {
        wait(coming, null);
    }

    private void wait(CompletableFuture<Installer.Candidate> coming, Runnable cancel) {
        boolean[] gone = {false};
        Sheet s = new Sheet(a, "Getting it ready", 0, true, () -> {
            gone[0] = true;
            if (cancel != null) cancel.run();
        });
        FrameLayout f = new FrameLayout(a);
        f.setPadding(0, a.dp(12), 0, a.dp(32));
        ProgressBar p = new ProgressBar(a);
        p.setIndeterminateTintList(android.content.res.ColorStateList.valueOf(a.getColor(R.color.accent)));
        f.addView(p, Ui.at(a.dp(40), a.dp(40), Gravity.CENTER));
        s.panel.addView(f);
        a.root.addView(s);
        App.main(coming, c -> {
            if (gone[0]) {
                all.discard(c);
                return;
            }
            s.close();
            offer(c);
        }, x -> {
            if (gone[0]) return;
            s.close();
            new AlertDialog.Builder(a).setTitle("Nothing to install").setMessage(x.getMessage() == null ? x.toString() : x.getMessage()).setPositiveButton("OK", null).show();
        });
    }

    /** One look at what it is and may do, one tap to have it. */
    private void offer(Installer.Candidate c) {
        Extension e = c.extension;
        boolean[] done = {false};
        Sheet s = new Sheet(a, c.replaces == null ? "Install this?" : "Update this?", 0, true, () -> { if (!done[0]) all.discard(c); });
        LinearLayout l = s.list();
        l.addView(head(e, c.replaces == null ? e.version() : c.replaces + " → " + e.version()));
        about(l, e);
        LinearLayout b = Ui.row(a);
        b.addView(Ui.fit(Ui.button(a, "Cancel", false, v -> s.close())), new LinearLayout.LayoutParams(0, Ui.WRAP, 1));
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0, Ui.WRAP, 1);
        p.setMarginStart(a.dp(10));
        b.addView(Ui.fit(Ui.button(a, c.replaces == null ? "Install" : "Update", true, v -> {
            done[0] = true;
            s.close();
            App.main(all.install(c), got -> a.toast(got.name() + " is ready", got.hasAction() ? "Open" : got.isScript() ? null : "Show", () -> {
                if (got.hasAction()) all.click(got);
                else details(got);
            }), x -> a.toast("It couldn't be installed: " + x.getMessage()));
        })), p);
        LinearLayout.LayoutParams bottom = Ui.wide(a, 20, 20);
        bottom.bottomMargin = a.dp(16);
        l.addView(b, bottom);
        a.root.addView(s);
    }

    private View head(Extension e, String version) {
        LinearLayout r = Ui.row(a);
        r.setPadding(a.dp(20), a.dp(4), a.dp(20), a.dp(8));
        ImageView i = Ui.icon(a, e, 48);
        r.addView(i, new LinearLayout.LayoutParams(a.dp(48), a.dp(48)));
        LinearLayout w = Ui.column(a);
        w.setPadding(a.dp(16), 0, 0, 0);
        TextView n = Ui.text(a, e.name(), 17, R.color.ink);
        n.setTypeface(android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL));
        w.addView(n);
        w.addView(Ui.text(a, (e.isScript() ? "Script" : "Extension") + (version.isEmpty() ? "" : " · " + version), 13, R.color.muted));
        r.addView(w, new LinearLayout.LayoutParams(0, Ui.WRAP, 1));
        return r;
    }

    private void about(LinearLayout l, Extension e) {
        if (!e.description().isEmpty()) l.addView(Ui.text(a, e.description(), 15, R.color.ink), Ui.wide(a, 4, 20));
        part(l, "It can", e.grantsInWords());
        part(l, "Not available here", e.missing());
        if (!e.source().isEmpty()) {
            TextView t = Ui.line(Ui.text(a, "From " + e.source().replaceFirst("^https?://", ""), 13, R.color.muted));
            l.addView(t, Ui.wide(a, 14, 20));
        }
    }

    private void part(LinearLayout l, String title, List<String> lines) {
        if (lines.isEmpty()) return;
        l.addView(Ui.text(a, title, 13, R.color.muted), Ui.wide(a, 14, 20));
        for (String x : lines) {
            android.text.SpannableString t = new android.text.SpannableString("•  " + x);
            // Lines after the first start under the words, not under the dot.
            t.setSpan(new android.text.style.LeadingMarginSpan.Standard(0, Math.round(Ui.text(a, "", 15, R.color.ink).getPaint().measureText("•  "))), 0, t.length(), 0);
            l.addView(Ui.text(a, t, 15, R.color.ink), Ui.wide(a, 4, 20));
        }
    }

    /* One of them */

    void details(Extension e) {
        Sheet s = new Sheet(a, "About", 0, true, null);
        LinearLayout l = s.list();
        LinearLayout h = (LinearLayout) head(e, e.version());
        l.addView(Menus.check(a, h, e.enabled(), on -> all.enable(e, on)));
        about(l, e);
        l.addView(new View(a), new LinearLayout.LayoutParams(Ui.FILL, a.dp(12)));
        App.main(all.actionMenu(e), items -> {
            int at = l.getChildCount();
            for (Extensions.MenuItem i : items) {
                l.addView(Ui.item(a, R.drawable.ic_play, i.title(), null, v -> {
                    s.close();
                    all.choose(i, new org.json.JSONObject());
                }), at++);
            }
            for (Map.Entry<String, String> c : all.commands(e).entrySet()) {
                l.addView(Ui.item(a, R.drawable.ic_play, c.getValue(), null, v -> {
                    s.close();
                    all.command(e, c.getKey());
                }), at++);
            }
            if (e.enabled() && e.hasOptions()) l.addView(Ui.item(a, R.drawable.ic_gear, "Options", null, v -> {
                shut();
                all.openOptions(e);
            }));
            if (e.isScript()) l.addView(Ui.item(a, R.drawable.ic_page, "Sites it runs on", String.join(", ", e.sites()), v -> sites(s, e)));
            if (e.source().contains("://")) l.addView(Ui.item(a, R.drawable.ic_reload, "Look for an update", null, v -> {
                a.toast("Looking for an update");
                App.main(all.update(e), c -> {
                    if (c == null) {
                        a.toast(e.name() + " is up to date");
                        return;
                    }
                    s.close();
                    offer(c);
                }, x -> a.toast("That didn't work: " + x.getMessage()));
            }));
            l.addView(Ui.item(a, R.drawable.ic_trash, "Remove", null, v -> new AlertDialog.Builder(a).setTitle("Remove " + e.name() + "?").setMessage("What it has saved goes too.")
                    .setNegativeButton("Cancel", null).setPositiveButton("Remove", (d, w) -> {
                        s.close();
                        all.remove(e);
                    }).show()));
        }, null);
        a.root.addView(s);
    }

    /** Closes every sheet, for a page that comes to the front. */
    private void shut() {
        for (int i = 0; i < a.root.getChildCount(); i++) if (a.root.getChildAt(i) instanceof Sheet s) s.close();
    }

    private void sites(Sheet from, Extension e) {
        EditText f = new EditText(a);
        f.setText(String.join("\n", e.sites()));
        f.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        FrameLayout box = new FrameLayout(a);
        box.setPadding(a.dp(20), 0, a.dp(20), 0);
        box.addView(f);
        AlertDialog dialog = new AlertDialog.Builder(a).setTitle("Sites it runs on").setMessage("One pattern a line, such as *://*.example.com/*").setView(box).setNegativeButton("Cancel", null).setPositiveButton("Save", null).setNeutralButton("Script's own", (d, w) -> {
            from.close();
            all.setSites(e, List.of());
        }).show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            List<String> sites = new ArrayList<>();
            for (String token : f.getText().toString().trim().split("\\s+")) {
                if (token.isEmpty()) continue;
                String p = token.equals("*") ? "*://*/*" : token;
                if (!p.contains("://") && !p.equals("<all_urls>") && !(p.length() > 2 && p.startsWith("/") && p.endsWith("/"))) p = "*://" + p;
                if (p.length() > 2 && p.startsWith("/") && p.endsWith("/")) {
                    try {
                        java.util.regex.Pattern.compile(p.substring(1, p.length() - 1));
                    } catch (java.util.regex.PatternSyntaxException x) {
                        f.setError("Not a site pattern: " + token);
                        return;
                    }
                } else if (Match.regex(p) == null) {
                    f.setError("Not a site pattern: " + token);
                    return;
                }
                sites.add(p);
            }
            dialog.dismiss();
            from.close();
            all.setSites(e, sites);
        });
    }
}
