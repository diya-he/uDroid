// SPDX-License-Identifier: GPL-3.0-or-later

package dev.udroid.panel;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.os.Handler;
import android.os.Looper;
import android.view.HapticFeedbackConstants;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.PointerIcon;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.ViewConfiguration;

/**
 * Full-screen Ubuntu desktop surface with dual input modes (Direct Touch Mouse + Laptop Trackpad),
 * physical mouse/stylus hover & wheel support, and crisp RichCursor overlay.
 * Inspired by iDroid's PanelView + MacTouchMouse.
 */
final class DesktopView extends SurfaceView implements SurfaceHolder.Callback {
    interface InputTarget {
        void onPointer(int x, int y, int buttonMask);
        void onSurfaceSizeChanged(int viewW, int viewH);
    }

    private final Object fbLock = new Object();
    private final Object surfaceLock = new Object();
    private Bitmap frameBitmap;
    private int fbW = 1, fbH = 1;
    private Bitmap cursorBitmap;
    private int cursorHotX, cursorHotY;
    private float cursorX = 120f, cursorY = 120f;
    private boolean showCursor = true;

    private final RectF dstRect = new RectF();
    private final Rect srcRect = new Rect();
    private final Paint blitPaint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final Paint cursorFill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint cursorStroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path defaultCursorPath = new Path();

    private volatile boolean surfaceReady;
    private volatile boolean frameDirty;
    private volatile boolean renderRunning;
    private Thread renderThread;
    private final Object renderSignal = new Object();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final PointerIcon hiddenPointer;
    private InputTarget target;

    // Input state
    private boolean trackpadMode = false;
    private final int touchSlop;
    private final int longPressTimeout;
    private int activeButtons = 0;

    // Gesture tracking
    private int primaryId = -1;
    private float downX, downY, lastX, lastY;
    private float scrollAccumX, scrollAccumY;
    private boolean dragging;
    private boolean twoFingerMode;
    private boolean twoFingerMoved;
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
        getHolder().addCallback(this);
        setFocusable(true);
        setFocusableInTouchMode(true);
        hiddenPointer = PointerIcon.getSystemIcon(context, PointerIcon.TYPE_NULL);
        setPointerIcon(hiddenPointer);

        touchSlop = ViewConfiguration.get(context).getScaledTouchSlop();
        longPressTimeout = ViewConfiguration.getLongPressTimeout();

        cursorFill.setColor(Color.WHITE);
        cursorFill.setStyle(Paint.Style.FILL);
        cursorStroke.setColor(Color.BLACK);
        cursorStroke.setStyle(Paint.Style.STROKE);
        cursorStroke.setStrokeWidth(2.2f);
        cursorStroke.setStrokeJoin(Paint.Join.ROUND);

