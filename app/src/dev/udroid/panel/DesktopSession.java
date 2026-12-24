// SPDX-License-Identifier: GPL-3.0-or-later
package dev.udroid.panel;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.widget.Toast;

import java.io.File;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Only one Ubuntu desktop or installation can own this app's runtime at a time. */
final class DesktopSession {
    private static final Handler UI = new Handler(Looper.getMainLooper());
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor(
            r -> new Thread(r, "udroid-session"));
    private enum State { IDLE, INSTALLING, STARTING, RUNNING, STOPPING }
    private static volatile State state = State.IDLE;
    private static int generation;
    private static Runnable observer;

    private DesktopSession() {}

    // State transitions are serialized on the main thread. Native work never blocks it.
    static void observe(Runnable listener) {
        observer = listener;
    }

    private static void set(State next) {
        state = next;
        if (observer != null) observer.run();
    }

    static boolean busy() { return state != State.IDLE; }
    static boolean stopping() { return state == State.STOPPING; }
    static boolean installing() { return state == State.INSTALLING; }

    static boolean beginInstall() {
        if (busy()) return false;
        set(State.INSTALLING);
        return true;
    }

    static void endInstall() {
        if (installing()) {
            BackgroundService.stop();
            set(State.IDLE);
        }
    }

    interface Callback { void ready(boolean started); }

    static void open(Context context, int w, int h, int dpi, Callback callback) {
        Context app = context.getApplicationContext();
        if (stopping() || installing()) {
            callback.ready(false);
            return;
        }
        int ticket = ++generation;
        set(State.STARTING);
        BackgroundService.start(app, DistroCatalog.UBUNTU.name);
        WORKER.execute(() -> {
            boolean started;
            try {
                started = UbuntuRuntime.startDesktop(app, DistroCatalog.UBUNTU.id, w, h, dpi);
            } catch (RuntimeException ex) {
                UbuntuRuntime.appendLog("[uDroid] Could not start Ubuntu: " + ex.getMessage());
                started = false;
            }
            final boolean ok = started;
            UI.post(() -> {
                if (ticket != generation) return;
                if (!ok) {
                    NetworkBridge.stop(app);
                    BackgroundService.stop();
                }
                set(ok ? State.RUNNING : State.IDLE);
                callback.ready(ok);
            });
        });
    }

    static void exited(Context app, Process leader) {
        UI.post(() -> {
            if (UbuntuRuntime.ownsSession(leader) && !stopping()) stop(app, null);
        });
    }

    static void confirm(Activity a) {
        new AlertDialog.Builder(a)
                .setTitle("结束 Ubuntu 桌面？")
                .setMessage("将关闭所有 Ubuntu 应用和后台进程。请先保存工作，已保存的文件和安装的软件都会保留。")
                .setNegativeButton("取消", null)
                .setPositiveButton("结束", (dialog, which) -> stop(a, null))
                .show();
    }

    static void stop(Context context, Runnable restart) {
        if (stopping() || installing()) return;
        Context app = context.getApplicationContext();
        ++generation;
        set(State.STOPPING);
        MainActivity.disconnectIfVisible();
        WORKER.execute(() -> {
            boolean done = UbuntuRuntime.stopAll(app);
            NetworkBridge.stop(app);
            UI.post(() -> {
                BackgroundService.stop();
                set(State.IDLE);
                if (restart != null && done) {
                    restart.run();
                    return;
                }
                MainActivity.finishIfVisible();
                Toast.makeText(app, done ? "Ubuntu 已结束" : "仍有进程未退出，请查看日志", Toast.LENGTH_SHORT).show();
            });
        });
    }

    // Descendants such as PulseAudio and render servers can outlive their parents.
    // Match only our app UID and the exact packaged executable, never a command substring.
    private static int signalChildren(Context app, int signal) {
        String lib = app.getApplicationInfo().nativeLibraryDir + "/";
        File[] processes = new File("/proc").listFiles();
        if (processes == null) return -1;
        int count = 0;
        for (File proc : processes) {
            String name = proc.getName();
            if (name.isEmpty() || !Character.isDigit(name.charAt(0))) continue;
            try {
                int pid = Integer.parseInt(name);
                if (pid == android.os.Process.myPid() ||
                        Os.stat(proc.getPath()).st_uid != android.os.Process.myUid()) continue;
                String exe = Os.readlink(proc.getPath() + "/exe");
                // Android renames the previous APK directory during an upgrade.
                // Its surviving helpers keep the same UID and a deleted executable.
                String deleted = " (deleted)";
                if (exe.startsWith("/data/app/") && exe.endsWith(deleted)) {
                    exe = exe.substring(0, exe.length() - deleted.length());
                    int slash = exe.lastIndexOf("/lib/arm64/");
                    if (slash < 0) continue;
                    exe = lib + exe.substring(slash + "/lib/arm64/".length());
                }
                if (!exe.equals(lib + "libchrootng.so") &&
                        !exe.equals(lib + "libvirgl_test_server.so") &&
                        !exe.equals(lib + "libvirgl_render_server.so")) continue;
                if (signal != 0) Os.kill(pid, signal);
                count++;
            } catch (ErrnoException | NumberFormatException ignored) {
                // An exiting PID can disappear between the three operations.
            }
        }
        return count;
    }

    static boolean reap(Context app) {
        if (signalChildren(app, 0) == 0) return true;
        signalChildren(app, OsConstants.SIGTERM);
        for (int i = 0; i < 12; i++) {
            SystemClock.sleep(65);
            int n = signalChildren(app, i >= 7 ? OsConstants.SIGKILL : 0);
            if (n == 0) return true;
        }
        int left = signalChildren(app, 0);
        if (left != 0) UbuntuRuntime.appendLog("[uDroid] Remaining runtime processes: " + left);
        return left == 0;
    }
}
