// SPDX-License-Identifier: GPL-3.0-or-later

package dev.udroid.panel;

import android.graphics.Bitmap;
import android.graphics.Rect;
import android.util.Log;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

/**
 * Low-latency local RFB 3.8 client tailored for loopback Xtigervnc inside Ubuntu.
 * Supports Raw, CopyRect, Zlib, ExtendedDesktopSize (dynamic XRandR resize),
 * RichCursor, PointerPos, and bidirectional Clipboard (CutText).
 */
final class RfbClient {
    private static final String TAG = "uDroidRFB";

    private static final int ENC_RAW = 0;
    private static final int ENC_COPYRECT = 1;
    private static final int ENC_ZLIB = 6;
    private static final int ENC_RICH_CURSOR = -239;
    private static final int ENC_POINTER_POS = -232;
    private static final int ENC_LAST_RECT = -224;
    private static final int ENC_DESKTOP_SIZE = -223;
    private static final int ENC_EXT_DESKTOP_SIZE = -308;

    interface Listener {
        void onConnected(int width, int height, String name);
        void onFrameUpdated(int[] pixels, int fbWidth, int fbHeight, Rect dirty);
        void onDesktopResized(int width, int height);
        void onCursorUpdated(Bitmap cursor, int hotX, int hotY);
        void onCursorMoved(int x, int y);
        void onClipboardText(String text);
        void onDisconnected(String reason);
    }

    private final String host;
    private final int port;
    private final Listener listener;

    private volatile boolean running;
    private volatile boolean connected;
    private Socket socket;
    private DataInputStream in;
    private DataOutputStream out;
    private final Object outLock = new Object();
    private Thread ioThread;
    private Thread writerThread;
    private final LinkedBlockingQueue<Runnable> writeQueue = new LinkedBlockingQueue<>(512);

    private int fbWidth;
    private int fbHeight;
    private int[] pixels = new int[0];
    private byte[] rawBuf = new byte[0];
    private byte[] zlibInBuf = new byte[0];
    private byte[] zlibOutBuf = new byte[0];
    private Inflater zlibInflater;

    private volatile boolean supportsExtDesktopSize;
    private volatile int primaryScreenId = 1;
    private volatile int primaryScreenFlags = 0;
    private volatile int pendingResizeW;
    private volatile int pendingResizeH;

    RfbClient(String host, int port, Listener listener) {
        this.host = host;
        this.port = port;
        this.listener = listener;
    }

    synchronized void start() {
        if (running) return;
        running = true;
        writeQueue.clear();
        writerThread = new Thread(this::writerLoop, "udroid-rfb-tx");
        writerThread.start();
        ioThread = new Thread(this::runLoop, "udroid-rfb-rx");
        ioThread.start();
    }

    synchronized void stop() {
        running = false;
        connected = false;
        closeSocketQuietly();
        writeQueue.clear();
        if (writerThread != null) {
            writerThread.interrupt();
            writerThread = null;
        }
        if (ioThread != null) {
            ioThread.interrupt();
            ioThread = null;
        }
    }

    private void enqueueWrite(Runnable r) {
        if (!running) return;
        if (!writeQueue.offer(r)) {
            writeQueue.poll();
            writeQueue.offer(r);
        }
    }

    private void writerLoop() {
        while (running) {
            try {
                Runnable task = writeQueue.take();
                task.run();
            } catch (InterruptedException e) {
                if (!running) break;
            } catch (Throwable ignored) {
            }
        }
    }

    boolean isConnected() {
        return connected;
    }

    int getWidth() {
        return fbWidth;
    }

    int getHeight() {
        return fbHeight;
    }

    void requestResize(int width, int height) {
        int w = Math.max(320, Math.min(4096, width & ~1));
        int h = Math.max(240, Math.min(4096, height & ~1));
        pendingResizeW = w;
        pendingResizeH = h;
        if (!connected || !supportsExtDesktopSize) return;
        if (w == fbWidth && h == fbHeight) return;
        enqueueWrite(() -> sendSetDesktopSize(w, h));
    }

