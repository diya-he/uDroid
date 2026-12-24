// SPDX-License-Identifier: GPL-3.0-or-later

package dev.udroid.panel;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.lang.ref.WeakReference;

/**
 * Full-screen Linux desktop panel modeled on iDroid's MainActivity.
 */
public final class MainActivity extends Activity {
    static final String EXTRA_DISTRO_ID = "distro_id";
    private static WeakReference<MainActivity> visibleRef;

    private final Handler main = new Handler(Looper.getMainLooper());
    private ImmersiveMode immersive;
    private DesktopView desktopView;
    private DesktopControls controls;
    private PerformanceHud performance;
    private static final String SHOW_METRICS = "show_performance";
    private LinearLayout bootOverlay;
    private TextView bootTitle;
    private TextView bootLogLine;

    private DirectBridgeClient bridge;
    private RfbClient rfb;
    private AudioBridge audio;
    private SharedPreferences prefs;

    private DistroCatalog.Distro distro;
    private float displayScale;
    private volatile boolean firstFrameShown;
    private boolean resumed;
    private int lastViewW, lastViewH;

    static void disconnectIfVisible() {
        MainActivity a = visibleRef == null ? null : visibleRef.get();
        if (a != null && !a.isDestroyed()) {
            a.disconnectClients();
            if (a.bootOverlay != null) {
                a.bootOverlay.animate().cancel();
                a.bootOverlay.setAlpha(1f);
                a.bootTitle.setText("正在结束 Ubuntu…");
                a.bootOverlay.setVisibility(View.VISIBLE);
            }
        }
    }

