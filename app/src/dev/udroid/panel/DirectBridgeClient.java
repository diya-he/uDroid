// SPDX-License-Identifier: GPL-3.0-or-later

package dev.udroid.panel;

import android.util.Log;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.util.concurrent.LinkedBlockingQueue;

/**
 * Ultra-low-latency direct client for udroid-bridge (GNOME Wayland headless).
 * Pixel frames stay in zero-copy mmap shared memory (/tmp/.udroid_fb) and are uploaded
 * directly to Android Mali/Adreno GPU via GLES30 glTexSubImage2D; only tiny 24-36 byte
 * control/input packets traverse the local loopback socket.
 */
final class DirectBridgeClient {
    private static final String TAG = "uDroidBridge";

    static final int BRIDGE_PORT = 15902;
    static final int SHM_HEADER_SIZE = 65536;
    static final int CURSOR_DATA_OFF = 4096;

    private static final int S2C_FRAME_READY = 1;
    private static final int S2C_CURSOR_UPDATE = 2;

    private static final int C2S_POINTER_ABS = 1;
    private static final int C2S_POINTER_BTN = 2;
    private static final int C2S_POINTER_AXIS = 3;
    private static final int C2S_KEY_SYM = 4;
    private static final int C2S_RESIZE = 5;
    private static final int C2S_KEY_CODE = 6;

    // Linux input-event-codes.h mouse buttons
    private static final int BTN_LEFT = 272;
    private static final int BTN_RIGHT = 273;
    private static final int BTN_MIDDLE = 274;

    interface Listener {
        void onConnected(int width, int height);
        void onShmFrameDirty(ByteBuffer shmBuf, int fbOffset, int fbW, int fbH, int format,
                             int dx, int dy, int dw, int dh);
        void onCursorUpdated(boolean visible, int hotX, int hotY, int cw, int ch,
                             int format, ByteBuffer shmBuf, int cursorOffset);
        void onDisconnected(String reason);
    }

    private final String host;
    private final int port;
    private final File shmFile;
    private final Listener listener;

    private volatile boolean running;
    private volatile boolean connected;
    private Socket socket;
    private DataInputStream in;
    private DataOutputStream out;
    private final Object outLock = new Object();
    private Thread rxThread;
    private Thread txThread;
    private final LinkedBlockingQueue<Runnable> txQueue = new LinkedBlockingQueue<>(512);

    private RandomAccessFile shmRaf;
    private MappedByteBuffer shmMap;
    private long shmMapSize;
    private int fbW, fbH;
    private boolean notifiedConnected;

    // Pointer state & lossless motion coalescing
    private final Object ptrLock = new Object();
    private int lastButtonBits = 0;
    private int lastSentX = -1, lastSentY = -1;
    private Motion queuedMotion;

    private final class Motion implements Runnable {
        int x, y;
        @Override public void run() {
            synchronized (ptrLock) {
                if (queuedMotion == this) queuedMotion = null;
            }
            writePacket(C2S_POINTER_ABS, x * 16, y * 16, 0, 0, 0);
        }
    }

    DirectBridgeClient(String host, int port, File shmFile, Listener listener) {
        this.host = host;
        this.port = port;
        this.shmFile = shmFile;
        this.listener = listener;
    }

    synchronized void start() {
        if (running) return;
        running = true;
        txQueue.clear();
        txThread = new Thread(this::txLoop, "udroid-br-tx");
        txThread.start();
        rxThread = new Thread(this::rxLoop, "udroid-br-rx");
        rxThread.start();
    }

    synchronized void stop() {
        running = false;
        connected = false;
        closeSocketQuietly();
        closeShmQuietly();
        txQueue.clear();
        if (txThread != null) { txThread.interrupt(); txThread = null; }
        if (rxThread != null) { rxThread.interrupt(); rxThread = null; }
    }

    boolean isConnected() {
        return connected;
    }

    void requestResize(int w, int h) {
        final int cw = Math.max(320, Math.min(4096, w & ~1));
        final int ch = Math.max(240, Math.min(4096, h & ~1));
        if (!connected) return;
        enqueueTx(() -> writePacket(C2S_RESIZE, cw, ch, 0, 0, 0));
    }

