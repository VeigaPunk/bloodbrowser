package app.bloodbrowser;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewConfiguration;
import android.view.animation.PathInterpolator;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;

/** A panel that comes up from the bottom, within a thumb's reach. Drag its top to size or close it. */
final class Sheet extends FrameLayout {
    private static final PathInterpolator EASE = new PathInterpolator(0.2f, 0, 0, 1);

    final LinearLayout panel;
    private final LinearLayout head;
    private final Runnable closed;
    private boolean closing;
    /** Its height as a part of the screen; 0 lets the content decide. */
    private float part;

    /** @param scrim whether the page behind is dimmed and out of reach */
    Sheet(Context c, String title, float part, boolean scrim, Runnable closed) {
        super(c);
        this.closed = closed;
        this.part = part;
        if (scrim) {
            setBackgroundColor(c.getColor(R.color.scrim));
            setOnClickListener(v -> close());
            setContentDescription("Close");
        }
        panel = Ui.column(c);
        GradientDrawable back = Ui.round(c.getColor(R.color.surface), 0);
        float r = Ui.dp(c, 20);
        back.setCornerRadii(new float[] {r, r, r, r, 0, 0, 0, 0});
        panel.setBackground(back);
        panel.setClipToOutline(true);
        panel.setElevation(Ui.dp(c, 12));
        panel.setClickable(true);
        head = Ui.row(c);
        head.setMinimumHeight(Ui.dp(c, 60));
        head.setPadding(Ui.dp(c, 20), Ui.dp(c, 12), Ui.dp(c, 8), 0);
        View grip = new View(c);
        grip.setBackground(Ui.round(c.getColor(R.color.line), r));
        FrameLayout top = new FrameLayout(c);
        top.addView(head, Ui.at(Ui.FILL, Ui.WRAP, Gravity.TOP));
        FrameLayout.LayoutParams g = Ui.at(Ui.dp(c, 36), Ui.dp(c, 4), Gravity.CENTER_HORIZONTAL | Gravity.TOP);
        g.topMargin = Ui.dp(c, 8);
        top.addView(grip, g);
        head.addView(Ui.line(Ui.title(c, title)), new LinearLayout.LayoutParams(0, Ui.WRAP, 1));
        head.addView(Ui.icon(c, R.drawable.ic_close, "Close", v -> close()));
        top.setOnTouchListener(new Drag());
        panel.addView(top);
        addView(panel, Ui.at(Ui.FILL, Ui.WRAP, Gravity.BOTTOM));
        setElevation(Ui.dp(c, 8));
    }

    /** A button beside the title. */
    void tool(View v) {
        head.addView(v, head.getChildCount() - 1);
    }

    /** Fills the sheet with a list that scrolls when it's long. */
    LinearLayout list() {
        ScrollView s = new ScrollView(getContext());
        s.setVerticalScrollBarEnabled(false);
        LinearLayout l = Ui.column(getContext());
        l.setPadding(0, Ui.dp(getContext(), 4), 0, Ui.dp(getContext(), 20));
        s.addView(l);
        panel.addView(s, new LinearLayout.LayoutParams(Ui.FILL, part > 0 ? 0 : Ui.WRAP, part > 0 ? 1 : 0));
        return l;
    }

    void body(View v) {
        panel.addView(v, new LinearLayout.LayoutParams(Ui.FILL, 0, 1));
    }

    @Override
    protected void onMeasure(int w, int h) {
        int full = MeasureSpec.getSize(h);
        LayoutParams p = (LayoutParams) panel.getLayoutParams();
        int most = full - Ui.dp(getContext(), 24);
        p.height = part > 0 ? Math.min(most, Math.round(full * part)) : Ui.WRAP;
        p.width = Math.min(MeasureSpec.getSize(w), Ui.dp(getContext(), 640));
        p.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        if (part == 0) {
            super.onMeasure(w, MeasureSpec.makeMeasureSpec(full, MeasureSpec.EXACTLY));
            if (panel.getMeasuredHeight() > most) {
                p.height = most;
                super.onMeasure(w, MeasureSpec.makeMeasureSpec(full, MeasureSpec.EXACTLY));
            }
        } else super.onMeasure(w, h);
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        if (getContext() instanceof MainActivity a) a.hush();
        panel.setTranslationY(Ui.dp(getContext(), 480));
        panel.animate().translationY(0).setDuration(240).setInterpolator(EASE);
        // One sheet over another: the page is dimmed already.
        if (getBackground() != null && getParent() instanceof ViewGroup p) {
            for (int i = 0; i < p.getChildCount(); i++) {
                if (p.getChildAt(i) != this && p.getChildAt(i) instanceof Sheet s && s.getBackground() != null && !s.closing) faint = true;
            }
        }
        if (getBackground() != null) dim(faint ? 0x01000000 : getContext().getColor(R.color.scrim));
    }

    private boolean faint;

    private void dim(int color) {
        setBackgroundColor(color);
        getBackground().mutate().setAlpha(0);
        android.animation.ObjectAnimator.ofInt(getBackground(), "alpha", 0, color >>> 24).setDuration(200).start();
    }

    void close() {
        if (closing) return;
        closing = true;
        if (closed != null) closed.run();
        // The sheet that was opened over this one has to dim the page itself now.
        if (getParent() instanceof ViewGroup p) {
            for (int i = 0; i < p.getChildCount(); i++) {
                if (p.getChildAt(i) instanceof Sheet s && s.faint && !s.closing) {
                    s.faint = false;
                    s.dim(getContext().getColor(R.color.scrim));
                    break;
                }
            }
        }
        animate().alpha(0).setDuration(140);
        panel.animate().translationY(panel.getHeight()).setDuration(180).setInterpolator(EASE).withEndAction(() -> {
            if (getParent() instanceof FrameLayout p) p.removeView(this);
        });
    }

    boolean isClosing() {
        return closing;
    }

    private final class Drag implements OnTouchListener {
        private float down, height;
        private boolean moved;

        @Override
        public boolean onTouch(View v, MotionEvent e) {
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN -> {
                    down = e.getRawY();
                    height = panel.getHeight();
                    moved = false;
                }
                case MotionEvent.ACTION_MOVE -> {
                    float by = e.getRawY() - down;
                    if (Math.abs(by) > ViewConfiguration.get(getContext()).getScaledTouchSlop()) moved = true;
                    if (moved) panel.setTranslationY(part > 0 ? Math.max(by, height - (getHeight() - Ui.dp(getContext(), 24))) : Math.max(0, by));
                }
                case MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (!moved) return true;
                    float by = panel.getTranslationY();
                    if (by > height * 0.35f) {
                        close();
                        return true;
                    }
                    if (part > 0) {
                        // Where it was let go is its size from now on.
                        part = Math.max(0.3f, Math.min(1, (height - by) / getHeight()));
                        panel.setTranslationY(0);
                        requestLayout();
                    } else panel.animate().translationY(0).setDuration(160).setInterpolator(EASE);
                }
                default -> { }
            }
            return true;
        }
    }
}
