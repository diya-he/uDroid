// SPDX-License-Identifier: GPL-3.0-or-later

package dev.udroid.panel;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Rect;
import android.graphics.RectF;
import android.opengl.GLES30;
import android.opengl.GLSurfaceView;
import android.os.Handler;
import android.os.Looper;
import android.view.HapticFeedbackConstants;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.PointerIcon;
import android.view.ViewConfiguration;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;

import javax.microedition.khronos.egl.EGLConfig;
import javax.microedition.khronos.opengles.GL10;

/**
 * Hardware-accelerated OpenGL ES 3.0 desktop surface supporting:
 * 1) Zero-copy mmap SHM dirty-rect uploads (GL_UNPACK_ROW_LENGTH) from udroid-bridge
 * 2) Legacy RFB int[] dirty-rect uploads (for X11 fallback)
 * 3) Zero-latency 120 Hz GPU cursor sprite with hidden Android system pointer (PointerIcon.TYPE_NULL)
 * 4) Direct Touch, Trackpad, Physical Mouse (including right-click & wheel), and Stylus input.
 */
final class DesktopView extends GLSurfaceView {
    interface InputTarget {
        void onPointer(int x, int y, int buttonMask);
        boolean onScroll(float dx, float dy, boolean finish);
        void onSurfaceSizeChanged(int viewW, int viewH);
    }

    private final Object fbLock = new Object();

    // Shared-memory zero-copy framebuffer state
    private ByteBuffer shmBuf;
    private int shmFbOffset;
    private int fbW = 1, fbH = 1;
    private int fbFormat = 0; // 0 = BGRA/BGRX (swap R/B in shader), 1 = RGBA/RGBX
    private boolean texNeedsAlloc = true;
    private final Rect pendingDirty = new Rect();

    // Legacy RFB int[] fallback framebuffer state
    private int[] rfbPixels;
    private IntBuffer rfbIntBuf;

    // Hardware cursor sprite state
    private byte[] cursorBytes;
    private int cursorW, cursorH;
    private int cursorHotX, cursorHotY;
    private int cursorFormat = 0;
    private boolean cursorVisible = false;
    private boolean cursorTexDirty = false;
    private float cursorX = 120f, cursorY = 120f;
    private boolean showCursor = true;
    private volatile int cursorRevision;
    private volatile int renderedCursorRevision;
    private volatile long lastDesktopMs;
    private boolean dragRenderPending;
    private final Runnable renderDragIfNeeded = this::drawLateCursor;

    private void drawLateCursor() {
        dragRenderPending = false;
        if (renderedCursorRevision == cursorRevision) return;
        long elapsed = android.os.SystemClock.uptimeMillis() - lastDesktopMs;
        if (elapsed < 22 && (activeButtons & 7) != 0) {
            dragRenderPending = true;
            main.postDelayed(renderDragIfNeeded, 22 - elapsed);
        } else {
            requestRender();
        }
    }

    private int viewW = 1, viewH = 1;
    private final RectF dstRect = new RectF();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final PointerIcon hiddenPointer;
    private InputTarget target;
    private volatile Runnable onDesktopDraw;

    void setDesktopDrawListener(Runnable listener) {
        onDesktopDraw = listener;
    }

    // Input state
    private boolean trackpadMode = false;
    private final int touchSlop;
    private final int longPressTimeout;
    private int activeButtons = 0;

    // Gesture tracking
    private final float[] pointerPosition = new float[2];
    private int primaryId = -1;
    private float downX, downY, lastX, lastY;
    private float scrollAccumX, scrollAccumY;
    private boolean dragging;
    private boolean twoFingerMode;
    private boolean twoFingerMoved;
    private boolean smoothScrolling;
    private boolean longPressTriggered;
    private long lastTapTime;
    private boolean doubleTapDragging;

    private final Runnable longPressRunnable = () -> {
        if (!trackpadMode && !dragging && !twoFingerMode && primaryId >= 0) {
            longPressTriggered = true;
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
            sendClickAtCursor(4); // right click
        }
    };

    DesktopView(Context context) {
        super(context);
        setEGLContextClientVersion(3);
        setPreserveEGLContextOnPause(true);
        setRenderer(new GlRenderer());
        setRenderMode(RENDERMODE_WHEN_DIRTY);

        setFocusable(true);
        setFocusableInTouchMode(true);
        hiddenPointer = PointerIcon.getSystemIcon(context, PointerIcon.TYPE_NULL);
        setPointerIcon(hiddenPointer);

        touchSlop = ViewConfiguration.get(context).getScaledTouchSlop();
        longPressTimeout = ViewConfiguration.getLongPressTimeout();
        initDefaultCursor();
    }