    private final Object ptrCoalesceLock = new Object();
    private boolean moveQueued;
    private int latestMoveX, latestMoveY;
    private int lastPointerMask = -1;

    void sendPointer(int x, int y, int buttonMask) {
        if (!connected) return;
        final int cx = Math.max(0, Math.min(Math.max(0, fbWidth - 1), x));
        final int cy = Math.max(0, Math.min(Math.max(0, fbHeight - 1), y));
        final int mask = buttonMask & 0xFF;
        final boolean isWheel = (mask & 0xF8) != 0;

        synchronized (ptrCoalesceLock) {
            if (!isWheel && mask == lastPointerMask) {
                // Pure pointer motion with unchanged button state: coalesce rapid moves
                latestMoveX = cx;
                latestMoveY = cy;
                if (moveQueued) return;
                moveQueued = true;
                final int capturedMask = mask;
                enqueueWrite(() -> {
                    int mx, my;
                    synchronized (ptrCoalesceLock) {
                        moveQueued = false;
                        mx = latestMoveX;
                        my = latestMoveY;
                    }
                    writePointerPacket(mx, my, capturedMask);
                });
                return;
            }
            // Button press/release or scroll wheel: NEVER coalesce or overwrite — preserve exact order & mask
            lastPointerMask = mask;
            moveQueued = false;
        }
        enqueueWrite(() -> writePointerPacket(cx, cy, mask));
    }

    private void writePointerPacket(int cx, int cy, int mask) {
        synchronized (outLock) {
            if (!connected || out == null) return;
            try {
                out.writeByte(5);
                out.writeByte(mask);
                out.writeShort(cx);
                out.writeShort(cy);
                out.flush();
            } catch (IOException e) {
                closeSocketQuietly();
            }
        }
    }

    void sendKey(int keySym, boolean down) {
        if (!connected || keySym == 0) return;
        enqueueWrite(() -> {
            synchronized (outLock) {
                if (!connected || out == null) return;
                try {
                    out.writeByte(4);
                    out.writeByte(down ? 1 : 0);
                    out.writeShort(0);
                    out.writeInt(keySym);
                    out.flush();
                } catch (IOException e) {
                    closeSocketQuietly();
                }
            }
        });
    }

    void sendClipboard(String text) {
        if (!connected || text == null) return;
        final byte[] bytes = text.getBytes(StandardCharsets.ISO_8859_1);
        enqueueWrite(() -> {
            synchronized (outLock) {
                if (!connected || out == null) return;
                try {
                    out.writeByte(6);
                    out.writeByte(0);
                    out.writeShort(0);
                    out.writeInt(bytes.length);
                    out.write(bytes);
                    out.flush();
                } catch (IOException e) {
                    closeSocketQuietly();
                }
            }
        });
    }

    private void sendSetDesktopSize(int w, int h) {
        synchronized (outLock) {
            if (!connected || out == null || !supportsExtDesktopSize) return;
            try {
                // RFB message 251: SetDesktopSize
                out.writeByte(251);
                out.writeByte(0); // padding
                out.writeShort(w);
                out.writeShort(h);
                out.writeByte(1); // number-of-screens
                out.writeByte(0); // padding
                out.writeInt(primaryScreenId);
                out.writeShort(0); // x-position
                out.writeShort(0); // y-position
                out.writeShort(w);
                out.writeShort(h);
                out.writeInt(primaryScreenFlags);
                out.flush();
            } catch (IOException e) {
                closeSocketQuietly();
            }
        }
    }

    private void sendUpdateRequest(boolean incremental) throws IOException {
        synchronized (outLock) {
            if (out == null) return;
            out.writeByte(3);
            out.writeByte(incremental ? 1 : 0);
            out.writeShort(0);
            out.writeShort(0);
            out.writeShort(fbWidth);
            out.writeShort(fbHeight);
            out.flush();
        }
    }