    /** Translates DesktopView's pointer+mask into Mutter RemoteDesktop motion/button/axis calls. */
    void sendPointer(int x, int y, int buttonMask) {
        if (!connected) return;
        final int cx = Math.max(0, Math.min(Math.max(0, fbW > 0 ? fbW - 1 : 4095), x));
        final int cy = Math.max(0, Math.min(Math.max(0, fbH > 0 ? fbH - 1 : 4095), y));
        final int btnBits = buttonMask & 0x07;
        final int wheelBits = buttonMask & 0x78;

        int prevBtns;
        boolean moved;
        synchronized (ptrLock) {
            prevBtns = lastButtonBits;
            moved = (cx != lastSentX || cy != lastSentY);
            if (btnBits == prevBtns && wheelBits == 0) {
                // Pure hover/drag motion: coalesce rapid moves so input never lags behind
                if (!moved) return;
                lastSentX = cx;
                lastSentY = cy;
                if (queuedMotion == null) {
                    queuedMotion = new Motion();
                    enqueueTx(queuedMotion);
                }
                queuedMotion.x = cx;
                queuedMotion.y = cy;
                return;
            }
            // Button or wheel transition: flush exact position first, then emit exact button/wheel
            lastButtonBits = btnBits;
            // Seal this move. A later drag cannot rewrite a queued pre-click position.
            queuedMotion = null;
            lastSentX = cx;
            lastSentY = cy;
        }

        if (moved) {
            enqueueTx(() -> writePacket(C2S_POINTER_ABS, cx * 16, cy * 16, 0, 0, 0));
        }
        int diff = btnBits ^ prevBtns;
        if ((diff & 1) != 0) {
            final int down = (btnBits & 1) != 0 ? 1 : 0;
            enqueueTx(() -> writePacket(C2S_POINTER_BTN, BTN_LEFT, down, 0, 0, 0));
        }
        if ((diff & 2) != 0) {
            final int down = (btnBits & 2) != 0 ? 1 : 0;
            enqueueTx(() -> writePacket(C2S_POINTER_BTN, BTN_MIDDLE, down, 0, 0, 0));
        }
        if ((diff & 4) != 0) {
            final int down = (btnBits & 4) != 0 ? 1 : 0;
            enqueueTx(() -> writePacket(C2S_POINTER_BTN, BTN_RIGHT, down, 0, 0, 0));
        }
        if ((wheelBits & 8) != 0) {
            enqueueTx(() -> writePacket(C2S_POINTER_AXIS, 0, -1, 0, 0, 0)); // scroll up
        }
        if ((wheelBits & 16) != 0) {
            enqueueTx(() -> writePacket(C2S_POINTER_AXIS, 0, 1, 0, 0, 0)); // scroll down
        }
        if ((wheelBits & 32) != 0) {
            enqueueTx(() -> writePacket(C2S_POINTER_AXIS, 1, -1, 0, 0, 0)); // scroll left
        }
        if ((wheelBits & 64) != 0) {
            enqueueTx(() -> writePacket(C2S_POINTER_AXIS, 1, 1, 0, 0, 0)); // scroll right
        }
    }

    // Mutter NotifyPointerAxis accepts fractional deltas and an explicit end event.
    void sendScroll(float dx, float dy, boolean finish) {
        if (!connected) return;
        int x = Math.round(dx * 16f);
        int y = Math.round(dy * 16f);
        if (!finish && x == 0 && y == 0) return;
        synchronized (ptrLock) {
            queuedMotion = null;
            enqueueTx(() -> writePacket(C2S_POINTER_AXIS, 0, 0, x, y, finish ? 5 : 4));
        }
    }

    void sendKey(int keySym, boolean down) {
        if (!connected || keySym == 0) return;
        enqueueTx(() -> writePacket(C2S_KEY_SYM, keySym, down ? 1 : 0, 0, 0, 0));
    }

    void sendKeyCode(int code, boolean down, boolean canceled) {
        if (!connected) return;
        enqueueTx(() -> writePacket(C2S_KEY_CODE, code, down ? 1 : 0, canceled ? 1 : 0, 0, 0));
    }

    private void enqueueTx(Runnable r) {
        if (!running) return;
        if (!txQueue.offer(r)) {
            txQueue.poll();
            txQueue.offer(r);
        }
    }

    private void txLoop() {
        while (running) {
            try {
                Runnable task = txQueue.take();
                task.run();
            } catch (InterruptedException e) {
                if (!running) break;
            } catch (Throwable ignored) {
            }
        }
    }

    private final byte[] txPacketBuf = new byte[24];
    private final ByteBuffer txBb = ByteBuffer.wrap(txPacketBuf).order(ByteOrder.LITTLE_ENDIAN);

