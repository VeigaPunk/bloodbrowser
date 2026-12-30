package app.bloodbrowser;

import android.annotation.SuppressLint;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ClipDescription;
import android.content.res.ColorStateList;
import android.graphics.Rect;
import android.view.ActionMode;
import android.view.Gravity;
import android.view.Menu;
import android.view.MenuItem;
import android.view.MotionEvent;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;

import org.json.JSONObject;

import java.util.List;

import app.bloodbrowser.core.Extensions;
import app.bloodbrowser.core.Session;

/** The two handles of a selection and the bar of what can be done with it. */
final class Selecting {
    private final MainActivity a;
    private final FrameLayout stage;
    private final ImageView first, last;
    private PageView view;
    private JSONObject thing, now;
    private ActionMode mode;
    private List<Extensions.MenuItem> items = List.of();
    private boolean asking;

    Selecting(MainActivity a, FrameLayout stage) {
        this.a = a;
        this.stage = stage;
        first = handle(false);
        last = handle(true);
    }

    @SuppressLint("ClickableViewAccessibility")
    private ImageView handle(boolean end) {
        ImageView v = new ImageView(a);
        v.setImageResource(R.drawable.ic_drop);
        v.setImageTintList(ColorStateList.valueOf(a.getColor(R.color.accent)));
        int pad = a.dp(12);
        v.setPadding(pad, 0, pad, pad * 2);
        v.setContentDescription(end ? "End of the selection" : "Start of the selection");
        v.setVisibility(View.GONE);
        stage.addView(v, Ui.at(a.dp(48), a.dp(48), Gravity.TOP | Gravity.LEFT));
        v.setOnTouchListener((w, e) -> {
            if (view == null || now == null) return false;
            if (e.getActionMasked() == MotionEvent.ACTION_DOWN && mode != null) mode.hide(60_000);
            if (e.getActionMasked() == MotionEvent.ACTION_UP || e.getActionMasked() == MotionEvent.ACTION_CANCEL) {
                if (mode != null) mode.hide(0);
                return true;
            }
            if (asking || e.getActionMasked() != MotionEvent.ACTION_MOVE) return true;
            int[] at = new int[2];
            view.getLocationOnScreen(at);
            // The letters are above the finger that holds the handle.
            float x = e.getRawX() - at[0], y = e.getRawY() - at[1] - a.dp(28);
            asking = true;
            App.main(view.page().dragSelection(end, view.x(x), view.y(y)), s -> {
                asking = false;
                if (now != null && !s.optString("text").isEmpty()) show(s);
            }, z -> asking = false);
            return true;
        });
        return v;
    }

    boolean isOn() {
        return now != null;
    }

    void begin(PageView v, JSONObject thing, JSONObject selection) {
        end();
        // A panel's page has its own window, without handles.
        view = v;
        this.thing = thing;
        show(selection);
        App.main(a.browser.extensions.menu(described()), list -> {
            if (now == null) return;
            items = list;
            mode = v.startActionMode(new Bar(), ActionMode.TYPE_FLOATING);
        }, null);
    }

    private JSONObject described() {
        try {
            return new JSONObject(thing.toString()).put("text", now.optString("text"));
        } catch (org.json.JSONException e) {
            return thing;
        }
    }

    private void show(JSONObject s) {
        now = s;
        boolean here = view.getParent() == stage;
        place(first, here ? s.optJSONObject("start") : null);
        place(last, here ? s.optJSONObject("end") : null);
        if (mode != null) {
            mode.invalidateContentRect();
            mode.invalidate();
        }
    }

    private boolean hasClipboardText() {
        ClipboardManager cm = a.getSystemService(ClipboardManager.class);
        ClipDescription d = cm == null || !cm.hasPrimaryClip() ? null : cm.getPrimaryClipDescription();
        return d != null && (d.hasMimeType(ClipDescription.MIMETYPE_TEXT_PLAIN) || d.hasMimeType(ClipDescription.MIMETYPE_TEXT_HTML));
    }