    private void runLoop() {
        while (running) {
            String disconnectReason = null;
            try {
                connectAndServe();
                disconnectReason = "connection closed";
            } catch (Throwable e) {
                disconnectReason = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                if (running) {
                    Log.d(TAG, "RFB loop error: " + disconnectReason);
                }
            } finally {
                boolean wasConnected = connected;
                connected = false;
                closeSocketQuietly();
                if (zlibInflater != null) {
                    zlibInflater.end();
                    zlibInflater = null;
                }
                if (wasConnected && running) {
                    listener.onDisconnected(disconnectReason);
                }
            }
            if (running) {
                try { Thread.sleep(600); } catch (InterruptedException ignored) { break; }
            }
        }
    }

    private void connectAndServe() throws IOException {
        Socket s = new Socket();
        s.connect(new InetSocketAddress(host, port), 2000);
        s.setTcpNoDelay(true);
        try {
            s.setReceiveBufferSize(4 * 1024 * 1024);
            s.setSendBufferSize(256 * 1024);
        } catch (IOException ignored) {
        }
        synchronized (outLock) {
            this.socket = s;
            this.in = new DataInputStream(new BufferedInputStream(s.getInputStream(), 256 * 1024));
            this.out = new DataOutputStream(new BufferedOutputStream(s.getOutputStream(), 65536));
        }

        // 1. ProtocolVersion handshake
        byte[] ver = new byte[12];
        in.readFully(ver);
        String srvVer = new String(ver, StandardCharsets.US_ASCII);
        if (!srvVer.startsWith("RFB ")) {
            throw new IOException("Invalid RFB header: " + srvVer);
        }
        synchronized (outLock) {
            out.write("RFB 003.008\n".getBytes(StandardCharsets.US_ASCII));
            out.flush();
        }

        // 2. Security handshake (SecurityType None = 1)
        int numTypes = in.readUnsignedByte();
        if (numTypes == 0) {
            int reasonLen = in.readInt();
            byte[] r = new byte[Math.min(reasonLen, 1024)];
            in.readFully(r);
            throw new IOException("RFB security refused: " + new String(r, StandardCharsets.UTF_8));
        }
        boolean hasNone = false;
        for (int i = 0; i < numTypes; i++) {
            if (in.readUnsignedByte() == 1) hasNone = true;
        }
        if (!hasNone) {
            throw new IOException("Server does not accept None security");
        }
        synchronized (outLock) {
            out.writeByte(1);
            out.flush();
        }
        int secResult = in.readInt();
        if (secResult != 0) {
            throw new IOException("RFB security result failed: " + secResult);
        }

        // 3. ClientInit (shared = 1)
        synchronized (outLock) {
            out.writeByte(1);
            out.flush();
        }

        // 4. ServerInit
        int w = in.readUnsignedShort();
        int h = in.readUnsignedShort();
        byte[] srvPf = new byte[16];
        in.readFully(srvPf);
        int nameLen = in.readInt();
        byte[] nameBytes = new byte[Math.max(0, Math.min(nameLen, 4096))];
        in.readFully(nameBytes);
        if (nameLen > nameBytes.length) {
            skipFully(nameLen - nameBytes.length);
        }
        String desktopName = new String(nameBytes, StandardCharsets.UTF_8);

        resizeFramebuffer(w, h);
        zlibInflater = new Inflater();

        // 5. SetPixelFormat: 32bpp little-endian BGRX -> directly matches ARGB_8888 (OR 0xFF000000)
        synchronized (outLock) {
            out.writeByte(0); // SetPixelFormat
            out.writeByte(0);
            out.writeShort(0);
            out.writeByte(32); // bits-per-pixel
            out.writeByte(24); // depth
            out.writeByte(0);  // big-endian-flag = false
            out.writeByte(1);  // true-colour-flag = true
            out.writeShort(255); // red-max
            out.writeShort(255); // green-max
            out.writeShort(255); // blue-max
            out.writeByte(16); // red-shift
            out.writeByte(8);  // green-shift
            out.writeByte(0);  // blue-shift
            out.writeByte(0);  // padding
            out.writeShort(0);
            // 6. SetEncodings: CopyRect + Raw (zero-CPU loopback!) + Zlib + Resize + Cursor
            int[] encs = new int[] {
                    ENC_COPYRECT,
                    ENC_RAW,
                    ENC_ZLIB,
                    ENC_EXT_DESKTOP_SIZE,
                    ENC_DESKTOP_SIZE,
                    ENC_RICH_CURSOR,
                    ENC_POINTER_POS,
                    ENC_LAST_RECT
            };
            out.writeByte(2); // SetEncodings
            out.writeByte(0);
            out.writeShort(encs.length);
            for (int enc : encs) out.writeInt(enc);
            out.flush();
        }

        connected = true;
        listener.onConnected(fbWidth, fbHeight, desktopName);
        sendUpdateRequest(false);

        // 7. Server-to-client message loop
        while (running && connected) {
            int msgType = in.readUnsignedByte();
            switch (msgType) {
                case 0: // FramebufferUpdate
                    handleFramebufferUpdate();
                    break;
                case 1: // SetColorMapEntries
                    in.readUnsignedByte();
                    in.readUnsignedShort();
                    int nColors = in.readUnsignedShort();
                    skipFully(nColors * 6L);
                    break;
                case 2: // Bell
                    break;
                case 3: // ServerCutText
                    in.readUnsignedByte();
                    in.readUnsignedShort();
                    int len = in.readInt();
                    if (len > 0 && len <= 1024 * 1024) {
                        byte[] clip = new byte[len];
                        in.readFully(clip);
                        listener.onClipboardText(new String(clip, StandardCharsets.ISO_8859_1));
                    } else if (len > 0) {
                        skipFully(len);
                    }
                    break;
                default:
                    throw new IOException("Unsupported RFB message type: " + msgType);
            }
        }
    }

