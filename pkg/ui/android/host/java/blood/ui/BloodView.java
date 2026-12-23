package blood.ui;

import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Insets;
import android.graphics.Rect;
import android.graphics.Region;
import android.os.Bundle;
import android.os.Parcel;
import android.os.Parcelable;
import android.provider.Settings;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Choreographer;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewTreeObserver;
import android.view.WindowInsets;
import android.view.WindowInsetsAnimation;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityManager;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction;
import android.view.accessibility.AccessibilityNodeProvider;
import android.view.inputmethod.BaseInputConnection;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.OverScroller;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.function.Consumer;

/**
 * A Blood surface as an ordinary view, for any activity, dialog or overlay window.
 *
 * <p>Blood lays out and paints. Android keeps what only it can do: a real {@link EditText} over the
 * focused field (suggestions, composition, selection handles, clipboard), a virtual accessibility
 * tree built from Blood's own nodes, window insets, fling, and saved state. The app library must be
 * loaded with {@link System#loadLibrary} before the first instance is created.
 */
public class BloodView extends FrameLayout implements SurfaceHolder.Callback, Choreographer.FrameCallback {
    /** Wire events, see AndroidApp.h. */
    static final int TICK = 1, RESIZE = 2, MOVE = 3, DOWN = 4, UP = 5, SCROLL = 6, KEY = 7, BLUR = 12, FOCUS = 13,
            PREEDIT = 15, COMMIT = 16, A11Y_ACTION = 17, ENVIRONMENT = 32, MESSAGE = 33;
    private static final int KEY_ENTER = 13, KEY_ESCAPE = 27;
    private static final long WANTS_FRAME = 1, WANTS_KEYBOARD = 2, HANDLED = 8, HAS_MESSAGE = 16,
            RETRY = 1L << 32, NODES = 1L << 33, TRAPPED = 1L << 34, LOST = 1L << 35;
    private static final int ROLE_SCROLL_VIEW = 2, ROLE_HEADING = 5, ROLE_BUTTON = 7, ROLE_TEXT_FIELD = 8, ROLE_SWITCH = 9;
    private static final int NODE_BYTES = 64;

    private static final class Node {
        long id;
        int virtualId, role, flags;
        final Rect bounds = new Rect();
        String label, value;
    }

    private static final class Pending {
        final int kind;
        final byte[] data;
        Pending(int kind, byte[] data) { this.kind = kind; this.data = data; }
    }

    private final SurfaceView surface;
    private final EditText editor;
    private final float density;
    private final int slop, minFling, maxFling;
    private final OverScroller fling;
    private final AccessibilityManager accessibility;
    private final Tree tree = new Tree();
    private final ArrayDeque<Pending> pending = new ArrayDeque<>();
    private final HashMap<Long, Integer> virtualIds = new HashMap<>();
    private List<Node> nodes = new ArrayList<>();
    private Consumer<String> onMessage = m -> { };
    private long ptr, focusId;
    private byte[] restored;
    private boolean ready, framePosted, stopped, editing, syncing, dragging;
    private int width, height, pointer = -1, flingY, a11yFocus = View.NO_ID, a11yHover = View.NO_ID;
    private float downX, downY, lastY;
    private VelocityTracker velocity;
    private Insets insets = Insets.NONE;
    private boolean insetsAnimating;