    static void finishIfVisible() {
        MainActivity a = visibleRef == null ? null : visibleRef.get();
        if (a != null) {
            a.runOnUiThread(() -> {
                if (!a.isFinishing() && !a.isDestroyed()) a.finish();
            });
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        visibleRef = new WeakReference<>(this);
        prefs = getSharedPreferences(UbuntuRuntime.PREFS, MODE_PRIVATE);
        float defaultScale = getResources().getConfiguration().smallestScreenWidthDp >= 600
                ? 1.75f : 2.0f;
        displayScale = prefs.getFloat(UbuntuRuntime.PREF_SCALE, defaultScale);
        distro = DistroCatalog.UBUNTU;

        if (!UbuntuRuntime.isInstalled(this, distro.id)) {
            startActivity(new Intent(this, HomeActivity.class));
            finish();
            return;
        }

        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        desktopView = new DesktopView(this);
        desktopView.setTrackpadMode(prefs.getBoolean(UbuntuRuntime.PREF_TRACKPAD, false));
        desktopView.setInputTarget(new DesktopView.InputTarget() {
            @Override
            public void onPointer(int x, int y, int buttonMask) {
                DirectBridgeClient b = bridge;
                if (b != null) {
                    b.sendPointer(x, y, buttonMask);
                    return;
                }
                RfbClient c = rfb;
                if (c != null) c.sendPointer(x, y, buttonMask);
            }

            @Override
            public boolean onScroll(float dx, float dy, boolean finish) {
                DirectBridgeClient b = bridge;
                if (b == null || !b.isConnected()) return false;
                b.sendScroll(dx, dy, finish);
                return true;
            }

            @Override
            public void onSurfaceSizeChanged(int viewW, int viewH) {
                lastViewW = viewW;
                lastViewH = viewH;
                applyDynamicResolution(viewW, viewH);
            }
        });
        root.addView(desktopView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        performance = new PerformanceHud(this);
        desktopView.setDesktopDrawListener(performance::frame);
        root.addView(performance);

        controls = new DesktopControls(this, new DesktopControls.Host() {
            @Override
            public boolean onKeyCode(int code, boolean down, boolean canceled) {
                DirectBridgeClient b = bridge;
                if (b == null) return false;
                b.sendKeyCode(code, down, canceled);
                return true;
            }

            @Override
            public void onKeySym(int keySym, boolean down) {
                DirectBridgeClient b = bridge;
                if (b != null) {
                    b.sendKey(keySym, down);
                    return;
                }
                RfbClient c = rfb;
                if (c != null) c.sendKey(keySym, down);
            }

            @Override
            public void onCommitText(String text) {
                sendCommittedText(text);
            }

            @Override
            public void onToggleTrackpad() {
                boolean next = !desktopView.isTrackpadMode();
                desktopView.setTrackpadMode(next);
                prefs.edit().putBoolean(UbuntuRuntime.PREF_TRACKPAD, next).apply();
                Toast.makeText(MainActivity.this, next ? "已切换：笔记本触控板模式" : "已切换：直触鼠标模式",
                        Toast.LENGTH_SHORT).show();
            }

            @Override
            public boolean isTrackpadMode() {
                return desktopView.isTrackpadMode();
            }

            @Override
            public void onPasteClipboard() {
                pasteAndroidClipboardToGuest();
            }

            @Override
            public void onPickResolution() {
                showResolutionDialog();
            }

            @Override
            public void onTogglePerformance() {
                boolean enabled = !prefs.getBoolean(SHOW_METRICS, false);
                prefs.edit().putBoolean(SHOW_METRICS, enabled).apply();
                performance.active(enabled);
            }

            @Override
            public void onToggleAudio() {
                if (audio != null) audio.setMuted(!audio.isMuted());
            }

            @Override
            public boolean isAudioMuted() {
                return audio != null && audio.isMuted();
            }

            @Override
            public void onOpenTerminal() {
                UbuntuRuntime.openTerminalAsync(MainActivity.this, distro.id);
            }

            @Override
            public void onEndSession() {
                DesktopSession.confirm(MainActivity.this);
            }

            @Override
            public void onOpenMenu() {
                showMenuDialog();
            }
        });
        root.addView(controls, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        bootOverlay = new LinearLayout(this);
        bootOverlay.setOrientation(LinearLayout.VERTICAL);
        bootOverlay.setGravity(Gravity.CENTER);
        bootOverlay.setBackgroundColor(0xFF141218);
        bootOverlay.setPadding(dp(32), dp(32), dp(32), dp(32));

        TextView brand = new TextView(this);
        brand.setText(distro.name);
        brand.setTextColor(distro.brandColor);
        brand.setTextSize(TypedValue.COMPLEX_UNIT_SP, 32);
        brand.setTypeface(Typeface.DEFAULT_BOLD);
        brand.setGravity(Gravity.CENTER);
        bootOverlay.addView(brand);

        bootTitle = new TextView(this);
        bootTitle.setText("正在启动 " + distro.desktopLabel + "...");
        bootTitle.setTextColor(0xFFE6E0E9);
        bootTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        bootTitle.setPadding(0, dp(12), 0, dp(18));
        bootTitle.setGravity(Gravity.CENTER);
        bootOverlay.addView(bootTitle);

        ProgressBar spinner = new ProgressBar(this);
        spinner.setIndeterminate(true);
        bootOverlay.addView(spinner, new LinearLayout.LayoutParams(dp(42), dp(42)));

        bootLogLine = new TextView(this);
        bootLogLine.setTextColor(0xFF938F99);
        bootLogLine.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        bootLogLine.setTypeface(Typeface.MONOSPACE);
        bootLogLine.setPadding(0, dp(20), 0, 0);
        bootLogLine.setGravity(Gravity.CENTER);
        bootOverlay.addView(bootLogLine);

        root.addView(bootOverlay, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        setContentView(root);
        immersive = ImmersiveMode.attach(this, root, false);

        bootDesktop();
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        if (performance != null) performance.active(prefs.getBoolean(SHOW_METRICS, false));
        if (desktopView != null) desktopView.onResume();
        if (immersive != null) immersive.apply();
    }

    @Override
    protected void onPause() {
        resumed = false;
        if (controls != null) controls.releasePressedKeys();
        if (performance != null) performance.active(false);
        if (desktopView != null) desktopView.onPause();
        if (immersive != null) immersive.cancel();
        super.onPause();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (!hasFocus && controls != null) controls.releasePressedKeys();
        if (hasFocus && immersive != null) immersive.apply();
    }

    @Override
    protected void onDestroy() {
        disconnectClients();
        if (visibleRef != null && visibleRef.get() == this) visibleRef.clear();
        super.onDestroy();
    }

    private void disconnectClients() {
        if (controls != null) controls.releasePressedKeys();
        UbuntuRuntime.setLogSink(null);
        if (performance != null) performance.active(false);
        if (bridge != null) { bridge.stop(); bridge = null; }
        if (rfb != null) { rfb.stop(); rfb = null; }
        if (audio != null) { audio.stop(); audio = null; }
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        // Prevent physical mouse right-click from triggering Android Back navigation
        if (event.getKeyCode() == KeyEvent.KEYCODE_BACK
                && event.isFromSource(android.view.InputDevice.SOURCE_MOUSE)) {
            return true;
        }
        if (controls != null && controls.handlePhysicalKey(event)) return true;
        return super.dispatchKeyEvent(event);
    }

    private void bootDesktop() {
        firstFrameShown = false;
        bootOverlay.setVisibility(View.VISIBLE);
        bootOverlay.setAlpha(1f);

        UbuntuRuntime.setLogSink(line -> main.post(() -> {
            if (bootLogLine != null) bootLogLine.setText(line);
        }));


        DisplayMetrics dm = getResources().getDisplayMetrics();
        int initW = Math.max(800, Math.round(dm.widthPixels / displayScale) & ~1);
        int initH = Math.max(600, Math.round(dm.heightPixels / displayScale) & ~1);
        int dpi = displayScale >= 1.8f ? 112 : (displayScale >= 1.3f ? 132 : 168);

        DesktopSession.open(this, initW, initH, dpi, started -> {
            if (isFinishing() || isDestroyed()) return;
            if (!started) {
                bootTitle.setText("启动失败，请返回主页后重试");
                return;
            }
            performance.active(resumed && prefs.getBoolean(SHOW_METRICS, false));
            bootTitle.setText("正在连接 Ubuntu 图形桌面…");
            startClients();
        });
    }

    private void startClients() {
        if (bridge != null) { bridge.stop(); bridge = null; }
        if (rfb != null) { rfb.stop(); rfb = null; }

        if (UbuntuRuntime.isDirectBridgeActive()) {
            bridge = new DirectBridgeClient("127.0.0.1", UbuntuRuntime.BRIDGE_PORT,
                    UbuntuRuntime.shmFile(this, distro.id), new DirectBridgeClient.Listener() {
                @Override
                public void onConnected(int width, int height) {
                    main.post(() -> {
                        bootTitle.setText("直连零拷贝桌面 (" + width + "×" + height + ")");
                        desktopView.moveCursorFromServer(width / 2, height / 2);
                        if (lastViewW > 0 && lastViewH > 0) applyDynamicResolution(lastViewW, lastViewH);
                    });
                }

                @Override
                public void onShmFrameDirty(java.nio.ByteBuffer shmBuf, int fbOffset, int fbW, int fbH,
                                            int format, int dx, int dy, int dw, int dh) {
                    desktopView.updateShmFrame(shmBuf, fbOffset, fbW, fbH, format, dx, dy, dw, dh);
                    if (!firstFrameShown) {
                        firstFrameShown = true;
                        main.post(() -> bootOverlay.animate()
                                .alpha(0f).setDuration(220)
                                .withEndAction(() -> bootOverlay.setVisibility(View.GONE))
                                .start());
                    }
                }

                @Override
                public void onCursorUpdated(boolean visible, int hotX, int hotY, int cw, int ch,
                                            int format, java.nio.ByteBuffer shmBuf, int cursorOffset) {
                    desktopView.updateShmCursor(visible, hotX, hotY, cw, ch, format, shmBuf, cursorOffset);
                }

                @Override
                public void onDisconnected(String reason) {
                    main.post(() -> {
                        controls.releasePressedKeys();
                        bootTitle.setText("正在重新连接桌面 (" + reason + ")...");
                        if (!UbuntuRuntime.isDesktopRunning()) {
                            firstFrameShown = false;
                            bootOverlay.setVisibility(View.VISIBLE);
                            bootOverlay.setAlpha(1f);
                        }
                    });
                }
            });
            bridge.start();
        } else {
            rfb = new RfbClient("127.0.0.1", UbuntuRuntime.VNC_PORT, new RfbClient.Listener() {
                @Override
                public void onConnected(int width, int height, String name) {
                    main.post(() -> {
                        bootTitle.setText("已连接 " + name + " (" + width + "×" + height + ")");
                        if (lastViewW > 0 && lastViewH > 0) applyDynamicResolution(lastViewW, lastViewH);
                    });
                }

                @Override
                public void onFrameUpdated(int[] pixels, int fbWidth, int fbHeight, Rect dirty) {
                    desktopView.updateFrame(pixels, fbWidth, fbHeight, dirty);
                    if (!firstFrameShown) {
                        firstFrameShown = true;
                        main.post(() -> bootOverlay.animate()
                                .alpha(0f).setDuration(260)
                                .withEndAction(() -> bootOverlay.setVisibility(View.GONE))
                                .start());
                    }
                }

                @Override
                public void onDesktopResized(int width, int height) {
                    desktopView.onDesktopResized(width, height);
                }

                @Override
                public void onCursorUpdated(Bitmap cursor, int hotX, int hotY) {
                    desktopView.updateCursor(cursor, hotX, hotY);
                }

                @Override
                public void onCursorMoved(int x, int y) {
                    desktopView.moveCursorFromServer(x, y);
                }

                @Override
                public void onClipboardText(String text) {
                    main.post(() -> {
                        ClipboardManager cm = getSystemService(ClipboardManager.class);
                        if (cm != null && text != null && !text.isEmpty()) {
                            cm.setPrimaryClip(ClipData.newPlainText(distro.name, text));
                        }
                    });
                }

                @Override
                public void onDisconnected(String reason) {
                    main.post(() -> {
                        controls.releasePressedKeys();
                        bootTitle.setText("正在重新连接桌面 (" + reason + ")...");
                        if (!UbuntuRuntime.isDesktopRunning()) {
                            firstFrameShown = false;
                            bootOverlay.setVisibility(View.VISIBLE);
                            bootOverlay.setAlpha(1f);
                        }
                    });
                }
            });
            rfb.start();
        }

        if (audio != null) audio.stop();
        audio = new AudioBridge(UbuntuRuntime.AUDIO_PORT);
        audio.start();
    }

    private void applyDynamicResolution(int viewW, int viewH) {
        if (viewW <= 0 || viewH <= 0) return;
        int targetW = Math.max(640, Math.round(viewW / displayScale) & ~1);
        int targetH = Math.max(480, Math.round(viewH / displayScale) & ~1);
        DirectBridgeClient b = bridge;
        if (b != null) {
            b.requestResize(targetW, targetH);
            return;
        }
        RfbClient c = rfb;
        if (c != null) c.requestResize(targetW, targetH);
    }

    private void sendKeyPair(int keySym) {
        DirectBridgeClient b = bridge;
        if (b != null) {
            b.sendKey(keySym, true);
            b.sendKey(keySym, false);
            return;
        }
        RfbClient c = rfb;
        if (c != null) {
            c.sendKey(keySym, true);
            c.sendKey(keySym, false);
        }
    }

    private void sendKeyRaw(int keySym, boolean down) {
        DirectBridgeClient b = bridge;
        if (b != null) {
            b.sendKey(keySym, down);
            return;
        }
        RfbClient c = rfb;
        if (c != null) c.sendKey(keySym, down);
    }

    private void sendCommittedText(String text) {
        if (text == null || text.isEmpty()) return;
        boolean hasNonAscii = false;
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) > 0x7F) {
                hasNonAscii = true;
                break;
            }
        }
        if (!hasNonAscii) {
            for (int i = 0; i < text.length(); ) {
                int cp = text.codePointAt(i);
                i += Character.charCount(cp);
                int sym = X11KeyMap.unicodeToKeySym(cp);
                if (sym != 0) sendKeyPair(sym);
            }
            return;
        }
        // Non-ASCII (Chinese/CJK/Emoji) from Android soft IME: bridge via Wayland/X11 clipboard + Ctrl+V
        final String payload = text;
        new Thread(() -> {
            UbuntuRuntime.syncClipboardBlocking(MainActivity.this, distro.id, payload);
            try { Thread.sleep(45); } catch (InterruptedException ignored) {}
            sendKeyRaw(X11KeyMap.XK_CONTROL_L, true);
            sendKeyPair('v');
            sendKeyRaw(X11KeyMap.XK_CONTROL_L, false);
        }, "udroid-ime-paste").start();
    }

    private void pasteAndroidClipboardToGuest() {
        ClipboardManager cm = getSystemService(ClipboardManager.class);
        if (cm == null || !cm.hasPrimaryClip()) {
            Toast.makeText(this, "剪贴板为空", Toast.LENGTH_SHORT).show();
            return;
        }
        ClipData clip = cm.getPrimaryClip();
        if (clip == null || clip.getItemCount() == 0) return;
        CharSequence cs = clip.getItemAt(0).coerceToText(this);
        if (cs == null || cs.length() == 0) return;
        String txt = cs.toString();
        RfbClient c = rfb;
        if (c != null) c.sendClipboard(txt);
        UbuntuRuntime.syncClipboardToX11Async(this, distro.id, txt);
        if (txt.length() <= 120 && !txt.contains("\n") && !txt.contains("\r")) {
            sendCommittedText(txt);
            Toast.makeText(this, "已输入并同步到剪贴板", Toast.LENGTH_SHORT).show();
        } else {
            Toast.makeText(this, "已同步到剪贴板（可 Ctrl+V 或右键粘贴）", Toast.LENGTH_SHORT).show();
        }
    }

    private void showResolutionDialog() {
        final float[] scales = { 2.5f, 2f, 1.75f, 1.5f, 1.25f, 1f };
        final String[] labels = { "2.5×  低负载", "2×  舒适", "1.75×  均衡", "1.5×  高清",
                "1.25×  超清", "1×  原生像素" };
        for (int i = 0; i < scales.length; i++) {
            if (lastViewW > 0 && lastViewH > 0) {
                int w = Math.max(640, Math.min(4096, Math.round(lastViewW / scales[i]) & ~1));
                int h = Math.max(480, Math.min(4096, Math.round(lastViewH / scales[i]) & ~1));
                labels[i] += "    " + w + " × " + h;
            }
        }
        int checked = 0;
        for (int i = 0; i < scales.length; i++) {
            if (Math.abs(scales[i] - displayScale) < 0.05f) checked = i;
        }
        new AlertDialog.Builder(this)
                .setTitle("选择桌面显示缩放")
                .setSingleChoiceItems(labels, checked, (d, which) -> {
                    displayScale = scales[which];
                    prefs.edit().putFloat(UbuntuRuntime.PREF_SCALE, displayScale).apply();
                    if (lastViewW > 0 && lastViewH > 0) applyDynamicResolution(lastViewW, lastViewH);
                    d.dismiss();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void showMenuDialog() {
        boolean rewrite = prefs.getBoolean(UbuntuRuntime.PREF_REWRITE, true);
        java.util.List<String> items = new java.util.ArrayList<>();
        items.add("返回主页（保持后台运行）");
        items.add("网络与 Android VPN 状态");
        items.add("查看运行日志与诊断");
        if (GpuBridge.supported(distro.id)) {
            items.add("GPU 转发（" + UbuntuRuntime.gpuStatus() + "）");
        }
        items.add("重启当前桌面");
        items.add("切换 GNOME 窗口动画");
        items.add("切换加速模式（当前：" + (rewrite ? "svc 重写加速" : "纯 SIGSYS 兼容") + "）");
        items.add("完全关闭 Linux 桌面");

        new AlertDialog.Builder(this)
                .setTitle("uDroid · " + distro.name)
                .setItems(items.toArray(new String[0]), (d, which) -> {
                    String picked = items.get(which);
                    if (picked.startsWith("返回")) {
                        startActivity(new Intent(this, HomeActivity.class));
                        finish();
                    } else if (picked.startsWith("网络")) {
                        NetworkBridge.syncNow(this, distro.id);
                        new AlertDialog.Builder(this)
                                .setTitle("Android 网络与 VPN 桥接")
                                .setMessage(NetworkBridge.statusSummary()
                                        + "\n\n说明：Linux 所有流量自动走当前 Android 网络；开启 v2rayNG / Clash 等 Android VPN 时（请确保未在分应用代理中排除 uDroid），会自动同步 VPN DNS 与 IPv4 优先策略。")
                                .setPositiveButton("重新同步 DNS", (dd, w) -> {
                                    NetworkBridge.syncNow(this, distro.id);
                                    Toast.makeText(this, "已刷新网络与 VPN DNS", Toast.LENGTH_SHORT).show();
                                })
                                .setNegativeButton("关闭", null)
                                .show();
                    } else if (picked.startsWith("查看")) {
                        showLogsDialog();
                    } else if (picked.startsWith("GPU")) {
                        GpuBridge.showOptions(this, distro.id);
                    } else if (picked.startsWith("重启")) {
                        DesktopSession.stop(this, () -> {
                            if (!isFinishing() && !isDestroyed()) bootDesktop();
                        });
                    } else if (picked.startsWith("切换 GNOME")) {
                        UbuntuRuntime.toggleAnimations(this, distro.id);
                    } else if (picked.startsWith("切换加速")) {
                        prefs.edit().putBoolean(UbuntuRuntime.PREF_REWRITE, !rewrite).apply();
                        Toast.makeText(this, "已切换，重启桌面后生效", Toast.LENGTH_SHORT).show();
                    } else if (picked.startsWith("完全关闭")) {
                        DesktopSession.confirm(this);
                    }
                })
                .setNegativeButton("关闭", null)
                .show();
    }

    @Override
    public void dump(String prefix, java.io.FileDescriptor fd, java.io.PrintWriter writer, String[] args) {
        super.dump(prefix, fd, writer, args);
        if (performance != null) writer.println(prefix + "uDroid desktop draws="
                + performance.desktopDraws() + " uptimeMs=" + android.os.SystemClock.uptimeMillis());
    }

    private void showLogsDialog() {
        ScrollView sv = new ScrollView(this);
        TextView tv = new TextView(this);
        tv.setText(UbuntuRuntime.recentLogs());
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        tv.setTypeface(Typeface.MONOSPACE);
        tv.setPadding(dp(16), dp(12), dp(16), dp(12));
        tv.setTextIsSelectable(true);
        sv.addView(tv);
        new AlertDialog.Builder(this)
                .setTitle(distro.name + " 运行日志")
                .setView(sv)
                .setPositiveButton("确定", null)
                .show();
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