    private void handleFramebufferUpdate() throws IOException {
        in.readUnsignedByte(); // padding
        int numRects = in.readUnsignedShort();
        Rect dirty = new Rect(Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MIN_VALUE, Integer.MIN_VALUE);
        boolean anyPixels = false;
        boolean resized = false;

        for (int i = 0; i < numRects; i++) {
            int x = in.readUnsignedShort();
            int y = in.readUnsignedShort();
            int w = in.readUnsignedShort();
            int h = in.readUnsignedShort();
            int enc = in.readInt();

            if (enc == ENC_LAST_RECT) {
                break;
            } else if (enc == ENC_RAW) {
                readRawRect(x, y, w, h);
                unionDirty(dirty, x, y, w, h);
                anyPixels = true;
            } else if (enc == ENC_COPYRECT) {
                int srcX = in.readUnsignedShort();
                int srcY = in.readUnsignedShort();
                copyRect(srcX, srcY, x, y, w, h);
                unionDirty(dirty, x, y, w, h);
                anyPixels = true;
            } else if (enc == ENC_ZLIB) {
                readZlibRect(x, y, w, h);
                unionDirty(dirty, x, y, w, h);
                anyPixels = true;
            } else if (enc == ENC_DESKTOP_SIZE) {
                resizeFramebuffer(w, h);
                resized = true;
                listener.onDesktopResized(w, h);
            } else if (enc == ENC_EXT_DESKTOP_SIZE) {
                int numScreens = in.readUnsignedByte();
                in.readUnsignedByte();
                in.readUnsignedShort();
                for (int s = 0; s < numScreens; s++) {
                    int sid = in.readInt();
                    in.readUnsignedShort(); // sx
                    in.readUnsignedShort(); // sy
                    in.readUnsignedShort(); // sw
                    in.readUnsignedShort(); // sh
                    int sflags = in.readInt();
                    if (s == 0) {
                        primaryScreenId = sid;
                        primaryScreenFlags = sflags;
                    }
                }
                boolean firstExt = !supportsExtDesktopSize;
                supportsExtDesktopSize = true;
                if (w > 0 && h > 0 && (w != fbWidth || h != fbHeight)) {
                    resizeFramebuffer(w, h);
                    resized = true;
                    listener.onDesktopResized(w, h);
                }
                if (firstExt && pendingResizeW > 0 && pendingResizeH > 0
                        && (pendingResizeW != fbWidth || pendingResizeH != fbHeight)) {
                    sendSetDesktopSize(pendingResizeW, pendingResizeH);
                }
            } else if (enc == ENC_RICH_CURSOR) {
                readRichCursor(x, y, w, h);
            } else if (enc == ENC_POINTER_POS) {
                listener.onCursorMoved(x, y);
            } else {
                throw new IOException("Unsupported RFB encoding: " + enc);
            }
        }

        if (anyPixels && !resized && dirty.left < dirty.right && dirty.top < dirty.bottom) {
            listener.onFrameUpdated(pixels, fbWidth, fbHeight, dirty);
        }

        // Request next update immediately (non-incremental after resize, incremental otherwise)
        sendUpdateRequest(!resized);
    }

