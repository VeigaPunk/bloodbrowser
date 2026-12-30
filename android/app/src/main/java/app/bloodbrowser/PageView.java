package app.bloodbrowser;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.text.Editable;
import android.text.InputType;
import android.text.Selection;
import android.view.HapticFeedbackConstants;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.inputmethod.BaseInputConnection;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputMethodManager;
import android.widget.OverScroller;

import org.json.JSONObject;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import app.bloodbrowser.core.Session;

/** Shows a page of the engine and is its fingers, wheel and keyboard. */
final class PageView extends View implements Session.Screen {
    interface Host {
        void longPress(PageView view, float x, float y);

        void choose(Session page, JSONObject list);

        void touched();
    }

    private static final ExecutorService DECODER = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "pictures");
        t.setPriority(Thread.MAX_PRIORITY - 2);
        return t;
    });

    private final Host host;
    private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final OverScroller scroller;
    private final int slop, fast;
    private Session page;
    private Bitmap shown, spare;
    private boolean fresh;

    PageView(Context c, Host host) {
        super(c);
        this.host = host;
        scroller = new OverScroller(c);
        ViewConfiguration v = ViewConfiguration.get(c);
        slop = v.getScaledTouchSlop();
        fast = v.getScaledMinimumFlingVelocity() * 3;
        setFocusable(true);
        setFocusableInTouchMode(true);
        setContentDescription("Web page");
    }

    void show(Session s) {
        if (page == s) return;
        if (page != null) page.show(null);
        page = s;
        field = null;
        shown = null;
        zoom = 1;
        panX = panY = 0;
        scroller.forceFinished(true);
        invalidate();
        hideKeyboard();
        if (s != null) {
            fit();
            s.show(this);
        }
    }

    Session page() {
        return page;
    }

    /* Pictures */

    @Override
    public void picture(byte[] jpeg) {
        Session of = page;
        DECODER.execute(() -> {
            if (page != of) return;
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inMutable = true;
            synchronized (this) {
                o.inBitmap = spare;
                spare = null;
            }
            Bitmap b;
            try {
                b = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length, o);
            } catch (IllegalArgumentException e) {
                o.inBitmap = null; // Another size than the last.
                b = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length, o);
            }
            if (b == null) return;
            Bitmap done = b;
            post(() -> {
                if (page != of) return;
                Bitmap old = shown;
                shown = done;
                fresh = true;
                invalidate();
                // The old one may still be on its way to the display; the next frame frees it.
                if (old != null) postOnAnimation(() -> { synchronized (this) { spare = old; } });
            });
        });
    }

    boolean hasPicture() {
        return fresh && shown != null;
    }

    private final Matrix matrix = new Matrix();

    @Override
    protected void onDraw(Canvas canvas) {
        if (shown == null) return;
        float s = getWidth() / (float) shown.getWidth();
        matrix.setScale(s * zoom, s * zoom);
        matrix.postTranslate(panX, panY);
        canvas.drawBitmap(shown, matrix, paint);
    }

    @Override
    protected void onSizeChanged(int w, int h, int ow, int oh) {
        fit();
    }

    private void fit() {
        if (page == null || getWidth() == 0 || getHeight() == 0) return;
        float density = getResources().getDisplayMetrics().density;
        // Beyond this many pixels a phone's eye gains nothing and every picture costs more.
        double scale = Math.min(density, density * 1080.0 / Math.min(getWidth(), getHeight()));
        page.resize(Math.round(getWidth() / density), Math.round(getHeight() / density), scale);
        if (field != null) postDelayed(() -> { if (field != null && page != null) page.reveal(); }, 120);
    }

    /* Fingers */

    private float zoom = 1, panX, panY, downX, downY, lastX, lastY;
    private boolean touching, pinching, moved, held;
    private VelocityTracker speed;
    private final Runnable hold = this::hold;

    private void hold() {
        if (!touching || moved || page == null) return;
        held = true;
        page.touch("touchCancel");
        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
        host.longPress(this, downX, downY);
    }

    private final ScaleGestureDetector pinch = new ScaleGestureDetector(getContext(), new ScaleGestureDetector.SimpleOnScaleGestureListener() {
        @Override
        public boolean onScale(ScaleGestureDetector d) {
            float z = Math.max(1, Math.min(5, zoom * d.getScaleFactor()));
            panX = d.getFocusX() - (d.getFocusX() - panX) * z / zoom;
            panY = d.getFocusY() - (d.getFocusY() - panY) * z / zoom;
            zoom = z;
            bound();
            return true;
        }
    });

    private void bound() {
        panX = Math.min(0, Math.max(getWidth() * (1 - zoom), panX));
        panY = Math.min(0, Math.max(getHeight() * (1 - zoom), panY));
        invalidate();
    }

    /** Screen to page, in the page's own pixels. */
    double x(float px) { return (px - panX) / zoom * page.width() / getWidth(); }
    double y(float py) { return (py - panY) / zoom * page.width() / getWidth(); }
    float screenX(double x) { return (float) (x * getWidth() / page.width()) * zoom + panX; }
    float screenY(double y) { return (float) (y * getWidth() / page.width()) * zoom + panY; }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        if (page == null) return false;
        pinch.onTouchEvent(e);
        if (speed == null) speed = VelocityTracker.obtain();
        speed.addMovement(e);
        float px = e.getX(), py = e.getY();
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN -> {
                scroller.forceFinished(true);
                speed.clear();
                speed.addMovement(e);
                downX = lastX = px;
                downY = lastY = py;
                touching = true;
                pinching = moved = held = false;
                host.touched();
                page.touch("touchStart", x(px), y(py), 0);
                postDelayed(hold, ViewConfiguration.getLongPressTimeout());
            }
            case MotionEvent.ACTION_POINTER_DOWN -> {
                removeCallbacks(hold);
                if (!pinching && !held) page.touch("touchCancel");
                pinching = true;
            }
            case MotionEvent.ACTION_MOVE -> {
                if (held || pinching) break;
                if (!moved && Math.hypot(px - downX, py - downY) < slop) break;
                if (!moved) {
                    moved = true;
                    removeCallbacks(hold);
                }
                if (zoom > 1) {
                    // A zoomed page moves under the finger first, and scrolls from its edge.
                    float x = panX, y = panY;
                    panX += px - lastX;
                    panY += py - lastY;
                    bound();
                    float leftX = px - lastX - (panX - x), leftY = py - lastY - (panY - y);
                    if (Math.abs(leftY) > 0.5f || Math.abs(leftX) > 0.5f) page.wheel(x(px), y(py), -leftX / zoom / density(), -leftY / zoom / density());
                } else page.touch("touchMove", x(px), y(py), 0);
                lastX = px;
                lastY = py;
            }
            case MotionEvent.ACTION_UP -> {
                removeCallbacks(hold);
                touching = false;
                if (held || pinching) break;
                page.touch("touchEnd");
                if (!moved) {
                    performClick();
                    break;
                }
                speed.computeCurrentVelocity(1000, ViewConfiguration.get(getContext()).getScaledMaximumFlingVelocity());
                float vx = speed.getXVelocity(), vy = speed.getYVelocity();
                if (Math.hypot(vx, vy) > fast) fling(px, py, vx, vy);
            }
            case MotionEvent.ACTION_CANCEL -> {
                removeCallbacks(hold);
                touching = false;
                if (!held && !pinching) page.touch("touchCancel");
            }
            default -> { }
        }
        return true;
    }

    private float density() {
        return getWidth() / (float) page.width();
    }

    @Override
    public boolean performClick() {
        super.performClick();
        return true;
    }

    private void fling(float px, float py, float vx, float vy) {
        Session of = page;
        scroller.fling(0, 0, Math.round(-vx), Math.round(-vy), Integer.MIN_VALUE / 2, Integer.MAX_VALUE / 2, Integer.MIN_VALUE / 2, Integer.MAX_VALUE / 2);
        postOnAnimation(new Runnable() {
            int fromX, fromY;

            @Override
            public void run() {
                if (page != of || !scroller.computeScrollOffset()) return;
                int dx = scroller.getCurrX() - fromX, dy = scroller.getCurrY() - fromY;
                fromX += dx;
                fromY += dy;
                if (dx != 0 || dy != 0) of.wheel(x(px), y(py), dx / density() / zoom, dy / density() / zoom);
                postOnAnimation(this);
            }
        });
    }

    @Override
    public boolean onGenericMotionEvent(MotionEvent e) {
        if (page != null && e.getActionMasked() == MotionEvent.ACTION_SCROLL) {
            page.wheel(x(e.getX()), y(e.getY()), -e.getAxisValue(MotionEvent.AXIS_HSCROLL) * 48, -e.getAxisValue(MotionEvent.AXIS_VSCROLL) * 48);
            return true;
        }
        return super.onGenericMotionEvent(e);
    }

    /* Keyboard */

    private JSONObject field;
    private Keys keys;

    @Override
    public void field(JSONObject f) {
        post(() -> {
            if (f == null) {
                if (field == null) return;
                field = null;
                keys = null;
                hideKeyboard();
                return;
            }
            boolean same = field != null && field.optString("frame").equals(f.optString("frame")) && field.optString("type").equals(f.optString("type"))
                    && field.optJSONObject("rect") != null && String.valueOf(field.optJSONObject("rect").opt("x")).equals(String.valueOf(f.optJSONObject("rect").opt("x")));
            field = f;
            InputMethodManager m = getContext().getSystemService(InputMethodManager.class);
            if (!same || keys == null) {
                requestFocus();
                m.restartInput(this);
                m.showSoftInput(this, 0);
            } else if (keys.differs(f)) m.restartInput(this);
        });
    }

    @Override
    public void choose(JSONObject list) {
        Session of = page;
        post(() -> host.choose(of, list));
    }

    boolean typing() {
        return field != null;
    }

    void hideKeyboard() {
        getContext().getSystemService(InputMethodManager.class).hideSoftInputFromWindow(getWindowToken(), 0);
    }

    /** Rebuilds the keyboard's text once the page has taken what was pasted. */
    void pasted() {
        postDelayed(() -> {
            if (field != null && page != null) getContext().getSystemService(InputMethodManager.class).restartInput(this);
        }, 150);
    }

    @Override
    public boolean onCheckIsTextEditor() {
        return field != null;
    }

    @Override
    public InputConnection onCreateInputConnection(EditorInfo info) {
        if (field == null) return null;
        String type = field.optString("type"), mode = field.optString("mode");
        int t = InputType.TYPE_CLASS_TEXT;
        if (type.equals("number") || mode.equals("numeric") || mode.equals("decimal")) t = InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL | InputType.TYPE_NUMBER_FLAG_SIGNED;
        else if (type.equals("tel") || mode.equals("tel")) t = InputType.TYPE_CLASS_PHONE;
        else if (type.equals("email") || mode.equals("email")) t |= InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS;
        else if (type.equals("url") || mode.equals("url")) t |= InputType.TYPE_TEXT_VARIATION_URI;
        else if (type.equals("password")) t |= InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD;
        else {
            t |= InputType.TYPE_TEXT_VARIATION_WEB_EDIT_TEXT;
            if (field.optBoolean("auto")) t |= InputType.TYPE_TEXT_FLAG_CAP_SENTENCES | InputType.TYPE_TEXT_FLAG_AUTO_CORRECT;
            if (type.equals("textarea") || type.equals("editable")) t |= InputType.TYPE_TEXT_FLAG_MULTI_LINE;
        }
        info.inputType = t;
        info.imeOptions = EditorInfo.IME_FLAG_NO_FULLSCREEN | EditorInfo.IME_FLAG_NO_EXTRACT_UI | switch (field.optString("enter")) {
            case "search" -> EditorInfo.IME_ACTION_SEARCH;
            case "go" -> EditorInfo.IME_ACTION_GO;
            case "send" -> EditorInfo.IME_ACTION_SEND;
            case "next" -> EditorInfo.IME_ACTION_NEXT;
            case "done" -> EditorInfo.IME_ACTION_DONE;
            default -> type.equals("search") ? EditorInfo.IME_ACTION_SEARCH : type.equals("textarea") || type.equals("editable") ? EditorInfo.IME_ACTION_NONE : EditorInfo.IME_ACTION_GO;
        };
        keys = new Keys(field);
        info.initialSelStart = Selection.getSelectionStart(keys.getEditable());
        info.initialSelEnd = Selection.getSelectionEnd(keys.getEditable());
        return keys;
    }

    /**
     * Keeps the text the keyboard believes in, and after each of its steps sends the page the
     * difference. Fields whose text isn't known here get backspaces and new letters instead.
     */
    private final class Keys extends BaseInputConnection {
        private final Editable text = Editable.Factory.getInstance().newEditable("");
        private final boolean known;
        private final String frame;
        private String sent;
        private int depth, edits, at;

        Keys(JSONObject f) {
            super(PageView.this, true);
            String type = f.optString("type");
            known = !type.equals("editable") && !type.equals("password") && !type.equals("number") && !type.equals("email");
            frame = f.optString("frame");
            edits = f.optInt("edits");
            sent = known ? f.optString("value") : "";
            text.append(sent);
            int n = sent.length();
            at = known ? Math.min(n, f.optInt("end", n)) : n;
            Selection.setSelection(text, known ? Math.min(n, f.optInt("start", n)) : n, at);
        }

        /** Whether the page changed the text itself, as a chat does after it took a message. */
        boolean differs(JSONObject f) {
            return known && f.optInt("edits") >= edits && depth == 0 && (!f.optString("value").equals(text.toString())
                    || getComposingSpanStart(text) < 0 && f.optInt("end") != Selection.getSelectionEnd(text));
        }

        @Override
        public Editable getEditable() {
            return text;
        }

        @Override
        public boolean beginBatchEdit() {
            depth++;
            return true;
        }

        @Override
        public boolean endBatchEdit() {
            if (depth > 0) depth--;
            if (depth == 0) flush();
            return depth > 0;
        }

        private void flush() {
            String now = text.toString();
            int start = Selection.getSelectionStart(text), end = Selection.getSelectionEnd(text);
            if (!now.equals(sent)) {
                int same = 0, most = Math.min(now.length(), sent.length());
                while (same < most && now.charAt(same) == sent.charAt(same)) same++;
                int tail = 0;
                while (tail < most - same && now.charAt(now.length() - 1 - tail) == sent.charAt(sent.length() - 1 - tail)) tail++;
                String put = now.substring(same, now.length() - tail);
                int gone = sent.length() - tail - same;
                if (known) page.edit(frame, same, same + gone, put, ++edits);
                else {
                    for (int i = 0; i < gone; i++) page.key("Backspace", "Backspace", 8, null, 0);
                    if (!put.isEmpty()) page.type(put);
                }
                sent = now;
                at = same + put.length();
            }
            if (known && end != at && end >= 0) {
                page.edit(frame, Math.min(start, end), Math.max(start, end), "", ++edits);
                at = end;
            }
            getContext().getSystemService(InputMethodManager.class).updateSelection(PageView.this, start, end, getComposingSpanStart(text), getComposingSpanEnd(text));
        }

        // Each of these is one step even when the keyboard doesn't say so.
        @Override
        public boolean commitText(CharSequence s, int cursor) {
            if (s.toString().equals("\n")) {
                finishComposingText();
                enter();
                return true;
            }
            beginBatchEdit();
            super.commitText(s, cursor);
            endBatchEdit();
            return true;
        }

        @Override
        public boolean setComposingText(CharSequence s, int cursor) {
            beginBatchEdit();
            super.setComposingText(s, cursor);
            endBatchEdit();
            return true;
        }

        @Override
        public boolean setSelection(int start, int end) {
            beginBatchEdit();
            super.setSelection(start, end);
            endBatchEdit();
            return true;
        }

        @Override
        public boolean deleteSurroundingText(int before, int after) {
            if (Selection.getSelectionEnd(text) == 0 && before > 0 && !known) {
                for (int i = 0; i < before; i++) page.key("Backspace", "Backspace", 8, null, 0);
                return true;
            }
            beginBatchEdit();
            super.deleteSurroundingText(before, after);
            endBatchEdit();
            return true;
        }

        @Override
        public boolean performEditorAction(int action) {
            if (action == EditorInfo.IME_ACTION_NEXT) page.key("Tab", "Tab", 9, null, 0);
            else {
                enter();
                if (action != EditorInfo.IME_ACTION_NONE && action != EditorInfo.IME_ACTION_SEND) hideKeyboard();
            }
            return true;
        }

        private void enter() {
            page.key("Enter", "Enter", 13, "\r", 0);
        }

        @Override
        public boolean sendKeyEvent(KeyEvent e) {
            // Some keyboards delete with a key; it must reach the text here too.
            if (e.getKeyCode() == KeyEvent.KEYCODE_DEL && e.getAction() == KeyEvent.ACTION_DOWN) {
                int a = Selection.getSelectionStart(text), b = Selection.getSelectionEnd(text);
                if (b > 0 || !known) {
                    beginBatchEdit();
                    if (a != b) text.delete(Math.min(a, b), Math.max(a, b));
                    else if (b > 0) text.delete(Character.offsetByCodePoints(text, b, -1), b);
                    else page.key("Backspace", "Backspace", 8, null, 0);
                    endBatchEdit();
                }
                return true;
            }
            if (e.getKeyCode() == KeyEvent.KEYCODE_DEL) return true;
            return onKey(e);
        }
    }

    private boolean onKey(KeyEvent e) {
        return e.getAction() == KeyEvent.ACTION_DOWN ? onKeyDown(e.getKeyCode(), e) : e.getAction() == KeyEvent.ACTION_UP;
    }

    @Override
    public boolean onKeyDown(int code, KeyEvent e) {
        if (page == null) return super.onKeyDown(code, e);
        int mods = (e.isAltPressed() ? 1 : 0) | (e.isCtrlPressed() ? 2 : 0) | (e.isMetaPressed() ? 4 : 0) | (e.isShiftPressed() ? 8 : 0);
        String[] k = switch (code) {
            case KeyEvent.KEYCODE_DEL -> new String[] {"Backspace", "8"};
            case KeyEvent.KEYCODE_FORWARD_DEL -> new String[] {"Delete", "46"};
            case KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> new String[] {"Enter", "13"};
            case KeyEvent.KEYCODE_TAB -> new String[] {"Tab", "9"};
            case KeyEvent.KEYCODE_ESCAPE -> new String[] {"Escape", "27"};
            case KeyEvent.KEYCODE_DPAD_LEFT -> new String[] {"ArrowLeft", "37"};
            case KeyEvent.KEYCODE_DPAD_UP -> new String[] {"ArrowUp", "38"};
            case KeyEvent.KEYCODE_DPAD_RIGHT -> new String[] {"ArrowRight", "39"};
            case KeyEvent.KEYCODE_DPAD_DOWN -> new String[] {"ArrowDown", "40"};
            case KeyEvent.KEYCODE_PAGE_UP -> new String[] {"PageUp", "33"};
            case KeyEvent.KEYCODE_PAGE_DOWN -> new String[] {"PageDown", "34"};
            case KeyEvent.KEYCODE_MOVE_HOME -> new String[] {"Home", "36"};
            case KeyEvent.KEYCODE_MOVE_END -> new String[] {"End", "35"};
            default -> null;
        };
        if (k != null) {
            page.key(k[0], k[0], Integer.parseInt(k[1]), k[0].equals("Enter") ? "\r" : null, mods);
            return true;
        }
        int c = e.getUnicodeChar(e.getMetaState() & ~KeyEvent.META_CTRL_MASK);
        if (c == 0 || (c & android.view.KeyCharacterMap.COMBINING_ACCENT) != 0) return super.onKeyDown(code, e);
        String s = new String(Character.toChars(c));
        String name = Character.isLetter(c) ? "Key" + s.toUpperCase(java.util.Locale.ROOT) : Character.isDigit(c) ? "Digit" + s : s.equals(" ") ? "Space" : "";
        page.key(s, name, Character.toUpperCase(c), (mods & 6) != 0 ? null : s, mods);
        return true;
    }
}