        // Crisp fallback arrow cursor (18px tall)
        defaultCursorPath.moveTo(0, 0);
        defaultCursorPath.lineTo(0, 22);
        defaultCursorPath.lineTo(6, 17);
        defaultCursorPath.lineTo(10, 25);
        defaultCursorPath.lineTo(13, 23.5f);
        defaultCursorPath.lineTo(9, 15.5f);
        defaultCursorPath.lineTo(16, 15.5f);
        defaultCursorPath.close();
    }

    void setInputTarget(InputTarget t) {
        this.target = t;
    }

    void setTrackpadMode(boolean enabled) {
        this.trackpadMode = enabled;
    }

    boolean isTrackpadMode() {
        return trackpadMode;
    }

    void updateFrame(int[] pixels, int w, int h, Rect dirtyRect) {
        synchronized (fbLock) {
            boolean recreated = false;
            if (frameBitmap == null || fbW != w || fbH != h) {
                if (frameBitmap != null) frameBitmap.recycle();
                frameBitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                fbW = w;
                fbH = h;
                cursorX = Math.min(cursorX, Math.max(0, w - 1));
                cursorY = Math.min(cursorY, Math.max(0, h - 1));
                recomputeLayoutLocked(getWidth(), getHeight());
                recreated = true;
            }
            if (recreated || dirtyRect == null) {
                frameBitmap.setPixels(pixels, 0, w, 0, 0, w, h);
            } else {
                int l = Math.max(0, Math.min(w, dirtyRect.left));
                int t = Math.max(0, Math.min(h, dirtyRect.top));
                int r = Math.max(l, Math.min(w, dirtyRect.right));
                int b = Math.max(t, Math.min(h, dirtyRect.bottom));
                int dw = r - l;
                int dh = b - t;
                if (dw > 0 && dh > 0) {
                    frameBitmap.setPixels(pixels, t * w + l, w, l, t, dw, dh);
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
                if (frameBitmap != null) {
                    frameBitmap.recycle();
                    frameBitmap = null;
                }
                recomputeLayoutLocked(getWidth(), getHeight());
            }
        }
        requestRender();
    }

    void updateCursor(Bitmap bmp, int hotX, int hotY) {
        synchronized (fbLock) {
            if (cursorBitmap != null && cursorBitmap != bmp) {
                cursorBitmap.recycle();
            }
            cursorBitmap = bmp;
            cursorHotX = hotX;
            cursorHotY = hotY;
        }
        requestRender();
    }

    void moveCursorFromServer(int x, int y) {
        cursorX = Math.max(0, Math.min(fbW - 1, x));
        cursorY = Math.max(0, Math.min(fbH - 1, y));
        requestRender();
    }

    void requestRender() {
        synchronized (renderSignal) {
            frameDirty = true;
            renderSignal.notifyAll();
        }
    }

    private void startRenderLoop() {
        if (renderRunning) return;
        renderRunning = true;
        renderThread = new Thread(() -> {
            while (renderRunning) {
                synchronized (renderSignal) {
                    while (renderRunning && (!frameDirty || !surfaceReady)) {
                        try { renderSignal.wait(250); } catch (InterruptedException e) { break; }
                    }
                    if (!renderRunning) break;
                    frameDirty = false;
                }
                renderNow();
            }
        }, "udroid-render");
        renderThread.start();
    }

    private void stopRenderLoop() {
        renderRunning = false;
        synchronized (renderSignal) {
            renderSignal.notifyAll();
        }
        if (renderThread != null) {
            renderThread.interrupt();
            renderThread = null;
        }
    }

    void renderNow() {
        synchronized (surfaceLock) {
            if (!surfaceReady) return;
            SurfaceHolder holder = getHolder();
            Canvas canvas = null;
            try {
                try {
                    canvas = holder.lockHardwareCanvas();
                } catch (Throwable ignored) {
                    canvas = null;
                }
                if (canvas == null) canvas = holder.lockCanvas();
                if (canvas == null) return;
                canvas.drawColor(Color.BLACK);
                synchronized (fbLock) {
                    if (frameBitmap != null && !dstRect.isEmpty()) {
                        srcRect.set(0, 0, fbW, fbH);
                        canvas.drawBitmap(frameBitmap, srcRect, dstRect, blitPaint);
                        if (showCursor && cursorBitmap != null) {
                            float sx = dstRect.left + (cursorX / (float) fbW) * dstRect.width();
                            float sy = dstRect.top + (cursorY / (float) fbH) * dstRect.height();
                            float scale = dstRect.width() / (float) fbW;
                            canvas.save();
                            canvas.translate(sx - cursorHotX * scale, sy - cursorHotY * scale);
                            canvas.scale(scale, scale);
                            canvas.drawBitmap(cursorBitmap, 0, 0, blitPaint);
                            canvas.restore();
                        }
                    }
                }
            } catch (Throwable ignored) {
            } finally {
                if (canvas != null) {
                    try { holder.unlockCanvasAndPost(canvas); } catch (Throwable ignored) {}
                }
            }
        }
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

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        surfaceReady = true;
        synchronized (fbLock) {
            recomputeLayoutLocked(getWidth(), getHeight());
        }
        startRenderLoop();
        requestRender();
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        synchronized (fbLock) {
            recomputeLayoutLocked(width, height);
        }
        requestRender();
        if (target != null) {
            target.onSurfaceSizeChanged(width, height);
        }
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        synchronized (surfaceLock) {
            surfaceReady = false;
        }
        stopRenderLoop();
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
        activeButtons = mask;
        if (target != null) {
            target.onPointer(Math.round(cursorX), Math.round(cursorY), mask);
        }
        if (cursorBitmap != null) requestRender();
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
        // Hide Android's system pointer over the Linux desktop so only Ubuntu's native cursor is shown (no double cursor)
        return hiddenPointer;
    }

    @Override
    public boolean onGenericMotionEvent(MotionEvent event) {
        float[] pt = new float[2];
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
                for (int i = 0; i < vSteps; i++) sendWheelStep(8); // up
            } else if (v < -0.05f) {
                for (int i = 0; i < vSteps; i++) sendWheelStep(16); // down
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
        float[] pt = new float[2];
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
        float[] pt = new float[2];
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
                    if (Math.hypot(dx, dy) > 2f) twoFingerMoved = true;
                    handleTwoFingerScroll(dx, dy);
                    return true;
                }
                if (longPressTriggered) return true;
                int idx = e.findPointerIndex(primaryId);
                if (idx < 0) return true;
                float px = e.getX(idx), py = e.getY(idx);
                if (!dragging) {
                    if (Math.hypot(px - downX, py - downY) > touchSlop) {
                        main.removeCallbacks(longPressRunnable);
                        dragging = true;
                        emitPointer(1); // press left button at origin
                    }
                }
                if (dragging && mapToFb(px, py, pt)) {
                    cursorX = pt[0];
                    cursorY = pt[1];
                    emitPointer(1);
                }
                return true;

            case MotionEvent.ACTION_POINTER_UP:
                if (twoFingerMode && e.getPointerCount() <= 2) {
                    if (!twoFingerMoved) {
                        performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                        sendClickAtCursor(4); // 2-finger tap = right click
                        twoFingerMoved = true;
                    }
                }
                return true;

            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                main.removeCallbacks(longPressRunnable);
                if (dragging) {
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
                    if (Math.hypot(dx, dy) > 2f) twoFingerMoved = true;
                    handleTwoFingerScroll(dx, dy);
                    return true;
                }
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
                // Adaptive trackpad speed
                float speed = Math.hypot(dx, dy) > 12f ? 1.55f : 1.05f;
                cursorX = Math.max(0f, Math.min(fbW - 1, cursorX + dx * speed));
                cursorY = Math.max(0f, Math.min(fbH - 1, cursorY + dy * speed));
                emitPointer(doubleTapDragging ? 1 : 0);
                return true;

            case MotionEvent.ACTION_POINTER_UP:
                if (twoFingerMode && !twoFingerMoved && e.getPointerCount() <= 2) {
                    performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                    sendClickAtCursor(4);
                    twoFingerMoved = true;
                }
                return true;

            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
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

    private void handleTwoFingerScroll(float dx, float dy) {
        final float stepPx = 28f;
        scrollAccumY += dy;
        scrollAccumX += dx;
        while (scrollAccumY >= stepPx) {
            sendWheelStep(8); // scroll up (natural scroll)
            scrollAccumY -= stepPx;
        }
        while (scrollAccumY <= -stepPx) {
            sendWheelStep(16); // scroll down
            scrollAccumY += stepPx;
        }
        while (scrollAccumX >= stepPx) {
            sendWheelStep(32); // scroll left
            scrollAccumX -= stepPx;
        }
        while (scrollAccumX <= -stepPx) {
            sendWheelStep(64); // scroll right
            scrollAccumX += stepPx;
        }
    }
}
