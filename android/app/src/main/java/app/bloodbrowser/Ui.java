package app.bloodbrowser;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.File;

import app.bloodbrowser.core.Extension;

/** The few pieces every screen of the app is made of. */
final class Ui {
    static final int FILL = ViewGroup.LayoutParams.MATCH_PARENT, WRAP = ViewGroup.LayoutParams.WRAP_CONTENT;

    private Ui() {}

    static int dp(Context c, float v) {
        return Math.round(v * c.getResources().getDisplayMetrics().density);
    }

    static LinearLayout column(Context c) {
        LinearLayout l = new LinearLayout(c);
        l.setOrientation(LinearLayout.VERTICAL);
        return l;
    }

    static LinearLayout row(Context c) {
        LinearLayout l = new LinearLayout(c);
        l.setGravity(Gravity.CENTER_VERTICAL);
        return l;
    }

    static TextView text(Context c, CharSequence s, float size, int color) {
        TextView t = new TextView(c);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, size);
        t.setTextColor(c.getColor(color));
        return t;
    }

    static TextView title(Context c, CharSequence s) {
        TextView t = text(c, s, 20, R.color.ink);
        t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return t;
    }

    static TextView line(TextView t) {
        t.setSingleLine();
        t.setEllipsize(TextUtils.TruncateAt.END);
        return t;
    }

    static GradientDrawable round(int color, float radius) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(radius);
        return d;
    }

    static Drawable press(Context c, Drawable under, float radius) {
        int ripple = c.getColor(R.color.ink) & 0x00ffffff | 0x22000000;
        return new RippleDrawable(ColorStateList.valueOf(ripple), under, round(Color.WHITE, radius));
    }

    static ImageButton icon(Context c, int drawable, String says, View.OnClickListener click) {
        ImageButton b = new ImageButton(c);
        b.setImageResource(drawable);
        b.setImageTintList(ColorStateList.valueOf(c.getColor(R.color.ink)));
        b.setBackground(press(c, null, dp(c, 24)));
        b.setContentDescription(says);
        b.setTooltipText(says);
        b.setOnClickListener(click);
        b.setMinimumWidth(dp(c, 48));
        b.setMinimumHeight(dp(c, 48));
        return b;
    }

    static void able(View v, boolean on) {
        v.setEnabled(on);
        v.setAlpha(on ? 1 : 0.35f);
    }

    static TextView button(Context c, String label, boolean main, View.OnClickListener click) {
        TextView t = text(c, label, 15, main ? R.color.on_accent : R.color.ink);
        t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        t.setGravity(Gravity.CENTER);
        // The view's own least height: a text view forgets its when told to keep to one line.
        t.setMinimumHeight(dp(c, 48));
        t.setMinHeight(dp(c, 48));
        t.setPadding(dp(c, 20), 0, dp(c, 20), 0);
        t.setBackground(press(c, round(c.getColor(main ? R.color.accent : R.color.field), dp(c, 24)), dp(c, 24)));
        t.setOnClickListener(click);
        t.setFocusable(true);
        t.setAccessibilityDelegate(BUTTON);
        return t;
    }

    /** For a button that shares a row: its words stay on one line and get smaller before they are cut. */
    static <T extends TextView> T fit(T t) {
        Context c = t.getContext();
        int pad = dp(c, 12);
        t.setSingleLine();
        t.setEllipsize(TextUtils.TruncateAt.END);
        t.setPadding(pad, 0, pad, 0);
        float full = t.getTextSize();
        t.addOnLayoutChangeListener((v, l, top, r, b, ol, ot, or, ob) -> {
            if (r - l == or - ol) return;
            Paint p = new Paint(t.getPaint());
            p.setTextSize(full);
            float room = r - l - 2f * pad, need = p.measureText(t.getText().toString());
            float size = need > room && room > 0 ? Math.max(full * 0.8f, full * room / need) : full;
            if (size != t.getTextSize()) t.post(() -> t.setTextSize(TypedValue.COMPLEX_UNIT_PX, size));
        });
        return t;
    }

    /** Lets a row's title take a second line where the screen is narrow. */
    static <T extends ViewGroup> T roomy(T row) {
        for (int i = 0; i < row.getChildCount(); i++) {
            if (row.getChildAt(i) instanceof LinearLayout words && words.getChildCount() > 0 && words.getChildAt(0) instanceof TextView t) {
                t.setSingleLine(false);
                t.setMaxLines(2);
            }
        }
        return row;
    }

    static final View.AccessibilityDelegate BUTTON = new View.AccessibilityDelegate() {
        @Override
        public void onInitializeAccessibilityNodeInfo(View v, android.view.accessibility.AccessibilityNodeInfo i) {
            super.onInitializeAccessibilityNodeInfo(v, i);
            i.setClassName("android.widget.Button");
        }
    };

    /** An icon, a line and maybe a second one; the whole row is the target. */
    static LinearLayout item(Context c, int icon, CharSequence title, CharSequence more, View.OnClickListener click) {
        ImageView i = null;
        if (icon != 0) {
            i = new ImageView(c);
            i.setImageResource(icon);
            i.setImageTintList(ColorStateList.valueOf(c.getColor(R.color.ink)));
        }
        return item(c, i, title, more, click);
    }

    static LinearLayout item(Context c, View icon, CharSequence title, CharSequence more, View.OnClickListener click) {
        LinearLayout r = row(c);
        r.setMinimumHeight(dp(c, 56));
        r.setPadding(dp(c, 20), dp(c, 8), dp(c, 12), dp(c, 8));
        if (icon != null) {
            LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(dp(c, 24), dp(c, 24));
            p.setMarginEnd(dp(c, 18));
            r.addView(icon, p);
        }
        LinearLayout words = column(c);
        words.addView(line(text(c, title, 16, R.color.ink)));
        if (more != null && more.length() > 0) {
            TextView m = text(c, more, 13, R.color.muted);
            m.setMaxLines(2);
            m.setEllipsize(TextUtils.TruncateAt.END);
            words.addView(m);
        }
        r.addView(words, new LinearLayout.LayoutParams(0, WRAP, 1));
        if (click != null) {
            r.setBackground(press(c, null, 0));
            r.setOnClickListener(click);
        }
        return r;
    }

    static View line(Context c) {
        View v = new View(c);
        v.setBackgroundColor(c.getColor(R.color.line));
        v.setLayoutParams(new LinearLayout.LayoutParams(FILL, Math.max(1, dp(c, 1) / 2)));
        return v;
    }

    /** An extension's own icon, or its first letter where it has none that can be shown. */
    static ImageView icon(Context c, Extension e, int size) {
        ImageView v = new ImageView(c);
        v.setImageDrawable(picture(c, e, size));
        return v;
    }

    static Drawable picture(Context c, Extension e, int size) {
        int px = dp(c, size);
        File f = e.icon(px);
        Bitmap b = f == null ? null : BitmapFactory.decodeFile(f.getPath());
        if (b == null) {
            b = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888);
            Canvas k = new Canvas(b);
            Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
            p.setColor(c.getColor(R.color.field));
            k.drawRoundRect(0, 0, px, px, px / 4f, px / 4f, p);
            p.setColor(c.getColor(R.color.ink));
            p.setTextAlign(Paint.Align.CENTER);
            p.setTextSize(px * (e.isScript() ? 0.42f : 0.55f));
            p.setTypeface(Typeface.create(e.isScript() ? "monospace" : "sans-serif-medium", Typeface.BOLD));
            String s = e.isScript() ? "JS" : e.name().substring(0, e.name().offsetByCodePoints(0, 1)).toUpperCase(java.util.Locale.getDefault());
            k.drawText(s, px / 2f, px / 2f - (p.ascent() + p.descent()) / 2, p);
        }
        return new BitmapDrawable(c.getResources(), b);
    }

    static LinearLayout.LayoutParams wide(Context c, float top, float side) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(FILL, WRAP);
        p.setMargins(dp(c, side), dp(c, top), dp(c, side), 0);
        return p;
    }

    static FrameLayout.LayoutParams at(int width, int height, int gravity) {
        return new FrameLayout.LayoutParams(width, height, gravity);
    }
}