    /** Crisp 24x24 Adwaita-style arrow sprite used immediately until Mutter sends SPA_META_Cursor. */
    private void initDefaultCursor() {
        Bitmap bmp = Bitmap.createBitmap(24, 24, Bitmap.Config.ARGB_8888);
        android.graphics.Canvas c = new android.graphics.Canvas(bmp);
        android.graphics.Path p = new android.graphics.Path();
        p.moveTo(2f, 1.5f);
        p.lineTo(2f, 18.5f);
        p.lineTo(6.2f, 14.5f);
        p.lineTo(9.4f, 21.5f);
        p.lineTo(11.9f, 20.4f);
        p.lineTo(8.7f, 13.4f);
        p.lineTo(14.8f, 13.4f);
        p.close();
        android.graphics.Paint fill = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        fill.setColor(0xFF1A1A1A);
        fill.setStyle(android.graphics.Paint.Style.FILL);
        android.graphics.Paint stroke = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        stroke.setColor(0xFFFFFFFF);
        stroke.setStyle(android.graphics.Paint.Style.STROKE);
        stroke.setStrokeWidth(1.6f);
        stroke.setStrokeJoin(android.graphics.Paint.Join.ROUND);
        c.drawPath(p, stroke);
        c.drawPath(p, fill);
        int bytes = 24 * 24 * 4;
        cursorBytes = new byte[bytes];
        bmp.copyPixelsToBuffer(ByteBuffer.wrap(cursorBytes, 0, bytes));
        bmp.recycle();
        cursorW = 24;
        cursorH = 24;
        cursorHotX = 2;
        cursorHotY = 2;
        cursorFormat = 1; // RGBA
        cursorVisible = true;
        cursorTexDirty = true;
    }

    void setInputTarget(InputTarget t) {
        this.target = t;
    }

    // Layout pixels determine touch coordinates. The independent EGL buffer
    // only needs as many pixels as the guest provides. SurfaceFlinger scales it.
    @Override
    protected void onSizeChanged(int w, int h, int oldW, int oldH) {
        super.onSizeChanged(w, h, oldW, oldH);
        if (w < 1 || h < 1) return;
        synchronized (fbLock) {
            viewW = w;
            viewH = h;
            recomputeLayoutLocked(w, h);
        }
        if (target != null) target.onSurfaceSizeChanged(w, h);
        requestRender();
    }

    private void sizeDirectSurface(int width, int height) {
        synchronized (fbLock) {
            if (shmBuf == null || fbW != width || fbH != height) return;
        }
        getHolder().setFixedSize(width, height);
    }

    void setTrackpadMode(boolean enabled) {
        this.trackpadMode = enabled;
    }

    boolean isTrackpadMode() {
        return trackpadMode;
    }

    /** Zero-copy update from DirectBridgeClient's mmap shared memory. */
    void updateShmFrame(ByteBuffer mapped, int fbOffset, int w, int h, int format,
                        int dx, int dy, int dw, int dh) {
        synchronized (fbLock) {
            lastDesktopMs = android.os.SystemClock.uptimeMillis();
            rfbPixels = null;
            shmBuf = mapped;
            shmFbOffset = fbOffset;
            fbFormat = format;
            if (fbW != w || fbH != h) {
                fbW = w;
                fbH = h;
                main.post(() -> sizeDirectSurface(w, h));
                cursorX = Math.min(cursorX, Math.max(0, w - 1));
                cursorY = Math.min(cursorY, Math.max(0, h - 1));
                recomputeLayoutLocked(viewW, viewH);
                texNeedsAlloc = true;
                pendingDirty.set(0, 0, w, h);
            } else {
                int l = Math.max(0, Math.min(w, dx));
                int t = Math.max(0, Math.min(h, dy));
                int r = Math.max(l, Math.min(w, dx + dw));
                int b = Math.max(t, Math.min(h, dy + dh));
                if (r > l && b > t) {
                    if (pendingDirty.isEmpty()) pendingDirty.set(l, t, r, b);
                    else pendingDirty.union(l, t, r, b);
                }
            }
        }
        requestRender();
    }

    /** Hardware cursor bitmap update from DirectBridgeClient's mmap header. */
    void updateShmCursor(boolean visible, int hotX, int hotY, int cw, int ch, int format,
                         ByteBuffer mapped, int cursorOffset) {
        synchronized (fbLock) {
            cursorVisible = visible && cw > 0 && ch > 0;
            cursorHotX = hotX;
            cursorHotY = hotY;
            cursorW = cw;
            cursorH = ch;
            cursorFormat = format;
            if (cursorVisible && mapped != null) {
                int bytes = cw * ch * 4;
                if (cursorBytes == null || cursorBytes.length < bytes) {
                    cursorBytes = new byte[bytes];
                }
                ByteBuffer dup = mapped.duplicate();
                dup.position(cursorOffset);
                dup.get(cursorBytes, 0, bytes);
                cursorTexDirty = true;
            }
        }
        requestRender();
    }

