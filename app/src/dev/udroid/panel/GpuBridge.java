// SPDX-License-Identifier: GPL-3.0-or-later
package dev.udroid.panel;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.os.Build;
import android.os.SystemClock;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.widget.Toast;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

/** One Bionic vtest host per Linux desktop. Only the guest uses the private glibc ICD. */
final class GpuBridge {
    private static final String PREF = "venus_auto_";
    private static final String[] ASSETS = {
            "libvulkan_virtio.so", "libEGL_udroid.so.0", "libgallium-25.0.7.so",
            "venus.json", "egl.json", "udroid-gpu-check", "libudroid_capture.so"
    };
    private final File socket;
    private final Process host;
    private volatile boolean ready;
    private boolean stopped;

    static boolean supported(String id) {
        return Build.VERSION.SDK_INT >= 29 && "ubuntu-26.04".equals(id);
    }

    static boolean enabled(Context c, String id) {
        return supported(id) && c.getSharedPreferences(UbuntuRuntime.PREFS, Context.MODE_PRIVATE)
                .getBoolean(PREF + id, true);
    }

    static void showOptions(Activity activity, String id) {
        String[] choices = { "自动检测 Mali-G720（Venus + Zink）", "软件渲染（llvmpipe）" };
        new AlertDialog.Builder(activity)
                .setTitle("GPU 转发 · 下次启动桌面生效")
                .setSingleChoiceItems(choices, enabled(activity, id) ? 0 : 1, (dialog, which) -> {
                    activity.getSharedPreferences(UbuntuRuntime.PREFS, Context.MODE_PRIVATE)
                            .edit().putBoolean(PREF + id, which == 0).apply();
                    dialog.dismiss();
                    if (activity instanceof HomeActivity) ((HomeActivity) activity).refreshCards();
                    Toast.makeText(activity, "已保存。下次启动桌面时生效", Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("取消", null).show();
    }

    static GpuBridge start(Context c, String id) {
        if (!enabled(c, id)) return null;
        GpuBridge bridge = null;
        try {
            File root = UbuntuRuntime.rootfsDir(c, id);
            File dir = new File(root, "opt/udroid/gpu");
            if (!dir.getCanonicalFile().equals(new File(root.getCanonicalFile(), "opt/udroid/gpu")))
                throw new IOException("unsafe GPU directory");
            if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("cannot create GPU directory");
            Os.chmod(dir.getPath(), 0700);
            for (String name : ASSETS) {
                stage(c, name, new File(dir, name), name.equals("udroid-gpu-check") ? 0755 : 0644);
            }
            if (!new File(root, "usr/local/bin/udroid-gpu").isFile())
                throw new IOException("missing GPU launcher");
            bridge = new GpuBridge(c, dir);
            for (int i = 0; i < 80 && bridge.host.isAlive(); i++) {
                if (bridge.socket.exists() && OsConstants.S_ISSOCK(Os.lstat(bridge.socket.getPath()).st_mode)) {
                    Os.chmod(bridge.socket.getPath(), 0600);
                    UbuntuRuntime.appendLog("[uDroidGPU] Testing Vulkan and Zink on the guest");
                    return bridge;
                }
                SystemClock.sleep(25);
            }
            throw new IOException("Venus host did not start");
        } catch (IOException | ErrnoException | SecurityException e) {
            if (bridge != null) bridge.stop();
            UbuntuRuntime.appendLog("[uDroidGPU] " + e.getMessage() + ", using llvmpipe");
            return null;
        }
    }

    private static void stage(Context c, String asset, File dest, int mode) throws IOException, ErrnoException {
        File temp = File.createTempFile(".udroid-gpu-", ".tmp", dest.getParentFile());
        try {
            try (InputStream in = c.getAssets().open("gpu/" + asset);
                 FileOutputStream out = new FileOutputStream(temp)) {
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
            }
            Os.chmod(temp.getPath(), mode);
            Os.rename(temp.getPath(), dest.getPath());
        } finally {
            temp.delete();
        }
    }

    private GpuBridge(Context c, File dir) throws IOException {
        socket = new File(dir, "vtest.sock");
        if (socket.getPath().getBytes(StandardCharsets.UTF_8).length >= 108)
            throw new IOException("Venus socket path too long");
        if (socket.exists() && !socket.delete()) throw new IOException("cannot replace stale socket");
        String lib = c.getApplicationInfo().nativeLibraryDir;
        ProcessBuilder pb = new ProcessBuilder(lib + "/libvirgl_test_server.so",
                "--venus", "--no-virgl", "--socket-path", socket.getPath());
        pb.directory(c.getFilesDir());
        pb.environment().put("LD_LIBRARY_PATH", lib);
        pb.environment().put("RENDER_SERVER_EXEC_PATH", lib + "/libvirgl_render_server.so");
        pb.environment().put("TMPDIR", c.getCacheDir().getPath());
        host = pb.redirectErrorStream(true).start();
        Thread log = new Thread(() -> {
            try (BufferedReader br = new BufferedReader(new InputStreamReader(host.getInputStream()))) {
                String line;
                while ((line = br.readLine()) != null) {
                    if (line.contains("failed") || line.contains("error") || line.contains("denied"))
                        UbuntuRuntime.appendLog("[Venus] " + line);
                }
            } catch (IOException ignored) {}
        }, "udroid-venus-log");
        log.setDaemon(true);
        log.start();
    }

    void onSessionLine(String line) {
        if (line.equals("[uDroidGPU] ready: GNOME + Zink + Venus, first frame")) ready = true;
        if (line.equals("[uDroidGPU] fallback: llvmpipe")) stop();
    }

    boolean isReady() {
        return ready && host.isAlive();
    }

    String status() {
        if (!host.isAlive()) return ready ? "Venus 服务已退出" : "软件渲染 · llvmpipe";
        return ready ? "Mali-G720 · Venus + Zink" : "正在验证硬件渲染";
    }

    synchronized void stop() {
        if (stopped) return;
        stopped = true;
        ready = false;
        if (host.isAlive()) host.destroyForcibly();
        socket.delete();
    }

}
