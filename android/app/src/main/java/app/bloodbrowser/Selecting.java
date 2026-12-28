package app.bloodbrowser;

import android.annotation.SuppressLint;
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
        if (mode != null) mode.invalidateContentRect();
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
        now = null;
        first.setVisibility(View.GONE);
        last.setVisibility(View.GONE);
        if (mode != null) mode.finish();
        mode = null;
        if (view.page() != null) view.page().clearSelection();
        items = List.of();
    }

    private final class Bar extends ActionMode.Callback2 {
        @Override
        public boolean onCreateActionMode(ActionMode m, Menu menu) {
            menu.add(0, 1, 0, android.R.string.copy);
            menu.add(0, 2, 1, "Search");
            menu.add(0, 3, 2, "Share");
            menu.add(0, 4, 3, android.R.string.selectAll);
            for (int i = 0; i < items.size(); i++) menu.add(1, 100 + i, 10 + i, items.get(i).title());
            return true;
        }

        @Override
        public boolean onPrepareActionMode(ActionMode m, Menu menu) {
            return false;
        }

        @Override
        public boolean onActionItemClicked(ActionMode m, MenuItem i) {
            if (now == null) return true;
            String text = now.optString("text");
            switch (i.getItemId()) {
                case 1 -> a.copy(text);
                case 2 -> {
                    end();
                    a.browser.open(a.app.settings().getString("search", Menus.ENGINES[1]).replace("%s", android.net.Uri.encode(text)), true);
                }
                case 3 -> a.share(text);
                case 4 -> {
                    App.main(view.page().selectAll(), s -> { if (now != null) show(s); }, null);
                    return true;
                }
                default -> a.browser.extensions.choose(items.get(i.getItemId() - 100), described());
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