    private void resizeFramebuffer(int w, int h) {
        if (w <= 0 || h <= 0) return;
        fbWidth = w;
        fbHeight = h;
        pixels = new int[w * h];
        for (int i = 0; i < pixels.length; i++) pixels[i] = 0xFF000000;
    }

    private void readRawRect(int rx, int ry, int rw, int rh) throws IOException {
        int byteCount = rw * rh * 4;
        if (rawBuf.length < byteCount) {
            rawBuf = new byte[Math.max(byteCount, 1024 * 1024)];
        }
        in.readFully(rawBuf, 0, byteCount);
        blitBytesToFb(rawBuf, 0, rx, ry, rw, rh);
    }

    private void readZlibRect(int rx, int ry, int rw, int rh) throws IOException {
        int compLen = in.readInt();
        if (zlibInBuf.length < compLen) {
            zlibInBuf = new byte[Math.max(compLen, 256 * 1024)];
        }
        in.readFully(zlibInBuf, 0, compLen);
        int expected = rw * rh * 4;
        if (zlibOutBuf.length < expected) {
            zlibOutBuf = new byte[Math.max(expected, 1024 * 1024)];
        }
        zlibInflater.setInput(zlibInBuf, 0, compLen);
        int filled = 0;
        try {
            while (filled < expected) {
                int n = zlibInflater.inflate(zlibOutBuf, filled, expected - filled);
                if (n <= 0) {
                    if (zlibInflater.needsInput() || zlibInflater.finished()) break;
                }
                filled += n;
            }
        } catch (DataFormatException e) {
            throw new IOException("Zlib inflate failed", e);
        }
        blitBytesToFb(zlibOutBuf, 0, rx, ry, rw, rh);
    }