    public BloodView(Context context) {
        super(context);
        density = getResources().getDisplayMetrics().density;
        ViewConfiguration vc = ViewConfiguration.get(context);
        slop = vc.getScaledTouchSlop();
        minFling = vc.getScaledMinimumFlingVelocity();
        maxFling = vc.getScaledMaximumFlingVelocity();
        fling = new OverScroller(context);
        accessibility = context.getSystemService(AccessibilityManager.class);
        surface = new SurfaceView(context);
        surface.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        surface.getHolder().addCallback(this);
        addView(surface, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
        editor = new EditText(context);
        editor.setVisibility(GONE);
        editor.setSingleLine(true);
        editor.setPadding(0, 0, 0, 0);
        editor.setBackground(null);
        editor.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES | InputType.TYPE_TEXT_FLAG_AUTO_CORRECT);
        editor.setOnEditorActionListener((v, action, event) -> {
            if (event != null && event.getAction() != KeyEvent.ACTION_DOWN) return true;
            send(KEY, 0, KEY_ENTER, 0, null);
            return true;
        });
        editor.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void afterTextChanged(Editable s) {
                if (syncing) return;
                boolean composing = BaseInputConnection.getComposingSpanStart(s) >= 0;
                send(composing ? PREEDIT : COMMIT, 0, 0, 0, s.toString().getBytes(StandardCharsets.UTF_8));
            }
        });
        addView(editor, new LayoutParams(0, 0));
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_YES);
        setWindowInsetsAnimationCallback(new WindowInsetsAnimation.Callback(WindowInsetsAnimation.Callback.DISPATCH_MODE_CONTINUE_ON_SUBTREE) {
            @Override public WindowInsetsAnimation.Bounds onStart(WindowInsetsAnimation a, WindowInsetsAnimation.Bounds bounds) {
                insetsAnimating = true;
                return bounds;
            }
            @Override public void onEnd(WindowInsetsAnimation a) { insetsAnimating = false; }
            @Override public WindowInsets onProgress(WindowInsets all, List<WindowInsetsAnimation> running) {
                applyInsets(all);
                return all;
            }
        });
    }

    /** The Android field shown over the focused Blood field; style it to match the app. */
    public final EditText getEditor() { return editor; }

    /** Receives what the app returns from {@code blood_android_take_message}. */
    public final void setOnMessage(Consumer<String> listener) { onMessage = listener; }

    /** Delivers a UTF-8 message to the app as event 33, once the surface is ready. */
    public final void post(String message) { deliver(MESSAGE, message.getBytes(StandardCharsets.UTF_8)); }

    /** Offers Back to the app as Escape. Returns whether the app used it. */
    public final boolean onBack() { return (send(KEY, 0, KEY_ESCAPE, 0, null) & HANDLED) != 0; }

    /** Stops frames while the activity is not visible. */
    public final void setStopped(boolean stop) {
        stopped = stop;
        if (stop) unpost(); else if (ready) resize();
    }

    /** Frees the Blood surface. The view cannot be used again. */
    public final void close() {
        unpost();
        ready = false;
        if (ptr != 0) nClose(ptr);
        ptr = 0;
    }

    // Surface.

    @Override public void surfaceCreated(SurfaceHolder holder) { }

    @Override public void surfaceChanged(SurfaceHolder holder, int format, int w, int h) {
        if (ptr == 0) ptr = nOpen(restored);
        if (ptr == 0) return;
        width = w;
        height = h;
        ready = nSurface(ptr, holder.getSurface(), w, h, density);
        if (!ready) return;
        sendEnvironment();
        resize();
        while (ready && !pending.isEmpty()) {
            Pending p = pending.poll();
            send(p.kind, 0, 0, 0, p.data);
        }
    }

    @Override public void surfaceDestroyed(SurfaceHolder holder) {
        ready = false;
        unpost();
        if (ptr != 0) nSurface(ptr, null, 0, 0, 0);
    }

    private void resize() { send(RESIZE, 0, fixed(width), fixed(height), null); }

    private int fixed(float px) { return Math.round(px / density * 16); }

    private long send(int kind, int mods, int a, int b, byte[] data) { return send(kind, mods, a, b, System.nanoTime(), data); }

    private long send(int kind, int mods, int a, int b, long now, byte[] data) {
        if (!ready || syncing) return 0;
        boolean calm = Settings.Global.getFloat(getContext().getContentResolver(), Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f;
        long r = nEvent(ptr, kind, mods, a, b, now, calm, data);
        if ((r & TRAPPED) != 0) { ready = false; return 0; }
        if ((r & LOST) != 0) {
            nSurface(ptr, null, 0, 0, 0);
            ready = nSurface(ptr, surface.getHolder().getSurface(), width, height, density);
            r |= RETRY;
        }
        retry = (r & RETRY) != 0;
        if ((r & (WANTS_FRAME | RETRY)) != 0) postFrame();
        if ((r & NODES) != 0) readNodes(nNodes(ptr));
        syncEditor((r & WANTS_KEYBOARD) != 0);
        if ((r & HAS_MESSAGE) != 0) {
            byte[] m = nMessage(ptr);
            if (m != null) post(() -> onMessage.accept(new String(m, StandardCharsets.UTF_8)));
        }
        return r;
    }

    private void deliver(int kind, byte[] data) {
        if (ready) send(kind, 0, 0, 0, data); else pending.add(new Pending(kind, data));
    }

    // Frames. Nothing is posted while nothing moves.

    private boolean retry;

    private void postFrame() {
        if (framePosted || stopped || !ready) return;
        framePosted = true;
        Choreographer.getInstance().postFrameCallback(this);
    }

    private void unpost() {
        framePosted = false;
        Choreographer.getInstance().removeFrameCallback(this);
    }

    @Override public void doFrame(long now) {
        framePosted = false;
        if (fling.computeScrollOffset()) {
            int dy = fling.getCurrY() - flingY;
            flingY = fling.getCurrY();
            if (dy != 0) send(SCROLL, 0, 0, fixed(dy), now, null);
            postFrame();
        } else if (retry) {
            resize();
        } else {
            send(TICK, 0, fixed(width), fixed(height), now, null);
        }
    }

    // Touch.

    @Override public boolean onTouchEvent(MotionEvent e) {
        float x = e.getX(), y = e.getY();
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                boolean stoppedFling = !fling.isFinished();
                fling.forceFinished(true);
                pointer = e.getPointerId(0);
                downX = x;
                downY = lastY = y;
                dragging = stoppedFling;
                velocity = VelocityTracker.obtain();
                velocity.addMovement(e);
                if (!dragging) send(DOWN, 0, fixed(x), fixed(y), null);
                return true;
            case MotionEvent.ACTION_MOVE: {
                int i = e.findPointerIndex(pointer);
                if (i < 0) return true;
                velocity.addMovement(e);
                y = e.getY(i);
                if (!dragging && Math.hypot(e.getX(i) - downX, y - downY) > slop) {
                    dragging = true;
                    getParent().requestDisallowInterceptTouchEvent(true);
                    send(BLUR, 0, fixed(downX), fixed(downY), null);
                }
                if (dragging && y != lastY) send(SCROLL, 0, 0, fixed(y - lastY), null);
                lastY = y;
                return true;
            }
            case MotionEvent.ACTION_POINTER_UP:
                if (e.getPointerId(e.getActionIndex()) != pointer) return true;
                // The tracked finger left: end the gesture here.
            case MotionEvent.ACTION_UP: {
                if (pointer < 0) return true;
                if (dragging) {
                    velocity.computeCurrentVelocity(1000, maxFling);
                    int v = (int) velocity.getYVelocity(pointer);
                    if (Math.abs(v) > minFling) {
                        flingY = 0;
                        fling.fling(0, 0, 0, v, 0, 0, Integer.MIN_VALUE, Integer.MAX_VALUE);
                        postFrame();
                    }
                } else {
                    send(UP, 0, fixed(x), fixed(y), null);
                }
                endTouch();
                return true;
            }
            case MotionEvent.ACTION_CANCEL:
                if (pointer >= 0) send(BLUR, 0, fixed(downX), fixed(downY), null);
                endTouch();
                return true;
            default:
                return true;
        }
    }

    private void endTouch() {
        pointer = -1;
        dragging = false;
        if (velocity != null) velocity.recycle();
        velocity = null;
    }

    // Text: the EditText is the only editor. Blood always receives the whole value.

    private void syncEditor(boolean wanted) {
        Node field = null;
        if (wanted) for (Node n : nodes) if (n.id == focusId && n.role == ROLE_TEXT_FIELD) field = n;
        InputMethodManager imm = getContext().getSystemService(InputMethodManager.class);
        if (field == null) {
            if (!editing) return;
            editing = false;
            syncing = true;
            imm.hideSoftInputFromWindow(editor.getWindowToken(), 0);
            editor.setVisibility(GONE);
            syncing = false;
            return;
        }
        LayoutParams p = (LayoutParams) editor.getLayoutParams();
        Rect b = field.bounds;
        if (p.leftMargin != b.left || p.topMargin != b.top || p.width != b.width() || p.height != b.height()) {
            p.leftMargin = b.left;
            p.topMargin = b.top;
            p.width = b.width();
            p.height = b.height();
            editor.setLayoutParams(p);
        }
        if (!editor.getText().toString().equals(field.value)) {
            syncing = true;
            editor.setText(field.value);
            editor.setSelection(editor.length());
            syncing = false;
        }
        if (!editing) {
            editing = true;
            editor.setHint(field.label);
            editor.setVisibility(VISIBLE);
            editor.requestFocus();
            imm.showSoftInput(editor, 0);
        }
    }

    // Insets, relative to this view, and font scale.

    @Override public WindowInsets onApplyWindowInsets(WindowInsets all) {
        if (!insetsAnimating) applyInsets(all);
        return all;
    }

    // A parent may consume the insets, or move this view without resizing it.
    private final ViewTreeObserver.OnPreDrawListener beforeDraw = () -> {
        WindowInsets root = getRootWindowInsets();
        if (root != null && !insetsAnimating) applyInsets(root);
        return true;
    };

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        getViewTreeObserver().addOnPreDrawListener(beforeDraw);
    }

    @Override protected void onDetachedFromWindow() {
        getViewTreeObserver().removeOnPreDrawListener(beforeDraw);
        super.onDetachedFromWindow();
    }

    private void applyInsets(WindowInsets all) {
        Insets i = all.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
        int[] at = new int[2];
        getLocationInWindow(at);
        View root = getRootView();
        Insets own = Insets.of(Math.max(0, i.left - at[0]), Math.max(0, i.top - at[1]),
                Math.max(0, i.right - (root.getWidth() - at[0] - getWidth())),
                Math.max(0, i.bottom - (root.getHeight() - at[1] - getHeight())));
        if (own.equals(insets)) return;
        insets = own;
        sendEnvironment();
    }

    @Override protected void onConfigurationChanged(Configuration c) {
        super.onConfigurationChanged(c);
        sendEnvironment();
    }

    private void sendEnvironment() {
        Configuration c = getResources().getConfiguration();
        ByteBuffer b = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN);
        b.putInt(fixed(insets.left)).putInt(fixed(insets.top)).putInt(fixed(insets.right)).putInt(fixed(insets.bottom));
        b.putInt(Math.round(c.fontScale * 1000));
        b.putInt((c.uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES ? 1 : 0);
        send(ENVIRONMENT, 0, 0, 0, b.array());
    }

    // Saved state. The view needs an id, as every view that saves its state does.

    @Override protected Parcelable onSaveInstanceState() {
        Bundle b = new Bundle();
        b.putParcelable("view", super.onSaveInstanceState());
        b.putByteArray("blood", ptr != 0 ? nSnapshot(ptr) : restored);
        return b;
    }

    @Override protected void onRestoreInstanceState(Parcelable state) {
        Bundle b = (Bundle) state;
        restored = b.getByteArray("blood");
        super.onRestoreInstanceState(b.getParcelable("view", Parcelable.class));
    }

    // Our children keep no state of their own: the editor's text lives in Blood.
    @Override protected void dispatchSaveInstanceState(android.util.SparseArray<Parcelable> c) { dispatchFreezeSelfOnly(c); }

    @Override protected void dispatchRestoreInstanceState(android.util.SparseArray<Parcelable> c) { dispatchThawSelfOnly(c); }

    // Accessibility: one virtual child for each visible Blood node.

    private void readNodes(byte[] raw) {
        ByteBuffer b = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN);
        focusId = b.getLong(0);
        int count = b.getInt(8), text = 16 + count * NODE_BYTES;
        List<Node> next = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            int at = 16 + i * NODE_BYTES;
            Node n = new Node();
            n.id = b.getLong(at);
            n.virtualId = virtualIds.computeIfAbsent(n.id, k -> virtualIds.size() + 1);
            float x = b.getFloat(at + 16), y = b.getFloat(at + 20), w = b.getFloat(at + 24), h = b.getFloat(at + 28);
            n.bounds.set(Math.round(x * density), Math.round(y * density), Math.round((x + w) * density), Math.round((y + h) * density));
            n.label = new String(raw, text + b.getInt(at + 32), b.getInt(at + 36), StandardCharsets.UTF_8);
            n.value = new String(raw, text + b.getInt(at + 40), b.getInt(at + 44), StandardCharsets.UTF_8);
            n.role = raw[at + 56];
            n.flags = raw[at + 57];
            next.add(n);
        }
        nodes = next;
        if (accessibility.isEnabled()) {
            AccessibilityEvent e = new AccessibilityEvent(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED);
            e.setContentChangeTypes(AccessibilityEvent.CONTENT_CHANGE_TYPE_SUBTREE);
            e.setSource(this);
            e.setPackageName(getContext().getPackageName());
            if (getParent() != null) getParent().requestSendAccessibilityEvent(this, e);
        }
    }

    private Node node(int virtualId) {
        for (Node n : nodes) if (n.virtualId == virtualId) return n;
        return null;
    }

    private void announce(int virtualId, int type) {
        if (!accessibility.isEnabled() || getParent() == null) return;
        AccessibilityEvent e = new AccessibilityEvent(type);
        e.setSource(this, virtualId);
        e.setPackageName(getContext().getPackageName());
        Node n = node(virtualId);
        if (n != null) e.getText().add(n.label);
        getParent().requestSendAccessibilityEvent(this, e);
        // The window, not Blood, draws the frame around the focused node: see gatherTransparentRegion.
        requestLayout();
        invalidate();
    }

    // The window is not composited where only the SurfaceView shows, which would hide that frame.
    @Override public boolean gatherTransparentRegion(Region region) {
        boolean opaque = super.gatherTransparentRegion(region);
        if (a11yFocus == View.NO_ID || region == null) return opaque;
        int[] at = new int[2];
        getLocationInWindow(at);
        region.op(at[0], at[1], at[0] + getWidth(), at[1] + getHeight(), Region.Op.DIFFERENCE);
        return false;
    }

    @Override public AccessibilityNodeProvider getAccessibilityNodeProvider() { return tree; }

    @Override protected boolean dispatchHoverEvent(MotionEvent e) {
        if (!accessibility.isTouchExplorationEnabled()) return super.dispatchHoverEvent(e);
        if (editing && editor.getLeft() <= e.getX() && e.getX() < editor.getRight()
                && editor.getTop() <= e.getY() && e.getY() < editor.getBottom()) return super.dispatchHoverEvent(e);
        int at = View.NO_ID;
        if (e.getActionMasked() != MotionEvent.ACTION_HOVER_EXIT) {
            for (Node n : nodes) if (n.bounds.contains((int) e.getX(), (int) e.getY())) at = n.virtualId;
        }
        if (at != a11yHover) {
            int old = a11yHover;
            a11yHover = at;
            if (at != View.NO_ID) announce(at, AccessibilityEvent.TYPE_VIEW_HOVER_ENTER);
            if (old != View.NO_ID) announce(old, AccessibilityEvent.TYPE_VIEW_HOVER_EXIT);
        }
        return true;
    }

    private final class Tree extends AccessibilityNodeProvider {
        @Override public AccessibilityNodeInfo createAccessibilityNodeInfo(int id) {
            if (id == HOST_VIEW_ID) {
                AccessibilityNodeInfo info = new AccessibilityNodeInfo(BloodView.this);
                onInitializeAccessibilityNodeInfo(info);
                info.setScrollable(true);
                info.addAction(AccessibilityAction.ACTION_SCROLL_FORWARD);
                info.addAction(AccessibilityAction.ACTION_SCROLL_BACKWARD);
                for (Node n : nodes) if (!(editing && n.id == focusId)) info.addChild(BloodView.this, n.virtualId);
                if (editing) info.addChild(editor);
                return info;
            }
            Node n = node(id);
            if (n == null) return null;
            AccessibilityNodeInfo info = new AccessibilityNodeInfo(BloodView.this, id);
            info.setParent(BloodView.this);
            info.setPackageName(getContext().getPackageName());
            info.setText(n.role == ROLE_TEXT_FIELD && !n.value.isEmpty() ? n.value : n.label);
            if (n.role == ROLE_TEXT_FIELD) info.setHintText(n.label);
            else if (!n.value.isEmpty()) info.setStateDescription(n.value);
            info.setClassName(n.role == ROLE_BUTTON ? "android.widget.Button" : n.role == ROLE_SWITCH ? "android.widget.Switch"
                    : n.role == ROLE_TEXT_FIELD ? "android.widget.EditText" : n.role == ROLE_SCROLL_VIEW ? "android.widget.ScrollView"
                    : "android.widget.TextView");
            info.setHeading(n.role == ROLE_HEADING);
            info.setCheckable(n.role == ROLE_SWITCH);
            info.setChecked((n.flags & 1) != 0);
            info.setSelected((n.flags & 4) != 0);
            info.setEnabled((n.flags & 8) == 0);
            info.setVisibleToUser(isShown());
            info.setFocusable(true);
            int[] at = new int[2];
            getLocationOnScreen(at);
            Rect r = new Rect(n.bounds);
            r.offset(at[0], at[1]);
            info.setBoundsInScreen(r);
            if (n.role == ROLE_BUTTON || n.role == ROLE_SWITCH || n.role == ROLE_TEXT_FIELD) {
                info.setClickable(true);
                info.addAction(AccessibilityAction.ACTION_CLICK);
            }
            info.setAccessibilityFocused(id == a11yFocus);
            info.addAction(id == a11yFocus ? AccessibilityAction.ACTION_CLEAR_ACCESSIBILITY_FOCUS : AccessibilityAction.ACTION_ACCESSIBILITY_FOCUS);
            return info;
        }

        @Override public boolean performAction(int id, int action, Bundle args) {
            if (id == HOST_VIEW_ID) {
                if (action != AccessibilityNodeInfo.ACTION_SCROLL_FORWARD && action != AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD) {
                    return performAccessibilityAction(action, args);
                }
                send(MOVE, 0, fixed(width / 2f), fixed(height / 2f), null);
                send(SCROLL, 0, 0, fixed(action == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD ? -height / 3f : height / 3f), null);
                return true;
            }
            Node n = node(id);
            if (n == null) return false;
            switch (action) {
                case AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS:
                    if (a11yFocus == id) return false;
                    a11yFocus = id;
                    announce(id, AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUSED);
                    return true;
                case AccessibilityNodeInfo.ACTION_CLEAR_ACCESSIBILITY_FOCUS:
                    if (a11yFocus != id) return false;
                    a11yFocus = View.NO_ID;
                    announce(id, AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUS_CLEARED);
                    return true;
                case AccessibilityNodeInfo.ACTION_CLICK:
                    send(A11Y_ACTION, n.role == ROLE_TEXT_FIELD ? 2 : 1, (int) n.id, (int) (n.id >> 32), null);
                    announce(id, AccessibilityEvent.TYPE_VIEW_CLICKED);
                    return true;
                default:
                    return false;
            }
        }
    }

    private static native long nOpen(byte[] snapshot);
    private static native void nClose(long ptr);
    private static native boolean nSurface(long ptr, android.view.Surface surface, int w, int h, float scale);
    private static native long nEvent(long ptr, int kind, int mods, int a, int b, long nowNs, boolean reduceMotion, byte[] text);
    private static native byte[] nNodes(long ptr);
    private static native byte[] nSnapshot(long ptr);
    private static native byte[] nMessage(long ptr);
}