    /** Legacy RFB int[] frame update (X11 fallback). */
    void updateFrame(int[] pixels, int w, int h, Rect dirtyRect) {
        synchronized (fbLock) {
            shmBuf = null;
            rfbPixels = pixels;
            fbFormat = 0; // ARGB int little-endian -> bytes [B, G, R, A]
            if (fbW != w || fbH != h || rfbIntBuf == null || rfbIntBuf.capacity() < pixels.length) {
                fbW = w;
                fbH = h;
                rfbIntBuf = IntBuffer.wrap(pixels);
                cursorX = Math.min(cursorX, Math.max(0, w - 1));
                cursorY = Math.min(cursorY, Math.max(0, h - 1));
                recomputeLayoutLocked(viewW, viewH);
                texNeedsAlloc = true;
                pendingDirty.set(0, 0, w, h);
            } else if (dirtyRect == null) {
                pendingDirty.set(0, 0, w, h);
            } else {
                int l = Math.max(0, Math.min(w, dirtyRect.left));
                int t = Math.max(0, Math.min(h, dirtyRect.top));
                int r = Math.max(l, Math.min(w, dirtyRect.right));
                int b = Math.max(t, Math.min(h, dirtyRect.bottom));
                if (r > l && b > t) {
                    if (pendingDirty.isEmpty()) pendingDirty.set(l, t, r, b);
                    else pendingDirty.union(l, t, r, b);
                }
            }
        }
        requestRender();
    }

    void onDesktopResized(int w, int h) {
        synchronized (fbLock) {
            if (w > 0 && h > 0) {
                fbW = w;
                fbH = h;
                texNeedsAlloc = true;
                pendingDirty.setEmpty();
                recomputeLayoutLocked(viewW, viewH);
            }
        }
        requestRender();
    }

    /** Legacy RFB RichCursor update. */
    void updateCursor(Bitmap bmp, int hotX, int hotY) {
        synchronized (fbLock) {
            if (bmp == null || bmp.getWidth() <= 0 || bmp.getHeight() <= 0) {
                cursorVisible = false;
                cursorW = 0;
                cursorH = 0;
            } else {
                int cw = bmp.getWidth();
                int ch = bmp.getHeight();
                int bytes = cw * ch * 4;
                if (cursorBytes == null || cursorBytes.length < bytes) {
                    cursorBytes = new byte[bytes];
                }
                ByteBuffer bb = ByteBuffer.wrap(cursorBytes, 0, bytes);
                bmp.copyPixelsToBuffer(bb); // Bitmap ARGB_8888 writes RGBA bytes
                cursorW = cw;
                cursorH = ch;
                cursorHotX = hotX;
                cursorHotY = hotY;
                cursorFormat = 1; // RGBA
                cursorVisible = true;
                cursorTexDirty = true;
            }
        }
        if (bmp != null) bmp.recycle();
        requestRender();
    }

    void moveCursorFromServer(int x, int y) {
        cursorX = Math.max(0, Math.min(fbW - 1, x));
        cursorY = Math.max(0, Math.min(fbH - 1, y));
        requestRender();
    }

    private void recomputeLayoutLocked(int vw, int vh) {
        if (vw <= 0 || vh <= 0 || fbW <= 0 || fbH <= 0) {
            dstRect.setEmpty();
            return;
        }
        float scale = Math.min(vw / (float) fbW, vh / (float) fbH);
        float dw = fbW * scale;
        float dh = fbH * scale;
        float left = (vw - dw) * 0.5f;
        float top = (vh - dh) * 0.5f;
        dstRect.set(left, top, left + dw, top + dh);
    }

    private boolean mapToFb(float vx, float vy, float[] out) {
        synchronized (fbLock) {
            if (dstRect.isEmpty() || fbW <= 0 || fbH <= 0) return false;
            float nx = (vx - dstRect.left) / dstRect.width();
            float ny = (vy - dstRect.top) / dstRect.height();
            nx = Math.max(0f, Math.min(1f, nx));
            ny = Math.max(0f, Math.min(1f, ny));
            out[0] = nx * (fbW - 1);
            out[1] = ny * (fbH - 1);
            return true;
        }
    }

    private void emitPointer(int mask) {
        boolean continuousDrag = (mask & 7) != 0 && activeButtons == mask;
        activeButtons = mask;
        if (target != null) {
            target.onPointer(Math.round(cursorX), Math.round(cursorY), mask);
        }
        if (!cursorVisible) return;
        cursorRevision++;
        // A moving window normally delivers a frame with the current cursor.
        // Avoid an extra fullscreen swap per touch event. Still render the
        // cursor independently when the guest does not repaint.
        if (continuousDrag && shmBuf != null) {
            if (!dragRenderPending) {
                dragRenderPending = true;
                main.postDelayed(renderDragIfNeeded, 16);
            }
        } else {
            requestRender();
        }
    }