    private void blitBytesToFb(byte[] src, int offset, int rx, int ry, int rw, int rh) {
        int fw = fbWidth;
        int fh = fbHeight;
        int[] dst = pixels;
        if (rx == 0 && rw == fw && ry >= 0 && ry + rh <= fh) {
            // Fast full-width bulk little-endian IntBuffer copy (common on fullscreen updates)
            int count = rw * rh;
            int dstOff = ry * fw;
            ByteBuffer.wrap(src, offset, count * 4)
                    .order(ByteOrder.LITTLE_ENDIAN)
                    .asIntBuffer()
                    .get(dst, dstOff, count);
            for (int i = dstOff, end = dstOff + count; i < end; i++) {
                dst[i] |= 0xFF000000;
            }
            return;
        }
        int idx = offset;
        for (int row = 0; row < rh; row++) {
            int dy = ry + row;
            if (dy < 0 || dy >= fh) {
                idx += rw * 4;
                continue;
            }
            int rowBase = dy * fw + rx;
            int colStart = rx < 0 ? -rx : 0;
            int colEnd = (rx + rw > fw) ? (fw - rx) : rw;
            int p = idx + colStart * 4;
            for (int col = colStart; col < colEnd; col++) {
                dst[rowBase + col] = 0xFF000000
                        | ((src[p + 2] & 0xFF) << 16)
                        | ((src[p + 1] & 0xFF) << 8)
                        | (src[p] & 0xFF);
                p += 4;
            }
            idx += rw * 4;
        }
    }

    private void copyRect(int srcX, int srcY, int dstX, int dstY, int w, int h) {
        int fw = fbWidth;
        int fh = fbHeight;
        int[] buf = pixels;
        if (w <= 0 || h <= 0) return;
        if (dstY < srcY || (dstY == srcY && dstX < srcX)) {
            for (int row = 0; row < h; row++) {
                int sy = srcY + row, dy = dstY + row;
                if (sy < 0 || sy >= fh || dy < 0 || dy >= fh) continue;
                int cw = Math.min(w, Math.min(fw - srcX, fw - dstX));
                if (cw > 0 && srcX >= 0 && dstX >= 0) {
                    System.arraycopy(buf, sy * fw + srcX, buf, dy * fw + dstX, cw);
                }
            }
        } else {
            for (int row = h - 1; row >= 0; row--) {
                int sy = srcY + row, dy = dstY + row;
                if (sy < 0 || sy >= fh || dy < 0 || dy >= fh) continue;
                int cw = Math.min(w, Math.min(fw - srcX, fw - dstX));
                if (cw > 0 && srcX >= 0 && dstX >= 0) {
                    System.arraycopy(buf, sy * fw + srcX, buf, dy * fw + dstX, cw);
                }
            }
        }
    }

    private void readRichCursor(int hotX, int hotY, int w, int h) throws IOException {
        if (w == 0 || h == 0) {
            listener.onCursorUpdated(null, 0, 0);
            return;
        }
        int pixBytes = w * h * 4;
        int maskStride = (w + 7) / 8;
        int maskBytes = maskStride * h;
        byte[] cPix = new byte[pixBytes];
        byte[] cMask = new byte[maskBytes];
        in.readFully(cPix);
        in.readFully(cMask);

        int[] argb = new int[w * h];
        for (int row = 0; row < h; row++) {
            for (int col = 0; col < w; col++) {
                int bit = (cMask[row * maskStride + (col >> 3)] >> (7 - (col & 7))) & 1;
                if (bit == 0) {
                    argb[row * w + col] = 0x00000000;
                } else {
                    int p = (row * w + col) * 4;
                    int b = cPix[p] & 0xFF;
                    int g = cPix[p + 1] & 0xFF;
                    int r = cPix[p + 2] & 0xFF;
                    argb[row * w + col] = 0xFF000000 | (r << 16) | (g << 8) | b;
                }
            }
        }
        Bitmap bmp = Bitmap.createBitmap(argb, w, h, Bitmap.Config.ARGB_8888);
        listener.onCursorUpdated(bmp, hotX, hotY);
    }

    private static void unionDirty(Rect d, int x, int y, int w, int h) {
        if (x < d.left) d.left = x;
        if (y < d.top) d.top = y;
        if (x + w > d.right) d.right = x + w;
        if (y + h > d.bottom) d.bottom = y + h;
    }

    private void skipFully(long n) throws IOException {
        long rem = n;
        while (rem > 0) {
            long skipped = in.skip(rem);
            if (skipped <= 0) {
                if (in.read() < 0) throw new EOFException();
                rem--;
            } else {
                rem -= skipped;
            }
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
