package io.github.aaron_gh.guestdroid;

import android.content.Context;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.accessibility.AccessibilityNodeInfo;

/**
 * Shows the guest display and sends touches and keys to the guest's input devices. When a guest
 * text field has focus (the guest's input method reports it), the host's keyboard types into it;
 * the clipboard is shared both ways.
 */
public class GuestView extends SurfaceView implements SurfaceHolder.Callback, InputBridge.Listener {
    interface MenuCallback {
        void openGuestMenu();
    }

    private MenuCallback menuCallback;
    static final int DEVICE_TOUCH = 0;
    static final int DEVICE_KEYBOARD = 1;

    private static final int EV_SYN = 0, EV_KEY = 1, EV_ABS = 3, EV_SW = 5, SYN_REPORT = 0, SW_LID = 0;
    private static final int BTN_TOUCH = 0x14a;
    private static final int ABS_MT_SLOT = 0x2f, ABS_MT_POSITION_X = 0x35, ABS_MT_POSITION_Y = 0x36,
            ABS_MT_TRACKING_ID = 0x39;
    private static final int MAX_SLOTS = 10;

    private int nextTrackingId = 1;
    private int guestWidth = 720, guestHeight = 1280;

    public GuestView(Context context) {
        super(context);
        setId(R.id.guest_display);
        getHolder().addCallback(this);
        setFocusable(true);
        setFocusableInTouchMode(true);
        setContentDescription(context.getString(R.string.guest_display_description));
        setImportantForAccessibility(android.view.View.IMPORTANT_FOR_ACCESSIBILITY_YES);
    }

    void setMenuCallback(MenuCallback callback) {
        menuCallback = callback;
    }

    @Override
    public void onInitializeAccessibilityNodeInfo(AccessibilityNodeInfo info) {
        super.onInitializeAccessibilityNodeInfo(info);
        info.addAction(new AccessibilityNodeInfo.AccessibilityAction(
                R.id.action_open_guest_menu, getContext().getString(R.string.accessibility_open_guest_menu)));
    }

    @Override
    public boolean performAccessibilityAction(int action, android.os.Bundle arguments) {
        if (action == R.id.action_open_guest_menu && menuCallback != null) {
            menuCallback.openGuestMenu();
            return true;
        }
        return super.performAccessibilityAction(action, arguments);
    }

    // ---- text input and clipboard (InputBridge) ----