    private void writePacket(int type, int a, int b, int c, int d, int e) {
        synchronized (outLock) {
            if (!connected || out == null) return;
            try {
                txBb.clear();
                txBb.putInt(type);
                txBb.putInt(a);
                txBb.putInt(b);
                txBb.putInt(c);
                txBb.putInt(d);
                txBb.putInt(e);
                out.write(txPacketBuf, 0, 24);
                out.flush();
            } catch (IOException ex) {
                closeSocketQuietly();
            }
        }
    }

    private void rxLoop() {
        byte[] pkt = new byte[36];
        ByteBuffer bb = ByteBuffer.wrap(pkt).order(ByteOrder.LITTLE_ENDIAN);
        while (running) {
            String reason = null;
            try {
                Socket s = new Socket();
                s.connect(new InetSocketAddress(host, port), 1500);
                s.setTcpNoDelay(true);
                synchronized (outLock) {
                    this.socket = s;
                    this.in = new DataInputStream(new BufferedInputStream(s.getInputStream(), 16384));
                    this.out = new DataOutputStream(new BufferedOutputStream(s.getOutputStream(), 16384));
                }
                connected = true;
                notifiedConnected = false;

                while (running && connected) {
                    in.readFully(pkt, 0, 36);
                    bb.rewind();
                    int type = bb.getInt();
                    int a = bb.getInt();
                    int b = bb.getInt();
                    int c = bb.getInt();
                    int d = bb.getInt();
                    int e = bb.getInt();
                    int f = bb.getInt();
                    int g = bb.getInt();
                    int h = bb.getInt();

                    if (type == S2C_FRAME_READY) {
                        int fmt = a;
                        int w = c;
                        int hh = d;
                        int dx = e, dy = f, dw = g, dh = h;
                        if (ensureShmMapped(w, hh)) {
                            fbW = w;
                            fbH = hh;
                            if (!notifiedConnected) {
                                notifiedConnected = true;
                                // Mutter has no usable virtual coordinates before the
                                // first frame. Prime the pointer after its creation.
                                sendPointer(w / 2, hh / 2, 0);
                                listener.onShmFrameDirty(shmMap, SHM_HEADER_SIZE, w, hh, fmt, 0, 0, w, hh);
                                listener.onConnected(w, hh);
                                continue;
                            }
                            listener.onShmFrameDirty(shmMap, SHM_HEADER_SIZE, w, hh, fmt, dx, dy, dw, dh);
                        }
                    } else if (type == S2C_CURSOR_UPDATE) {
                        boolean visible = (b != 0);
                        int hotX = e, hotY = f, cw = g, ch = h;
                        if (ensureShmMapped(Math.max(1, fbW), Math.max(1, fbH))) {
                            int curFmt = shmMap.getInt(24 * 4);
                            listener.onCursorUpdated(visible, hotX, hotY, cw, ch, curFmt, shmMap, CURSOR_DATA_OFF);
                        }
                    }
                }
                reason = "closed";
            } catch (Throwable t) {
                reason = t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName();
                if (running) Log.d(TAG, "Bridge loop: " + reason);
            } finally {
                boolean was = connected;
                connected = false;
                closeSocketQuietly();
                if (was && running) {
                    listener.onDisconnected(reason);
                }
            }
            if (running) {
                try { Thread.sleep(250); } catch (InterruptedException ignored) { break; }
            }
        }
    }

    private boolean ensureShmMapped(int w, int h) {
        long needed = SHM_HEADER_SIZE + (long) w * h * 4L;
        if (shmMap != null && shmMapSize >= needed) return true;
        closeShmQuietly();
        if (!shmFile.isFile()) return false;
        long len = shmFile.length();
        if (len < SHM_HEADER_SIZE) return false;
        try {
            shmRaf = new RandomAccessFile(shmFile, "r");
            shmMap = shmRaf.getChannel().map(FileChannel.MapMode.READ_ONLY, 0, len);
            shmMap.order(ByteOrder.LITTLE_ENDIAN);
            shmMapSize = len;
            return shmMapSize >= needed;
        } catch (IOException e) {
            Log.w(TAG, "mmap failed: " + e.getMessage());
            closeShmQuietly();
            return false;
        }
    }

    private void closeShmQuietly() {
        shmMap = null;
        shmMapSize = 0;
        if (shmRaf != null) {
            try { shmRaf.close(); } catch (IOException ignored) {}
            shmRaf = null;
        }
    }

    private void closeSocketQuietly() {
        synchronized (outLock) {
            if (socket != null) {
                try { socket.close(); } catch (IOException ignored) {}
                socket = null;
            }
            out = null;
        }
    }
}