    private void sendClickAtCursor(int buttonBit) {
        emitPointer(buttonBit);
        emitPointer(0);
    }

    private void sendWheelStep(int wheelBit) {
        emitPointer(wheelBit);
        emitPointer(0);
    }

    private static boolean isMouseOrStylus(MotionEvent e) {
        int tool = e.getToolType(0);
        return tool == MotionEvent.TOOL_TYPE_MOUSE
                || tool == MotionEvent.TOOL_TYPE_STYLUS
                || tool == MotionEvent.TOOL_TYPE_ERASER
                || e.isFromSource(InputDevice.SOURCE_MOUSE);
    }

    private static int mapAndroidButtons(int state) {
        int mask = 0;
        if ((state & MotionEvent.BUTTON_PRIMARY) != 0) mask |= 1;
        if ((state & MotionEvent.BUTTON_TERTIARY) != 0) mask |= 2;
        if ((state & (MotionEvent.BUTTON_SECONDARY | MotionEvent.BUTTON_STYLUS_PRIMARY)) != 0) mask |= 4;
        return mask;
    }

    @Override
    public PointerIcon onResolvePointerIcon(MotionEvent event, int pointerIndex) {
        // Hide Android's system pointer over the Linux desktop so only Ubuntu's native cursor is shown
        return hiddenPointer;
    }