    private String lastClip;
    private final android.content.ClipboardManager.OnPrimaryClipChangedListener clipListener = this::sendHostClip;

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        InputBridge.addListener(this);
        onGuestRotation(InputBridge.rotation());
        getContext().getSystemService(android.content.ClipboardManager.class).addPrimaryClipChangedListener(clipListener);
    }

    @Override
    protected void onDetachedFromWindow() {
        InputBridge.removeListener(this);
        getContext().getSystemService(android.content.ClipboardManager.class).removePrimaryClipChangedListener(clipListener);
        super.onDetachedFromWindow();
    }

    @Override
    public void onWindowFocusChanged(boolean hasWindowFocus) {
        super.onWindowFocusChanged(hasWindowFocus);
        // The host's clipboard can be read while the app has focus.
        if (hasWindowFocus) sendHostClip();
    }

    private void sendHostClip() {
        try {
            android.content.ClipData c = getContext().getSystemService(android.content.ClipboardManager.class).getPrimaryClip();
            if (c == null || c.getItemCount() == 0) return;
            CharSequence t = c.getItemAt(0).coerceToText(getContext());
            if (t == null || t.toString().equals(lastClip)) return;
            lastClip = t.toString();
            android.util.Log.i("GuestDroid", "Clipboard to the guest: " + lastClip.length() + " characters");
            InputBridge.clip(lastClip);
        } catch (RuntimeException ignored) {
        }
    }

    @Override
    public void onGuestClip(String text) {
        if (text.equals(lastClip)) return;
        lastClip = text;
        android.util.Log.i("GuestDroid", "Clipboard from the guest: " + text.length() + " characters");
        getContext().getSystemService(android.content.ClipboardManager.class)
                .setPrimaryClip(android.content.ClipData.newPlainText(getContext().getString(R.string.app_name), text));
    }

    @Override
    public void onGuestInput(boolean show, int inputType, int imeOptions) {
        android.view.inputmethod.InputMethodManager imm = getContext().getSystemService(android.view.inputmethod.InputMethodManager.class);
        if (show) {
            requestFocus();
            imm.restartInput(this);
            imm.showSoftInput(this, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT);
        } else {
            imm.hideSoftInputFromWindow(getWindowToken(), 0);
            imm.restartInput(this);
        }
    }

    @Override
    public boolean onCheckIsTextEditor() {
        return InputBridge.shown();
    }

    @Override
    public android.view.inputmethod.InputConnection onCreateInputConnection(android.view.inputmethod.EditorInfo out) {
        if (!InputBridge.shown()) return null;
        out.inputType = InputBridge.inputType() != 0 ? InputBridge.inputType() : android.text.InputType.TYPE_CLASS_TEXT;
        out.imeOptions = InputBridge.imeOptions() | android.view.inputmethod.EditorInfo.IME_FLAG_NO_FULLSCREEN
                | android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI;
        return new android.view.inputmethod.BaseInputConnection(this, false) {
            @Override
            public boolean commitText(CharSequence text, int newCursorPosition) {
                InputBridge.commit(text, newCursorPosition);
                return true;
            }

            @Override
            public boolean setComposingText(CharSequence text, int newCursorPosition) {
                InputBridge.compose(text, newCursorPosition);
                return true;
            }

            @Override
            public boolean finishComposingText() {
                InputBridge.finishComposing();
                return true;
            }

            @Override
            public boolean deleteSurroundingText(int beforeLength, int afterLength) {
                InputBridge.delete(beforeLength, afterLength);
                return true;
            }

            @Override
            public boolean sendKeyEvent(KeyEvent event) {
                InputBridge.key(event.getAction(), event.getKeyCode(), event.getMetaState());
                return true;
            }

            @Override
            public boolean performEditorAction(int actionCode) {
                InputBridge.editorAction(actionCode);
                return true;
            }
        };
    }

    void connect(String controlSocket) {
        Native.startDisplay(controlSocket);
    }

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        Native.setSurface(holder.getSurface());
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        Native.setSurface(holder.getSurface());
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        Native.setSurface(null);
    }

    // ---- size: the guest's logical display (wm size) follows the space this view has ----

    /** The part of the panel the guest's logical display occupies (natural orientation). */
    private int cropX, cropY, cropW, cropH;
    /** The space last offered (keyboard closed), and the logical size last applied ("WxH"). */
    private int availW, availH;
    private String appliedSize;
    private final Runnable resize = this::resizeGuest;

    @Override
    protected void onMeasure(int widthSpec, int heightSpec) {
        updateGuestSize();
        int w = MeasureSpec.getSize(widthSpec), h = MeasureSpec.getSize(heightSpec);
        android.view.WindowInsets wi = getRootWindowInsets();
        boolean keyboard = wi != null && wi.isVisible(android.view.WindowInsets.Type.ime());
        if (!keyboard && w > 0 && h > 0 && (w != availW || h != availH)) {
            availW = w;
            availH = h;
            removeCallbacks(resize);
            postDelayed(resize, 300);
        }
        // Keep the shown part's aspect ratio inside the available space.
        int sw = cropW > 0 ? cropW : guestWidth, sh = cropH > 0 ? cropH : guestHeight;
        int gw = rotation % 2 == 1 ? sh : sw, gh = rotation % 2 == 1 ? sw : sh;
        if (w * gh > h * gw) w = h * gw / gh;
        else h = w * gh / gw;
        setMeasuredDimension(w, h);
    }

    private void updateGuestSize() {
        int[] size = Native.displaySize();
        if (size[0] > 0 && size[1] > 0 && (size[0] != guestWidth || size[1] != guestHeight)) {
            guestWidth = size[0];
            guestHeight = size[1];
            appliedSize = null;
            requestLayout();
        }
    }

    /** Sets the guest's logical size to the space offered (in pixels, 1:1), turned to the guest's orientation. */
    private void resizeGuest() {
        java.io.File root = GuestService.runningRoot();
        int[] panel = Native.displaySize();
        if (root == null || panel[0] <= 0 || availW <= 0) return;
        int hostRotation = getDisplay() != null ? getDisplay().getRotation() : 0;
        boolean turned = GuestService.guestRotation(hostRotation) % 2 == 1;
        int w = Math.min(turned ? availH : availW, panel[0]) & ~1;
        int h = Math.min(turned ? availW : availH, panel[1]) & ~1;
        String size = w + "x" + h;
        if (size.equals(appliedSize)) return;
        final boolean full = w == panel[0] && h == panel[1];
        new Thread(() -> {
            try {
                new GuestShell(root).run(full ? "wm size reset" : "wm size " + size);
            } catch (java.io.IOException e) {
                return; // the guest is not ready: tried again when its input method reports in
            }
            post(() -> {
                appliedSize = size;
                setCrop(panel[0], panel[1], w, h);
                appliedFold = null;
                post(this::applyFold); // after the new layout
            });
        }, "GuestResize").start();
    }

    // ---- the host's fold: the guest's lid switch (device states) and folding feature ----

    private android.graphics.Rect hostFoldBounds; // in window coordinates; null: none reported
    private int hostFoldState;                     // 1 flat, 2 half-opened (window extensions)
    private String appliedFold;

    /** The host's folding feature (window extensions), or null bounds when there is none. */
    void setHostFold(android.graphics.Rect boundsInWindow, int state) {
        hostFoldBounds = boundsInWindow;
        hostFoldState = state;
        applyFold();
    }

    /**
     * Folded: the host is foldable (screens of more than one size seen, or a folding feature) and
     * shows a smaller screen than its largest. The guest's lid switch follows; its display_features
     * setting holds the fold where it crosses this view, in the guest display's natural coordinates.
     */
    void applyFold() {
        java.io.File root = GuestService.runningRoot();
        if (root == null || appliedSize == null || getWidth() <= 0) return;
        java.util.List<int[]> screens = Guests.screens(getContext());
        long largest = 0;
        for (int[] sz : screens) largest = Math.max(largest, (long) sz[0] * sz[1]);
        android.graphics.Rect max = getContext().getSystemService(android.view.WindowManager.class).getMaximumWindowMetrics().getBounds();
        boolean foldable = screens.size() > 1 || hostFoldBounds != null;
        boolean folded = foldable && (long) max.width() * max.height() < largest;
        String feature = "";
        if (!folded && hostFoldBounds != null) {
            int[] loc = new int[2];
            getLocationInWindow(loc);
            android.graphics.Rect r = new android.graphics.Rect(hostFoldBounds);
            r.offset(-loc[0], -loc[1]);
            if (r.left <= getWidth() && r.right >= 0 && r.top <= getHeight() && r.bottom >= 0) {
                r.left = Math.max(0, r.left);
                r.top = Math.max(0, r.top);
                r.right = Math.min(getWidth(), r.right);
                r.bottom = Math.min(getHeight(), r.bottom);
                String[] wh = appliedSize.split("x");
                int lw = Integer.parseInt(wh[0]), lh = Integer.parseInt(wh[1]);
                int x1 = logicalX(guestX(r.left, r.top), lw), y1 = logicalY(guestY(r.left, r.top), lh);
                int x2 = logicalX(guestX(r.right, r.bottom), lw), y2 = logicalY(guestY(r.right, r.bottom), lh);
                feature = "fold-[" + Math.min(x1, x2) + "," + Math.min(y1, y2) + "," + Math.max(x1, x2) + ","
                        + Math.max(y1, y2) + "]-" + (hostFoldState == 2 ? "half-opened" : "flat");
            }
        }
        String key = folded + "|" + feature;
        android.util.Log.i("GuestDroid", "Host " + (folded ? "folded" : foldable ? "unfolded" : "not foldable")
                + (feature.isEmpty() ? "" : ", guest " + feature));
        if (key.equals(appliedFold)) return;
        appliedFold = key;
        if (foldable) {
            Native.sendInput(DEVICE_KEYBOARD, new int[] { EV_SW, SW_LID, folded ? 1 : 0, EV_SYN, SYN_REPORT, 0 });
        }
        final String cmd = feature.isEmpty() ? "settings delete global display_features"
                : "settings put global display_features '" + feature + "'";
        new Thread(() -> {
            try {
                new GuestShell(root).run(cmd);
            } catch (java.io.IOException e) {
                post(() -> appliedFold = null);
            }
        }, "GuestFold").start();
    }

    private int logicalX(int panelX, int logicalWidth) {
        int w = cropW > 0 ? cropW : guestWidth;
        return Math.max(0, Math.min(logicalWidth, (int) ((long) (panelX - cropX) * logicalWidth / w)));
    }

    private int logicalY(int panelY, int logicalHeight) {
        int h = cropH > 0 ? cropH : guestHeight;
        return Math.max(0, Math.min(logicalHeight, (int) ((long) (panelY - cropY) * logicalHeight / h)));
    }

    /** The logical display's place on the panel, as the guest's DisplayManager computes it (LogicalDisplay). */
    private void setCrop(int pw, int ph, int w, int h) {
        int rw, rh;
        if ((long) pw * h < (long) ph * w) {
            rw = pw;
            rh = (int) ((long) h * pw / w);
        } else {
            rw = (int) ((long) w * ph / h);
            rh = ph;
        }
        cropX = (pw - rw) / 2;
        cropY = (ph - rh) / 2;
        cropW = rw;
        cropH = rh;
        Native.setCrop(cropX, cropY, cropW, cropH);
        requestLayout();
    }

    /** The guest display's rotation (Surface.ROTATION_*): the view shows the framebuffer turned back. */
    private int rotation;

    @Override
    public void onGuestRotation(int r) {
        updateGuestSize(); // the guest's input method reports in once the guest runs
        if (appliedSize == null) {
            removeCallbacks(resize);
            post(resize);
        }
        if (r == rotation) return;
        rotation = r & 3;
        Native.setRotation(rotation);
        requestLayout();
    }

    /** A view position as a position on the guest panel (natural orientation), inside the shown part. */
    private int guestX(float x, float y) {
        float u = x / Math.max(1, getWidth()), v = y / Math.max(1, getHeight());
        float px = rotation == 1 ? 1 - v : rotation == 2 ? 1 - u : rotation == 3 ? v : u;
        int w = cropW > 0 ? cropW : guestWidth;
        return Math.max(0, Math.min(guestWidth - 1, cropX + Math.round(px * w)));
    }

    private int guestY(float x, float y) {
        float u = x / Math.max(1, getWidth()), v = y / Math.max(1, getHeight());
        float py = rotation == 1 ? u : rotation == 2 ? 1 - v : rotation == 3 ? 1 - u : v;
        int h = cropH > 0 ? cropH : guestHeight;
        return Math.max(0, Math.min(guestHeight - 1, cropY + Math.round(py * h)));
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        updateGuestSize();
        IntList ev = new IntList();
        int action = e.getActionMasked();
        int index = e.getActionIndex();
        switch (action) {
            case MotionEvent.ACTION_DOWN:
            case MotionEvent.ACTION_POINTER_DOWN: {
                int slot = e.getPointerId(index);
                if (slot >= MAX_SLOTS) return true;
                ev.add(EV_ABS, ABS_MT_SLOT, slot);
                ev.add(EV_ABS, ABS_MT_TRACKING_ID, nextTrackingId++ & 0xffff);
                ev.add(EV_ABS, ABS_MT_POSITION_X, guestX(e.getX(index), e.getY(index)));
                ev.add(EV_ABS, ABS_MT_POSITION_Y, guestY(e.getX(index), e.getY(index)));
                if (action == MotionEvent.ACTION_DOWN) ev.add(EV_KEY, BTN_TOUCH, 1);
                break;
            }
            case MotionEvent.ACTION_MOVE:
                for (int i = 0; i < e.getPointerCount(); i++) {
                    int slot = e.getPointerId(i);
                    if (slot >= MAX_SLOTS) continue;
                    ev.add(EV_ABS, ABS_MT_SLOT, slot);
                    ev.add(EV_ABS, ABS_MT_POSITION_X, guestX(e.getX(i), e.getY(i)));
                    ev.add(EV_ABS, ABS_MT_POSITION_Y, guestY(e.getX(i), e.getY(i)));
                }
                break;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_POINTER_UP: {
                int slot = e.getPointerId(index);
                if (slot >= MAX_SLOTS) return true;
                ev.add(EV_ABS, ABS_MT_SLOT, slot);
                ev.add(EV_ABS, ABS_MT_TRACKING_ID, -1);
                if (action == MotionEvent.ACTION_UP) ev.add(EV_KEY, BTN_TOUCH, 0);
                break;
            }
            case MotionEvent.ACTION_CANCEL:
                for (int i = 0; i < e.getPointerCount(); i++) {
                    int slot = e.getPointerId(i);
                    if (slot >= MAX_SLOTS) continue;
                    ev.add(EV_ABS, ABS_MT_SLOT, slot);
                    ev.add(EV_ABS, ABS_MT_TRACKING_ID, -1);
                }
                ev.add(EV_KEY, BTN_TOUCH, 0);
                break;
            default:
                return true;
        }
        ev.add(EV_SYN, SYN_REPORT, 0);
        Native.sendInput(DEVICE_TOUCH, ev.toArray());
        return true;
    }

    /** Presses and releases a key of the guest keyboard (Linux key code), held for HOLD milliseconds. */
    void pressKey(int code, long hold) {
        Native.sendInput(DEVICE_KEYBOARD, new int[] { EV_KEY, code, 1, EV_SYN, SYN_REPORT, 0 });
        postDelayed(() -> Native.sendInput(DEVICE_KEYBOARD, new int[] { EV_KEY, code, 0, EV_SYN, SYN_REPORT, 0 }), Math.max(50, hold));
    }

    /** Sends a host key event to the guest keyboard. Returns false for keys the host keeps. */
    boolean sendKey(KeyEvent e) {
        int code = e.getScanCode();
        if (code == 0) code = Keys.linuxCode(e.getKeyCode());
        if (code <= 0) return false;
        int value;
        if (e.getAction() == KeyEvent.ACTION_DOWN) value = e.getRepeatCount() > 0 ? 2 : 1;
        else if (e.getAction() == KeyEvent.ACTION_UP) value = 0;
        else return false;
        Native.sendInput(DEVICE_KEYBOARD, new int[] { EV_KEY, code, value, EV_SYN, SYN_REPORT, 0 });
        return true;
    }

    private static final class IntList {
        private int[] a = new int[48];
        private int n;

        void add(int type, int code, int value) {
            if (n + 3 > a.length) a = java.util.Arrays.copyOf(a, a.length * 2);
            a[n++] = type;
            a[n++] = code;
            a[n++] = value;
        }

        int[] toArray() {
            return java.util.Arrays.copyOf(a, n);
        }
    }
}