    private String clipboardText() {
        ClipboardManager cm = a.getSystemService(ClipboardManager.class);
        ClipData c = cm == null ? null : cm.getPrimaryClip();
        if (c == null || c.getItemCount() == 0) return "";
        CharSequence text = c.getItemAt(0).coerceToText(a);
        return text == null ? "" : text.toString();
    }

    private void place(View h, JSONObject p) {
        h.setVisibility(p == null ? View.GONE : View.VISIBLE);
        if (p == null) return;
        h.bringToFront();
        h.setTranslationX(view.screenX(p.optDouble("x")) - a.dp(24));
        h.setTranslationY(view.screenY(p.optDouble("y")));
    }

    void end() {
        if (now == null) return;
        hide();
        if (view.page() != null) view.page().clearSelection();
    }

    private void hide() {
        now = null;
        first.setVisibility(View.GONE);
        last.setVisibility(View.GONE);
        if (mode != null) mode.finish();
        mode = null;
        items = List.of();
    }

    private final class Bar extends ActionMode.Callback2 {
        @Override
        public boolean onCreateActionMode(ActionMode m, Menu menu) {
            menu.add(0, 1, 0, android.R.string.copy);
            if (now != null && now.optBoolean("field")) menu.add(0, 5, 1, android.R.string.paste);
            menu.add(0, 2, 2, "Search");
            menu.add(0, 3, 3, "Share");
            menu.add(0, 4, 4, android.R.string.selectAll);
            for (int i = 0; i < items.size(); i++) menu.add(1, 100 + i, 10 + i, items.get(i).title());
            return onPrepareActionMode(m, menu);
        }

        @Override
        public boolean onPrepareActionMode(ActionMode m, Menu menu) {
            String text = now == null ? "" : now.optString("text");
            MenuItem copy = menu.findItem(1), search = menu.findItem(2), share = menu.findItem(3), paste = menu.findItem(5);
            if (copy != null) copy.setEnabled(!text.isEmpty());
            if (search != null) search.setEnabled(!text.isEmpty());
            if (share != null) share.setEnabled(!text.isEmpty());
            if (paste != null) paste.setEnabled(hasClipboardText());
            return true;
        }

        @Override
        public boolean onActionItemClicked(ActionMode m, MenuItem i) {
            if (now == null) return true;
            String text = now.optString("text");
            switch (i.getItemId()) {
                case 1 -> { if (!text.isEmpty()) a.copy(text); }
                case 2 -> {
                    if (text.isEmpty()) return true;
                    end();
                    a.browser.open(a.app.settings().getString("search", Menus.ENGINES[1]).replace("%s", android.net.Uri.encode(text)), true);
                }
                case 3 -> { if (!text.isEmpty()) a.share(text); }
                case 4 -> {
                    if (view.page() != null) App.main(view.page().selectAll(), s -> { if (now != null) show(s); }, null);
                    return true;
                }
                case 5 -> {
                    if (!i.isEnabled() || view.page() == null) return true;
                    String paste = clipboardText();
                    if (paste.isEmpty()) return true;
                    Session page = view.page();
                    page.type(paste);
                    view.pasted();
                    hide();
                    return true;
                }
                default -> {
                    if (i.getItemId() < 100 || i.getItemId() - 100 >= items.size()) return true;
                    a.browser.extensions.choose(items.get(i.getItemId() - 100), described());
                }
            }
            end();
            return true;
        }

        @Override
        public void onDestroyActionMode(ActionMode m) {
            mode = null;
        }

        @Override
        public void onGetContentRect(ActionMode m, View v, Rect out) {
            JSONObject r = now == null ? null : now.optJSONObject("rect");
            if (r == null) return;
            float x = view.screenX(r.optDouble("x")), y = view.screenY(r.optDouble("y"));
            out.set((int) x, (int) y, (int) view.screenX(r.optDouble("x") + r.optDouble("width")), (int) view.screenY(r.optDouble("y") + r.optDouble("height")) + a.dp(36));
        }
    }
}