    @Override
    public boolean onGenericMotionEvent(MotionEvent event) {
        float[] pt = pointerPosition;
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_HOVER_MOVE || action == MotionEvent.ACTION_HOVER_ENTER) {
            if (mapToFb(event.getX(), event.getY(), pt)) {
                cursorX = pt[0];
                cursorY = pt[1];
                emitPointer(mapAndroidButtons(event.getButtonState()));
            }
            return true;
        }
        if (action == MotionEvent.ACTION_BUTTON_PRESS || action == MotionEvent.ACTION_BUTTON_RELEASE) {
            if (mapToFb(event.getX(), event.getY(), pt)) {
                cursorX = pt[0];
                cursorY = pt[1];
            }
            emitPointer(mapAndroidButtons(event.getButtonState()));
            return true;
        }
        if (action == MotionEvent.ACTION_SCROLL) {
            if (mapToFb(event.getX(), event.getY(), pt)) {
                cursorX = pt[0];
                cursorY = pt[1];
            }
            float v = event.getAxisValue(MotionEvent.AXIS_VSCROLL);
            float h = event.getAxisValue(MotionEvent.AXIS_HSCROLL);
            int vSteps = Math.min(6, Math.max(1, Math.round(Math.abs(v))));
            if (v > 0.05f) {
                for (int i = 0; i < vSteps; i++) sendWheelStep(8);
            } else if (v < -0.05f) {
                for (int i = 0; i < vSteps; i++) sendWheelStep(16);
            }
            if (h > 0.05f) sendWheelStep(64);
            else if (h < -0.05f) sendWheelStep(32);
            return true;
        }
        return super.onGenericMotionEvent(event);
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        requestFocus();
        if (isMouseOrStylus(e)) {
            return handleHardwarePointer(e);
        }
        if (trackpadMode) {
            return handleTrackpadTouch(e);
        }
        return handleDirectTouch(e);
    }

    private boolean handleHardwarePointer(MotionEvent e) {
        float[] pt = pointerPosition;
        if (mapToFb(e.getX(), e.getY(), pt)) {
            cursorX = pt[0];
            cursorY = pt[1];
        }
        int action = e.getActionMasked();
        int mask = mapAndroidButtons(e.getButtonState());
        if (action == MotionEvent.ACTION_DOWN) {
            if (mask == 0) mask = 1;
            emitPointer(mask);
        } else if (action == MotionEvent.ACTION_MOVE) {
            if (mask == 0 && activeButtons != 0) mask = activeButtons;
            emitPointer(mask);
        } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            emitPointer(0);
        }
        return true;
    }

    private boolean handleDirectTouch(MotionEvent e) {
        int action = e.getActionMasked();
        float[] pt = pointerPosition;
        switch (action) {
            case MotionEvent.ACTION_DOWN:
                main.removeCallbacks(longPressRunnable);
                primaryId = e.getPointerId(0);
                downX = lastX = e.getX();
                downY = lastY = e.getY();
                dragging = false;
                twoFingerMode = false;
                twoFingerMoved = false;
                longPressTriggered = false;
                scrollAccumX = scrollAccumY = 0f;
                if (mapToFb(downX, downY, pt)) {
                    cursorX = pt[0];
                    cursorY = pt[1];
                    emitPointer(0);
                }
                main.postDelayed(longPressRunnable, longPressTimeout);
                return true;

            case MotionEvent.ACTION_POINTER_DOWN:
                main.removeCallbacks(longPressRunnable);
                if (!dragging && e.getPointerCount() == 2) {
                    twoFingerMode = true;
                    twoFingerMoved = false;
                    lastX = (e.getX(0) + e.getX(1)) * 0.5f;
                    lastY = (e.getY(0) + e.getY(1)) * 0.5f;
                    scrollAccumX = scrollAccumY = 0f;
                }
                return true;

            case MotionEvent.ACTION_MOVE:
                if (twoFingerMode && e.getPointerCount() >= 2) {
                    float cx = (e.getX(0) + e.getX(1)) * 0.5f;
                    float cy = (e.getY(0) + e.getY(1)) * 0.5f;
                    float dx = cx - lastX;
                    float dy = cy - lastY;
                    lastX = cx;
                    lastY = cy;
                    handleTwoFingerScroll(dx, dy);
                    return true;
                }
                if (twoFingerMode) return true;
                if (longPressTriggered) return true;
                int idx = e.findPointerIndex(primaryId);
                if (idx < 0) return true;
                float px = e.getX(idx), py = e.getY(idx);
                if (!dragging) {
                    if (Math.hypot(px - downX, py - downY) > touchSlop) {
                        main.removeCallbacks(longPressRunnable);
                        dragging = true;
                        if (mapToFb(downX, downY, pt)) {
                            cursorX = pt[0];
                            cursorY = pt[1];
                        }
                        emitPointer(1);
                    }
                }
                if (dragging && mapToFb(px, py, pt)) {
                    cursorX = pt[0];
                    cursorY = pt[1];
                    emitPointer(1);
                }
                return true;

            case MotionEvent.ACTION_POINTER_UP:
                if (e.getPointerCount() <= 2) endScroll();
                if (twoFingerMode && e.getPointerCount() <= 2) {
                    if (!twoFingerMoved) {
                        performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                        sendClickAtCursor(4);
                        twoFingerMoved = true;
                    }
                }
                return true;

            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                endScroll();
                main.removeCallbacks(longPressRunnable);
                if (dragging) {
                    if (action == MotionEvent.ACTION_UP && mapToFb(e.getX(), e.getY(), pt)) {
                        cursorX = pt[0];
                        cursorY = pt[1];
                    }
                    emitPointer(0);
                } else if (!twoFingerMode && !longPressTriggered && action == MotionEvent.ACTION_UP) {
                    sendClickAtCursor(1);
                }
                primaryId = -1;
                dragging = false;
                twoFingerMode = false;
                longPressTriggered = false;
                return true;
        }
        return true;
    }

    private boolean handleTrackpadTouch(MotionEvent e) {
        int action = e.getActionMasked();
        switch (action) {
            case MotionEvent.ACTION_DOWN:
                primaryId = e.getPointerId(0);
                downX = lastX = e.getX();
                downY = lastY = e.getY();
                dragging = false;
                twoFingerMode = false;
                twoFingerMoved = false;
                scrollAccumX = scrollAccumY = 0f;
                long now = System.currentTimeMillis();
                doubleTapDragging = (now - lastTapTime < 260);
                if (doubleTapDragging) {
                    emitPointer(1);
                }
                return true;

            case MotionEvent.ACTION_POINTER_DOWN:
                if (doubleTapDragging) {
                    emitPointer(0);
                    doubleTapDragging = false;
                }
                if (e.getPointerCount() == 2) {
                    twoFingerMode = true;
                    twoFingerMoved = false;
                    lastX = (e.getX(0) + e.getX(1)) * 0.5f;
                    lastY = (e.getY(0) + e.getY(1)) * 0.5f;
                    scrollAccumX = scrollAccumY = 0f;
                }
                return true;

            case MotionEvent.ACTION_MOVE:
                if (twoFingerMode && e.getPointerCount() >= 2) {
                    float cx = (e.getX(0) + e.getX(1)) * 0.5f;
                    float cy = (e.getY(0) + e.getY(1)) * 0.5f;
                    float dx = cx - lastX;
                    float dy = cy - lastY;
                    lastX = cx;
                    lastY = cy;
                    handleTwoFingerScroll(dx, dy);
                    return true;
                }
                if (twoFingerMode) return true;
                int idx = e.findPointerIndex(primaryId);
                if (idx < 0) return true;
                float px = e.getX(idx), py = e.getY(idx);
                float dx = px - lastX;
                float dy = py - lastY;
                lastX = px;
                lastY = py;
                if (Math.hypot(px - downX, py - downY) > touchSlop) {
                    dragging = true;
                }
                float speed = Math.hypot(dx, dy) > 12f ? 1.55f : 1.05f;
                cursorX = Math.max(0f, Math.min(fbW - 1, cursorX + dx * speed));
                cursorY = Math.max(0f, Math.min(fbH - 1, cursorY + dy * speed));
                emitPointer(doubleTapDragging ? 1 : 0);
                return true;

            case MotionEvent.ACTION_POINTER_UP:
                if (e.getPointerCount() <= 2) endScroll();
                if (twoFingerMode && !twoFingerMoved && e.getPointerCount() <= 2) {
                    performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                    sendClickAtCursor(4);
                    twoFingerMoved = true;
                }
                return true;

            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                endScroll();
                if (doubleTapDragging) {
                    emitPointer(0);
                    doubleTapDragging = false;
                } else if (!dragging && !twoFingerMode && action == MotionEvent.ACTION_UP) {
                    lastTapTime = System.currentTimeMillis();
                    sendClickAtCursor(1);
                }
                primaryId = -1;
                dragging = false;
                twoFingerMode = false;
                return true;
        }
        return true;
    }

    private void endScroll() {
        if (smoothScrolling && target != null) target.onScroll(0f, 0f, true);
        smoothScrolling = false;
    }

    private void handleTwoFingerScroll(float dx, float dy) {
        final float stepPx = 28f;
        scrollAccumY += dy;
        scrollAccumX += dx;
        // Threshold the cumulative displacement, not individual MOVE packets.
        // Slow two-finger gestures must not turn into a right-click on lift.
        if (!twoFingerMoved) {
            if (Math.hypot(scrollAccumX, scrollAccumY) < touchSlop * 0.5f) return;
            twoFingerMoved = true;
        }
        // Mutter uses 10 axis units per emulated wheel notch.
        if (target != null && target.onScroll(-scrollAccumX * 10f / stepPx,
                -scrollAccumY * 10f / stepPx, false)) {
            smoothScrolling = true;
            scrollAccumX = scrollAccumY = 0f;
            return;
        }
        while (scrollAccumY >= stepPx) {
            sendWheelStep(8);
            scrollAccumY -= stepPx;
        }
        while (scrollAccumY <= -stepPx) {
            sendWheelStep(16);
            scrollAccumY += stepPx;
        }
        while (scrollAccumX >= stepPx) {
            sendWheelStep(32);
            scrollAccumX -= stepPx;
        }
        while (scrollAccumX <= -stepPx) {
            sendWheelStep(64);
            scrollAccumX += stepPx;
        }
    }

    /** Zero-copy OpenGL ES 3.0 renderer (Mali/Adreno GPU dirty-rect upload + 120 Hz cursor sprite). */
    private final class GlRenderer implements Renderer {
        private static final String VS =
                "#version 300 es\n"
                        + "layout(location=0) in vec2 aPos;\n"
                        + "layout(location=1) in vec2 aUv;\n"
                        + "out vec2 vUv;\n"
                        + "void main() {\n"
                        + "  vUv = aUv;\n"
                        + "  gl_Position = vec4(aPos, 0.0, 1.0);\n"
                        + "}\n";

        private static final String FS =
                "#version 300 es\n"
                        + "precision mediump float;\n"
                        + "uniform sampler2D uTex;\n"
                        + "uniform float uSwapRB;\n"
                        + "uniform float uForceOpaque;\n"
                        + "in vec2 vUv;\n"
                        + "out vec4 fragColor;\n"
                        + "void main() {\n"
                        + "  vec4 t = texture(uTex, vUv);\n"
                        + "  vec3 rgb = (uSwapRB > 0.5) ? t.bgr : t.rgb;\n"
                        + "  float a = (uForceOpaque > 0.5) ? 1.0 : t.a;\n"
                        + "  fragColor = vec4(rgb, a);\n"
                        + "}\n";

        private int program;
        private int uTex, uSwapRB, uForceOpaque;
        private int desktopTex, cursorTex;
        private int allocW, allocH;
        private final FloatBuffer quadBuf;
        private final float[] quadData = new float[16];
        private final Rect dirtyCopy = new Rect();
        private ByteBuffer cursorUploadBuf;

        GlRenderer() {
            quadBuf = ByteBuffer.allocateDirect(16 * 4)
                    .order(ByteOrder.nativeOrder())
                    .asFloatBuffer();
        }

        @Override
        public void onSurfaceCreated(GL10 gl, EGLConfig config) {
            GLES30.glClearColor(0f, 0f, 0f, 1f);
            GLES30.glDisable(GLES30.GL_DEPTH_TEST);
            GLES30.glDisable(GLES30.GL_CULL_FACE);

            program = buildProgram(VS, FS);
            uTex = GLES30.glGetUniformLocation(program, "uTex");
            uSwapRB = GLES30.glGetUniformLocation(program, "uSwapRB");
            uForceOpaque = GLES30.glGetUniformLocation(program, "uForceOpaque");

            int[] tex = new int[2];
            GLES30.glGenTextures(2, tex, 0);
            desktopTex = tex[0];
            cursorTex = tex[1];
            configureTexture(desktopTex);
            configureTexture(cursorTex);

            synchronized (fbLock) {
                allocW = 0;
                allocH = 0;
                texNeedsAlloc = true;
                if (fbW > 1 && fbH > 1) {
                    pendingDirty.set(0, 0, fbW, fbH);
                }
                if (cursorVisible && cursorW > 0 && cursorH > 0) {
                    cursorTexDirty = true;
                }
            }
        }

        @Override
        public void onSurfaceChanged(GL10 gl, int width, int height) {
            GLES30.glViewport(0, 0, width, height);
        }

        @Override
        public void onDrawFrame(GL10 gl) {
            GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT);

            ByteBuffer mapped;
            int fbOff;
            int[] rfbArr;
            IntBuffer rfbBuf;
            int w, h, fmt;
            boolean needAlloc;
            float dl, dt, dr, db;
            int vw, vh;
            boolean cVis, cDirty;
            int cw, ch, cHotX, cHotY, cFmt;
            byte[] cBytesCopy = null;
            float cx, cy;

            synchronized (fbLock) {
                mapped = shmBuf;
                fbOff = shmFbOffset;
                rfbArr = rfbPixels;
                rfbBuf = rfbIntBuf;
                w = fbW;
                h = fbH;
                fmt = fbFormat;
                needAlloc = texNeedsAlloc || allocW != w || allocH != h;
                texNeedsAlloc = false;
                dirtyCopy.set(pendingDirty);
                pendingDirty.setEmpty();
                dl = dstRect.left;
                dt = dstRect.top;
                dr = dstRect.right;
                db = dstRect.bottom;
                vw = viewW;
                vh = viewH;

                cVis = showCursor && cursorVisible && cursorW > 0 && cursorH > 0;
                cw = cursorW;
                ch = cursorH;
                cHotX = cursorHotX;
                cHotY = cursorHotY;
                cFmt = cursorFormat;
                renderedCursorRevision = cursorRevision;
                cx = cursorX;
                cy = cursorY;
                boolean canDraw = (w > 1 && h > 1 && dr > dl && db > dt);
                cDirty = canDraw && cursorTexDirty && cursorBytes != null && cursorW > 0 && cursorH > 0;
                if (cDirty) {
                    int n = cw * ch * 4;
                    cBytesCopy = new byte[n];
                    System.arraycopy(cursorBytes, 0, cBytesCopy, 0, n);
                    cursorTexDirty = false;
                }
            }

            if (w <= 1 || h <= 1 || dr <= dl || db <= dt) return;

            GLES30.glUseProgram(program);
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0);
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, desktopTex);
            GLES30.glUniform1i(uTex, 0);

            if (needAlloc) {
                GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 4);
                GLES30.glPixelStorei(GLES30.GL_UNPACK_ROW_LENGTH, 0);
                GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8, w, h, 0,
                        GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null);
                allocW = w;
                allocH = h;
                dirtyCopy.set(0, 0, w, h);
            }

            boolean uploaded = false;
            if (!dirtyCopy.isEmpty()) {
                int ux = dirtyCopy.left;
                int uy = dirtyCopy.top;
                int uw = dirtyCopy.width();
                int uh = dirtyCopy.height();
                GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 4);
                GLES30.glPixelStorei(GLES30.GL_UNPACK_ROW_LENGTH, w);
                if (mapped != null) {
                    int pos = fbOff + (uy * w + ux) * 4;
                    if (pos >= 0 && pos + ((uh - 1) * w + uw) * 4 <= mapped.capacity()) {
                        ByteBuffer slice = mapped.duplicate();
                        slice.position(pos);
                        GLES30.glTexSubImage2D(GLES30.GL_TEXTURE_2D, 0, ux, uy, uw, uh,
                                GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, slice);
                        uploaded = true;
                    }
                } else if (rfbArr != null && rfbBuf != null) {
                    int pos = uy * w + ux;
                    if (pos >= 0 && pos + (uh - 1) * w + uw <= rfbArr.length) {
                        rfbBuf.position(pos);
                        GLES30.glTexSubImage2D(GLES30.GL_TEXTURE_2D, 0, ux, uy, uw, uh,
                                GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, rfbBuf);
                        uploaded = true;
                    }
                }
                GLES30.glPixelStorei(GLES30.GL_UNPACK_ROW_LENGTH, 0);
            }

            // Draw desktop quad
            GLES30.glDisable(GLES30.GL_BLEND);
            GLES30.glUniform1f(uSwapRB, fmt == 0 ? 1.0f : 0.0f);
            GLES30.glUniform1f(uForceOpaque, 1.0f);
            drawQuad(dl, dt, dr, db, vw, vh);

            // Count actual desktop draws, excluding cursor-only redraws and
            // merged notifications that never reached the GLES renderer.
            Runnable listener = onDesktopDraw;
            if (uploaded && listener != null) listener.run();

            // Upload cursor bitmap if changed
            if (cDirty && cBytesCopy != null) {
                int n = cw * ch * 4;
                if (cursorUploadBuf == null || cursorUploadBuf.capacity() < n) {
                    cursorUploadBuf = ByteBuffer.allocateDirect(Math.max(n, 64 * 64 * 4));
                }
                cursorUploadBuf.clear();
                cursorUploadBuf.put(cBytesCopy, 0, n);
                cursorUploadBuf.flip();
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, cursorTex);
                GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 4);
                GLES30.glPixelStorei(GLES30.GL_UNPACK_ROW_LENGTH, 0);
                GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8, cw, ch, 0,
                        GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, cursorUploadBuf);
            }

            // Draw the GPU cursor sprite on top (with anti-giant-cursor cap)
            if (cVis) {
                float scale = (dr - dl) / (float) w;
                // Cap abnormally large drag/HiDPI cursor textures so grabbing a window never turns giant
                float maxCursorDim = 48f;
                float cursorScale = scale;
                float maxSide = Math.max(cw, ch);
                if (maxSide > maxCursorDim) {
                    cursorScale = scale * (maxCursorDim / maxSide);
                }
                float cl = dl + cx * scale - cHotX * cursorScale;
                float ct = dt + cy * scale - cHotY * cursorScale;
                float cr = cl + cw * cursorScale;
                float cb = ct + ch * cursorScale;
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, cursorTex);
                GLES30.glEnable(GLES30.GL_BLEND);
                GLES30.glBlendFunc(GLES30.GL_ONE, GLES30.GL_ONE_MINUS_SRC_ALPHA);
                GLES30.glUniform1f(uSwapRB, cFmt == 0 ? 1.0f : 0.0f);
                GLES30.glUniform1f(uForceOpaque, 0.0f);
                drawQuad(cl, ct, cr, cb, vw, vh);
                GLES30.glDisable(GLES30.GL_BLEND);
            }
        }

        private void drawQuad(float left, float top, float right, float bottom, int vw, int vh) {
            float x0 = (left / vw) * 2f - 1f;
            float x1 = (right / vw) * 2f - 1f;
            float y0 = 1f - (top / vh) * 2f;
            float y1 = 1f - (bottom / vh) * 2f;

            // Triangle strip: TL, BL, TR, BR
            quadData[0] = x0; quadData[1] = y0; quadData[2] = 0f; quadData[3] = 0f;
            quadData[4] = x0; quadData[5] = y1; quadData[6] = 0f; quadData[7] = 1f;
            quadData[8] = x1; quadData[9] = y0; quadData[10] = 1f; quadData[11] = 0f;
            quadData[12] = x1; quadData[13] = y1; quadData[14] = 1f; quadData[15] = 1f;
            quadBuf.clear();
            quadBuf.put(quadData);
            quadBuf.position(0);

            GLES30.glEnableVertexAttribArray(0);
            GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 16, quadBuf);
            quadBuf.position(2);
            GLES30.glEnableVertexAttribArray(1);
            GLES30.glVertexAttribPointer(1, 2, GLES30.GL_FLOAT, false, 16, quadBuf);
            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4);
        }

        private void configureTexture(int texId) {
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texId);
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR);
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR);
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE);
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE);
        }

        private int buildProgram(String vsSrc, String fsSrc) {
            int vs = compileShader(GLES30.GL_VERTEX_SHADER, vsSrc);
            int fs = compileShader(GLES30.GL_FRAGMENT_SHADER, fsSrc);
            int p = GLES30.glCreateProgram();
            GLES30.glAttachShader(p, vs);
            GLES30.glAttachShader(p, fs);
            GLES30.glLinkProgram(p);
            GLES30.glDeleteShader(vs);
            GLES30.glDeleteShader(fs);
            return p;
        }

        private int compileShader(int type, String src) {
            int s = GLES30.glCreateShader(type);
            GLES30.glShaderSource(s, src);
            GLES30.glCompileShader(s);
            return s;
        }
    }
}
