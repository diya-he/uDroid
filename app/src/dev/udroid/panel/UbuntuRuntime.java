// SPDX-License-Identifier: GPL-3.0-or-later

package dev.udroid.panel;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.system.ErrnoException;
import android.system.Os;
import android.util.Log;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

/**
 * Rootless Ubuntu 26.04 ARM64 runtime backed by chroot-ng (libchrootng.so):
 * seccomp RET_TRAP -> SIGSYS + optional AoT svc rewriting (-R), zero ptrace, zero root, zero AVF.
 */
final class UbuntuRuntime {
    static final int VNC_PORT = 15901;
    static final int BRIDGE_PORT = DirectBridgeClient.BRIDGE_PORT;
    static final int AUDIO_PORT = 14714;
    static final String SHM_REL_PATH = "tmp/.udroid_fb";
    static final String PREFS = "udroid_prefs";
    static final String PREF_REWRITE = "use_svc_rewrite";
    static final String PREF_SCALE = "display_scale";
    static final String PREF_TRACKPAD = "trackpad_mode";
    static final String PREF_MIRROR = "mirror_id";

    interface LogSink {
        void onLogLine(String line);
    }

    private static final Object LOCK = new Object();
    private static volatile Process sessionProcess;
    private static volatile GpuBridge sessionGpu;
    private static volatile String activeDistroId;
    private static volatile boolean activeUsesDirectBridge;
    private static final ArrayDeque<String> LOG_RING = new ArrayDeque<>(300);
    private static volatile LogSink activeLogSink;

    private UbuntuRuntime() {}

    static File distrosRoot(Context c) {
        File d = new File(c.getFilesDir(), "distros");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    static File distroDir(Context c, String distroId) {
        return new File(distrosRoot(c), distroId);
    }

    static File rootfsDir(Context c, String distroId) {
        return new File(distroDir(c, distroId), "rootfs");
    }

    static File tmpDir(Context c, String distroId) {
        File d = new File(distroDir(c, distroId), "tmp");
        if (!d.exists()) d.mkdirs();
        try {
            Os.chmod(d.getPath(), 0700);
        } catch (ErrnoException ignored) {
        }
        return d;
    }

    static File sharedDir(Context c) {
        File d = new File(c.getFilesDir(), "shared");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    static File installedMarker(Context c, String distroId) {
        return new File(distroDir(c, distroId), ".udroid_installed");
    }

    static boolean isInstalled(Context c, String distroId) {
        File root = rootfsDir(c, distroId);
        if (!DistroCatalog.UBUNTU.id.equals(distroId) || !installedMarker(c, distroId).exists()) return false;
        boolean hasShell = new File(root, "bin/bash").exists() || new File(root, "bin/sh").exists();
        boolean hasDisplay = new File(root, "usr/bin/gnome-shell").exists();
        return hasShell && hasDisplay;
    }

    static boolean shouldUseDirectBridge(Context c, String distroId) {
        File root = rootfsDir(c, distroId);
        return new File(root, "usr/bin/gnome-shell").exists()
                && new File(root, "usr/bin/pipewire").exists()
                && new File(root, "usr/lib/aarch64-linux-gnu/libpipewire-0.3.so.0").exists();
    }

    static boolean isDirectBridgeActive() {
        return activeUsesDirectBridge;
    }

    static String gpuStatus() {
        GpuBridge gpu = sessionGpu;
        return gpu == null ? "软件渲染 · llvmpipe" : gpu.status();
    }

    static File shmFile(Context c, String distroId) {
        return new File(rootfsDir(c, distroId), SHM_REL_PATH);
    }

    static String activeDistroId() {
        return isDesktopRunning() ? activeDistroId : null;
    }

    static long estimateInstalledBytes(Context c, String distroId) {
        File root = distroDir(c, distroId);
        if (!root.exists()) return 0L;
        return dirSizeBounded(root, 0);
    }

    private static long dirSizeBounded(File f, int depth) {
        if (depth > 16 || f == null) return 0L;
        try {
            if (!f.getCanonicalPath().equals(f.getAbsolutePath())) {
                // Skip symlinks to avoid double-counting or loops
                if (f.isDirectory()) return 0L;
            }
        } catch (IOException e) {
            return 0L;
        }
        if (f.isFile()) return f.length();
        File[] children = f.listFiles();
        if (children == null) return 0L;
        long sum = 0L;
        for (File ch : children) sum += dirSizeBounded(ch, depth + 1);
        return sum;
    }

    static void deleteDistro(Context c, String distroId) {
        if (DesktopSession.busy() || !DistroCatalog.UBUNTU.id.equals(distroId)) return;
        deleteRecursive(distroDir(c, distroId));
    }

    private static void deleteRecursive(File f) {
        if (f == null || !f.exists()) return;
        try {
            // Do not follow symlinks
            android.system.StructStat st = Os.lstat(f.getPath());
            if ((st.st_mode & 0170000) == 0040000) { // S_IFDIR
                File[] children = f.listFiles();
                if (children != null) {
                    for (File ch : children) deleteRecursive(ch);
                }
            }
            Os.remove(f.getPath());
        } catch (Throwable ignored) {
            f.delete();
        }
    }

    static String binaryPath(Context c) {
        return c.getApplicationInfo().nativeLibraryDir + "/libchrootng.so";
    }

    static void setLogSink(LogSink sink) {
        activeLogSink = sink;
    }

    static void appendLog(String line) {
        Log.i(UdroidApp.TAG, line);
        synchronized (LOG_RING) {
            if (LOG_RING.size() >= 300) LOG_RING.removeFirst();
            LOG_RING.addLast(line);
        }
        LogSink sink = activeLogSink;
        if (sink != null) sink.onLogLine(line);
    }

    static String recentLogs() {
        StringBuilder sb = new StringBuilder();
        synchronized (LOG_RING) {
            for (String s : LOG_RING) sb.append(s).append('\n');
        }
        return sb.toString();
    }

    static String probe(Context c) {
        try {
            File tmp = new File(c.getFilesDir(), "probe_tmp");
            if (!tmp.exists()) tmp.mkdirs();
            try { Os.chmod(tmp.getPath(), 0700); } catch (ErrnoException ignored) {}
            ProcessBuilder pb = new ProcessBuilder(binaryPath(c), "--probe", tmp.getPath());
            pb.environment().put("TMPDIR", tmp.getPath());
            pb.redirectErrorStream(true);
            Process p = pb.start();
            StringBuilder out = new StringBuilder();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                String line;
                while ((line = br.readLine()) != null) out.append(line).append('\n');
            }
            p.waitFor();
            return out.toString();
        } catch (Throwable e) {
            return "Probe failed: " + e.getMessage();
        }
    }

    static boolean isDesktopRunning() {
        Process p = sessionProcess;
        return p != null && p.isAlive();
    }

    static boolean ownsSession(Process p) {
        return sessionProcess == p;
    }

    static void writeResolvConf(Context c, String distroId) {
        NetworkBridge.syncNow(c, distroId);
    }

    /** Installs a tiny GNOME Shell extension that hides the orange ScreenCast stop pill (prevents accidental black screen). */
    private static void installGnomeFixExtension(Context c, String distroId) {
        File extDir = new File(rootfsDir(c, distroId), "usr/share/gnome-shell/extensions/udroid-fix@udroid");
        if (!extDir.exists()) extDir.mkdirs();
        String metadata = "{\n"
                + "  \"uuid\": \"udroid-fix@udroid\",\n"
                + "  \"name\": \"uDroid Integration\",\n"
                + "  \"description\": \"Hides the devkit screen-sharing stop button to prevent accidental display disconnect.\",\n"
                + "  \"shell-version\": [\"46\", \"47\", \"48\", \"49\", \"50\"]\n"
                + "}\n";
        String js = "import GLib from 'gi://GLib';\n"
                + "import {Extension} from 'resource:///org/gnome/shell/extensions/extension.js';\n"
                + "import * as Main from 'resource:///org/gnome/shell/ui/main.js';\n"
                + "\n"
                + "export default class UdroidFixExtension extends Extension {\n"
                + "    enable() {\n"
                + "        this._signals = [];\n"
                + "        const hideActor = (actor) => {\n"
                + "            if (!actor) return;\n"
                + "            actor.visible = false;\n"
                + "            actor.reactive = false;\n"
                + "            if (actor.container) actor.container.visible = false;\n"
                + "            const id = actor.connect('notify::visible', () => {\n"
                + "                if (actor.visible) actor.visible = false;\n"
                + "                if (actor.container && actor.container.visible) actor.container.visible = false;\n"
                + "            });\n"
                + "            this._signals.push([actor, id]);\n"
                + "        };\n"
                + "        const sharing = Main.panel.statusArea['screenSharing'];\n"
                + "        if (sharing) {\n"
                + "            this._origStopSharing = sharing._stopSharing;\n"
                + "            this._origSync = sharing._sync;\n"
                + "            sharing._stopSharing = () => {};\n"
                + "            sharing._sync = () => {\n"
                + "                sharing.visible = false;\n"
                + "                if (sharing.container) sharing.container.visible = false;\n"
                + "            };\n"
                + "            hideActor(sharing);\n"
                + "        }\n"
                + "        hideActor(Main.panel.statusArea['screenRecording']);\n"
                + "        const qs = Main.panel.statusArea['quickSettings'];\n"
                + "        if (qs && qs._remoteAccess) {\n"
                + "            hideActor(qs._remoteAccess);\n"
                + "            if (qs._remoteAccess._indicator) hideActor(qs._remoteAccess._indicator);\n"
                + "        }\n"
                + "        // Close initial overview cleanly so the user lands right on the desktop\n"
                + "        this._idleId = GLib.timeout_add(GLib.PRIORITY_DEFAULT, 700, () => {\n"
                + "            if (Main.overview.visible) Main.overview.hide();\n"
                + "            this._idleId = 0;\n"
                + "            return GLib.SOURCE_REMOVE;\n"
                + "        });\n"
                + "    }\n"
                + "    disable() {\n"
                + "        if (this._idleId) { GLib.source_remove(this._idleId); this._idleId = 0; }\n"
                + "        if (this._signals) {\n"
                + "            for (const [obj, id] of this._signals) obj.disconnect(id);\n"
                + "            this._signals = [];\n"
                + "        }\n"
                + "        const sharing = Main.panel.statusArea['screenSharing'];\n"
                + "        if (sharing && this._origStopSharing) sharing._stopSharing = this._origStopSharing;\n"
                + "        if (sharing && this._origSync) sharing._sync = this._origSync;\n"
                + "    }\n"
                + "}\n";
        writeFileQuiet(new File(extDir, "metadata.json"), metadata, 0644);
        writeFileQuiet(new File(extDir, "extension.js"), js, 0644);
    }

    /** Ensures Chromium & VS Code have rootless sandbox/GPU/Wayland flags configured for both fresh and existing installs. */
    private static void configureDesktopApps(Context c, String distroId) {
        File root = rootfsDir(c, distroId);
        String angle = "if [ -n \"$WAYLAND_DISPLAY\" ] && [ \"$VN_DEBUG\" = vtest ] "
                + "&& [ -S /opt/udroid/gpu/vtest.sock ]; then\n"
                + "  UDROID_GL_FLAGS='--use-gl=angle --use-angle=vulkan --use-cmd-decoder=passthrough'\n"
                + "fi\n";
        File chromDir = new File(root, "etc/chromium.d");
        if (chromDir.isDirectory()) {
            String flags = "# Managed by uDroid: use ANGLE only in a Venus Wayland session\n"
                    + "UDROID_GL_FLAGS='--disable-gpu --disable-gpu-rasterization'\n" + angle
                    + "OZONE_FLAG=\"--ozone-platform-hint=auto\"\n"
                    + "if [ -n \"$WAYLAND_DISPLAY\" ]; then OZONE_FLAG=\"--ozone-platform=wayland\"; fi\n"
                    + "export CHROMIUM_FLAGS=\"$CHROMIUM_FLAGS --no-sandbox --disable-dev-shm-usage "
                    + "$UDROID_GL_FLAGS --enable-wayland-ime "
                    + "--password-store=basic --lang=zh-CN $OZONE_FLAG\"\n";
            writeFileQuiet(new File(chromDir, "99-udroid"), flags, 0644);
        }
        if (new File(root, "usr/bin/chromium").exists()) {
            writeFileQuiet(new File(root, "usr/local/bin/google-chrome"),
                    "#!/bin/sh\nexec /usr/bin/chromium \"$@\"\n", 0755);
        }
        if (new File(root, "usr/share/code/code").exists()) {
            String codeLauncher = "#!/bin/sh\n"
                    + "UDROID_GL_FLAGS=--disable-gpu\n" + angle
                    + "OZONE_FLAG=\"--ozone-platform-hint=auto\"\n"
                    + "if [ -n \"$WAYLAND_DISPLAY\" ]; then\n"
                    + "  OZONE_FLAG=\"--ozone-platform=wayland\"\n"
                    + "  unset DISPLAY\n"
                    + "fi\n"
                    + "exec /usr/share/code/code --no-sandbox $UDROID_GL_FLAGS --disable-dev-shm-usage "
                    + "--enable-wayland-ime $OZONE_FLAG \"$@\"\n";
            writeFileQuiet(new File(root, "usr/local/bin/udroid-code"), codeLauncher, 0755);
            writeFileQuiet(new File(root, "usr/local/bin/code"), codeLauncher, 0755);
        }
        String[] codeDesktops = new String[] {
                "usr/share/applications/com.microsoft.VSCode.desktop",
                "usr/share/applications/com.microsoft.VSCode.UrlHandler.desktop",
                "usr/share/applications/code.desktop",
                "usr/share/applications/code-url-handler.desktop"
        };
        for (String rel : codeDesktops) {
            File df = new File(root, rel);
            if (!df.isFile()) continue;
            try {
                byte[] data = java.nio.file.Files.readAllBytes(df.toPath());
                String text = new String(data, StandardCharsets.UTF_8);
                if (!text.contains("/usr/local/bin/udroid-code")) {
                    String patched = text
                            .replace(" --no-sandbox", "")
                            .replace(" --disable-gpu-sandbox", "")
                            .replace(" --disable-gpu", "")
                            .replace(" --disable-dev-shm-usage", "")
                            .replace(" --enable-wayland-ime", "")
                            .replace(" --ozone-platform-hint=auto", "")
                            .replace("Exec=/usr/share/code/code", "Exec=/usr/local/bin/udroid-code");
                    writeFileQuiet(df, patched, 0644);
                }
            } catch (Throwable ignored) {
            }
        }
    }

    static void installAssetBinary(Context c, String assetName, File dst, int mode) {
        try (java.io.InputStream in = c.getAssets().open(assetName)) {
            File p = dst.getParentFile();
            if (p != null && !p.exists()) p.mkdirs();
            File tmp = new File(dst.getPath() + ".tmp");
            try (FileOutputStream fos = new FileOutputStream(tmp)) {
                byte[] buf = new byte[16384];
                int n;
                while ((n = in.read(buf)) > 0) fos.write(buf, 0, n);
            }
            Os.chmod(tmp.getPath(), mode);
            Os.rename(tmp.getPath(), dst.getPath());
        } catch (Throwable e) {
            Log.w(UdroidApp.TAG, "installAssetBinary skipped (" + assetName + "): " + e.getMessage());
        }
    }

    static void installSessionScript(Context c, String distroId) {
        DistroCatalog.Distro d = DistroCatalog.UBUNTU;
        File bin = new File(rootfsDir(c, distroId), "usr/local/bin");
        if (!bin.exists()) bin.mkdirs();
        installGnomeFixExtension(c, distroId);
        configureDesktopApps(c, distroId);
        if (GpuBridge.supported(distroId)) {
            installAssetBinary(c, "gpu/udroid-gpu", new File(bin, "udroid-gpu"), 0755);
        }
        installAssetBinary(c, "udroid-bridge-arm64", new File(bin, "udroid-bridge"), 0755);
        installAssetBinary(c, "udroid-sudo-arm64", new File(bin, "sudo"), 06755);
        String shellBang = new File(rootfsDir(c, distroId), "bin/bash").exists() ? "#!/bin/bash" : "#!/bin/sh";

        File gnomeScript = new File(bin, "udroid-gnome-session");
        String gnomeBody = shellBang + "\n"
                + "printf '%s' \"$DBUS_SESSION_BUS_ADDRESS\" > /tmp/.udroid_dbus_addr\n"
                + "[ -f /etc/profile.d/udroid-proxy.sh ] && . /etc/profile.d/udroid-proxy.sh\n"
                + "INIT_MARK=\"$HOME/.udroid_gnome_init_v5\"\n"
                + "if [ ! -f \"$INIT_MARK\" ]; then\n"
                + "  gsettings set org.gnome.desktop.interface color-scheme 'prefer-dark' 2>/dev/null || true\n"
                + "  gsettings set org.gnome.desktop.interface gtk-theme 'Yaru-dark' 2>/dev/null || true\n"
                + "  gsettings set org.gnome.desktop.interface icon-theme 'Yaru' 2>/dev/null || true\n"
                + "  gsettings set org.gnome.desktop.interface cursor-size 24 2>/dev/null || true\n"
                + "  gsettings set org.gnome.desktop.interface font-name 'Noto Sans CJK SC 11' 2>/dev/null || true\n"
                + "  gsettings set org.gnome.desktop.interface document-font-name 'Noto Sans CJK SC 11' 2>/dev/null || true\n"
                + "  gsettings set org.gnome.desktop.interface monospace-font-name 'Ubuntu Mono 12' 2>/dev/null || true\n"
                + "  if [ \"$UDROID_GPU_SESSION\" != 1 ]; then gsettings set org.gnome.desktop.interface enable-animations false 2>/dev/null || true; fi\n"
                + "  gsettings set org.gnome.mutter check-alive-timeout 60000 2>/dev/null || true\n"
                + "  gsettings set org.gnome.desktop.wm.preferences button-layout 'appmenu:minimize,maximize,close' 2>/dev/null || true\n"
                + "  gsettings set org.gnome.desktop.session idle-delay 0 2>/dev/null || true\n"
                + "  gsettings set org.gnome.desktop.screensaver lock-enabled false 2>/dev/null || true\n"
                + "  gsettings set org.gnome.desktop.screensaver idle-activation-enabled false 2>/dev/null || true\n"
                + "  gsettings set org.freedesktop.Tracker3.Miner.Files crawling-interval -2 2>/dev/null || true\n"
                + "  gsettings set org.freedesktop.Tracker3.Miner.Files enable-monitors false 2>/dev/null || true\n"
                + "  gsettings set org.gnome.shell disable-user-extensions false 2>/dev/null || true\n"
                + "  gsettings set org.gnome.shell enabled-extensions \"['udroid-fix@udroid', 'ubuntu-dock@ubuntu.com', 'ding@rastersoft.com', 'ubuntu-appindicators@ubuntu.com']\" 2>/dev/null || true\n"
                + "  if [ -f /usr/share/ibus/component/libpinyin.xml ]; then\n"
                + "    gsettings set org.gnome.desktop.input-sources sources \"[('xkb', 'us'), ('ibus', 'libpinyin')]\" 2>/dev/null || true\n"
                + "    gsettings set org.gnome.desktop.input-sources mru-sources \"[('ibus', 'libpinyin'), ('xkb', 'us')]\" 2>/dev/null || true\n"
                + "    gsettings set org.gnome.desktop.wm.keybindings switch-input-source \"['<Super>space', '<Control>space']\" 2>/dev/null || true\n"
                + "    gsettings set org.gnome.desktop.wm.keybindings switch-input-source-backward \"['<Shift><Super>space']\" 2>/dev/null || true\n"
                + "  fi\n"
                + "  FAVS=\"\"\n"
                + "  if [ -f /usr/share/applications/chromium.desktop ]; then FAVS=\"'chromium.desktop', \"; fi\n"
                + "  if [ -f /usr/share/applications/com.microsoft.VSCode.desktop ]; then FAVS=\"${FAVS}'com.microsoft.VSCode.desktop', \"; elif [ -f /usr/share/applications/code.desktop ]; then FAVS=\"${FAVS}'code.desktop', \"; fi\n"
                + "  gsettings set org.gnome.shell favorite-apps \"[${FAVS}'org.gnome.Nautilus.desktop', 'org.gnome.Terminal.desktop', 'org.gnome.TextEditor.desktop', 'gnome-control-center.desktop', 'org.gnome.SystemMonitor.desktop']\" 2>/dev/null || true\n"
                + "  if [ -f /usr/share/applications/chromium.desktop ]; then xdg-settings set default-web-browser chromium.desktop 2>/dev/null || true; fi\n"
                + "  WALL=$(ls /usr/share/backgrounds/Resolute_Raccoon_Wallpaper_Dimmed_*.png /usr/share/backgrounds/warty-final-ubuntu.png /usr/share/backgrounds/*resolute*.png /usr/share/backgrounds/*noble*.png /usr/share/backgrounds/*.png /usr/share/backgrounds/*.jpg 2>/dev/null | head -n 1)\n"
                + "  if [ -n \"$WALL\" ]; then\n"
                + "    gsettings set org.gnome.desktop.background picture-uri \"file://$WALL\" 2>/dev/null || true\n"
                + "    gsettings set org.gnome.desktop.background picture-uri-dark \"file://$WALL\" 2>/dev/null || true\n"
                + "  fi\n"
                + "  touch \"$INIT_MARK\"\n"
                + "fi\n"
                + "# Use native Pinyin mode switching. GNOME handles the separate US layout.\n"
                + "pinyin=com.github.libpinyin.ibus-libpinyin.libpinyin\n"
                + "keys_mark=\"$HOME/.udroid_keyboard_v1\"\n"
                + "if [ \"$UDROID_GNOME_BACKEND\" = headless ] && [ -f /usr/share/ibus/component/libpinyin.xml ] &&\n"
                + "   gsettings get org.gnome.desktop.input-sources sources | grep -q \"'ibus', 'libpinyin'\" &&\n"
                + "   gsettings get org.gnome.desktop.input-sources sources | grep -q \"'xkb', 'us'\" &&\n"
                + "   gsettings get org.gnome.desktop.wm.keybindings switch-input-source | grep -qi \"'<Control>space'\"; then\n"
                + "  if [ ! -f \"$keys_mark\" ]; then\n"
                + "    # Save just these two preferences before applying the one-time migration.\n"
                + "    { gsettings get \"$pinyin\" main-switch && gsettings get \"$pinyin\" english-input-mode; } > \"$keys_mark.tmp\" &&\n"
                + "      gsettings set \"$pinyin\" main-switch '<Shift>' &&\n"
                + "      gsettings set \"$pinyin\" english-input-mode false &&\n"
                + "      mv \"$keys_mark.tmp\" \"$keys_mark\"\n"
                + "  fi\n"
                + "  export UDROID_SHIFT_TOGGLE=1\n"
                + "fi\n"
                + "for gsd in /usr/libexec/gsd-xsettings /usr/libexec/gsd-keyboard /usr/libexec/gsd-media-keys /usr/libexec/gsd-sound /usr/libexec/gsd-datetime /usr/libexec/gsd-housekeeping; do\n"
                + "  [ -x \"$gsd\" ] && \"$gsd\" >/dev/null 2>&1 &\n"
                + "done\n"
                + "if [ \"$UDROID_GNOME_BACKEND\" = \"headless\" ]; then\n"
                + "  if command -v pipewire >/dev/null 2>&1; then\n"
                + "    rm -f \"$XDG_RUNTIME_DIR/pipewire-0\" \"$XDG_RUNTIME_DIR/pipewire-0-manager\" 2>/dev/null || true\n"
                + "    pipewire >/tmp/pipewire.log 2>&1 &\n"
                + "    PW_PID=$!\n"
                + "    p=0; while [ \"$p\" -lt 40 ]; do [ -S \"$XDG_RUNTIME_DIR/pipewire-0\" ] && break; sleep 0.05; p=$((p + 1)); done\n"
                + "    sleep 0.1\n"
                + "    if command -v wireplumber >/dev/null 2>&1; then\n"
                + "      wireplumber >/tmp/wireplumber.log 2>&1 &\n"
                + "      WP_PID=$!\n"
                + "      sleep 0.2\n"
                + "    fi\n"
                + "  fi\n"
                + "  set -- --headless\n"
                + "  if [ -n \"$UDROID_SHELL_MODE\" ]; then set -- \"$@\" \"$UDROID_SHELL_MODE\"; fi\n"
                + "  if [ \"$UDROID_GPU_SESSION\" = 1 ] && [ -r /opt/udroid/gpu/libudroid_capture.so ]; then\n"
                + "    LD_PRELOAD=/opt/udroid/gpu/libudroid_capture.so gnome-shell \"$@\" &\n"
                + "  else\n"
                + "    gnome-shell \"$@\" &\n"
                + "  fi\n"
                + "  GS_PID=$!\n"
                + "  if [ \"$UDROID_GPU_SESSION\" = 1 ]; then rm -f /tmp/.udroid_fb; fi\n"
                + "  /usr/local/bin/udroid-bridge --port \"${UDROID_BRIDGE_PORT:-15902}\" --width \"${UDROID_WIDTH:-1480}\" --height \"${UDROID_HEIGHT:-924}\" --shm /tmp/.udroid_fb &\n"
                + "  BR_PID=$!\n"
                + "  if [ \"$UDROID_GPU_SESSION\" = 1 ] && ! udroid-gpu --first-frame \"$GS_PID\" \"$BR_PID\"; then\n"
                + "    kill \"$BR_PID\" \"$GS_PID\" \"$WP_PID\" \"$PW_PID\" 2>/dev/null || true\n"
                + "    sleep 0.3\n"
                + "    kill -KILL \"$BR_PID\" \"$GS_PID\" \"$WP_PID\" \"$PW_PID\" 2>/dev/null || true\n"
                + "    exit 75\n"
                + "  fi\n"
                + "  wait \"$GS_PID\"\n"
                + "  kill \"$BR_PID\" \"$WP_PID\" \"$PW_PID\" 2>/dev/null || true\n"
                + "elif [ \"$UDROID_GNOME_BACKEND\" = \"devkit\" ]; then\n"
                + "  if command -v pipewire >/dev/null 2>&1; then\n"
                + "    rm -f \"$XDG_RUNTIME_DIR/pipewire-0\" \"$XDG_RUNTIME_DIR/pipewire-0-manager\" 2>/dev/null || true\n"
                + "    pipewire >/tmp/pipewire.log 2>&1 &\n"
                + "    p=0; while [ \"$p\" -lt 40 ]; do [ -S \"$XDG_RUNTIME_DIR/pipewire-0\" ] && break; sleep 0.05; p=$((p + 1)); done\n"
                + "    sleep 0.1\n"
                + "    if command -v wireplumber >/dev/null 2>&1; then\n"
                + "      wireplumber >/tmp/wireplumber.log 2>&1 &\n"
                + "      sleep 0.25\n"
                + "    fi\n"
                + "  fi\n"
                + "  if [ -n \"$UDROID_SHELL_MODE\" ]; then\n"
                + "    exec gnome-shell --devkit \"$UDROID_SHELL_MODE\"\n"
                + "  else\n"
                + "    exec gnome-shell --devkit\n"
                + "  fi\n"
                + "else\n"
                + "  if [ -n \"$UDROID_SHELL_MODE\" ]; then\n"
                + "    exec gnome-shell --x11 \"$UDROID_SHELL_MODE\"\n"
                + "  else\n"
                + "    exec gnome-shell --x11\n"
                + "  fi\n"
                + "fi\n";
        writeFileQuiet(gnomeScript, gnomeBody, 0755);

        File script = new File(bin, "udroid-session");
        String body = shellBang + "\n"
                + "export PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin\n"
                + "export LANG=zh_CN.UTF-8\n"
                + "export LC_ALL=zh_CN.UTF-8\n"
                + "export DISPLAY=:1\n"
                + "export XDG_RUNTIME_DIR=\"/tmp/runtime-${USER:-root}\"\n"
                + "export XDG_CONFIG_HOME=\"$HOME/.config\"\n"
                + "export XDG_CACHE_HOME=\"$HOME/.cache\"\n"
                + "export XDG_DATA_HOME=\"$HOME/.local/share\"\n"
                + "export LIBGL_ALWAYS_SOFTWARE=1\n"
                + "export GALLIUM_DRIVER=llvmpipe\n"
                + "export LP_NUM_THREADS=4\n"
                + "export MESA_NO_ERROR=1\n"
                + "export GSK_RENDERER=cairo\n"
                + "export GDK_BACKEND=x11\n"
                + "export QT_QPA_PLATFORM=xcb\n"
                + "export GTK_IM_MODULE=ibus\n"
                + "export QT_IM_MODULE=ibus\n"
                + "export XMODIFIERS=@im=ibus\n"
                + "export XCURSOR_SIZE=24\n"
                + "export MOZ_DISABLE_CONTENT_SANDBOX=1\n"
                + "export NO_AT_BRIDGE=1\n"
                + "[ -f /etc/profile.d/udroid-proxy.sh ] && . /etc/profile.d/udroid-proxy.sh\n"
                + "mkdir -p /tmp/.X11-unix \"$XDG_RUNTIME_DIR\" /tmp/dbus-sys \"$HOME/.config\" \"$HOME/Desktop\" \"$HOME/AndroidShared\"\n"
                + "chmod 1777 /tmp /tmp/.X11-unix 2>/dev/null || true\n"
                + "chmod 755 \"$HOME/Desktop\" 2>/dev/null || true\n"
                + "chmod 700 \"$XDG_RUNTIME_DIR\" 2>/dev/null || true\n"
                + "rm -f /tmp/.X1-lock /tmp/.X11-unix/X1 /tmp/dbus-sys/system_bus_socket /tmp/.udroid_dbus_addr \"$XDG_RUNTIME_DIR/wayland-host\" \"$XDG_RUNTIME_DIR/wayland-0\" \"$XDG_RUNTIME_DIR/pipewire-0\" \"$XDG_RUNTIME_DIR/pipewire-0-manager\" 2>/dev/null || true\n"
                + "\n"
                + "W=${UDROID_WIDTH:-1480}\n"
                + "H=${UDROID_HEIGHT:-924}\n"
                + "DPI=${UDROID_DPI:-120}\n"
                + "VNC_PORT=${UDROID_VNC_PORT:-" + VNC_PORT + "}\n"
                + "BRIDGE_PORT=${UDROID_BRIDGE_PORT:-" + BRIDGE_PORT + "}\n"
                + "AUDIO_PORT=${UDROID_AUDIO_PORT:-" + AUDIO_PORT + "}\n"
                + "DE=${UDROID_DESKTOP:-gnome}\n"
                + "DIRECT=${UDROID_DIRECT_BRIDGE:-0}\n"
                + "\n"
                + "if command -v dbus-daemon >/dev/null 2>&1; then\n"
                + "  cat > /tmp/udroid-sysdbus.conf << 'DBUSEOF'\n"
                + "<!DOCTYPE busconfig PUBLIC \"-//freedesktop//DTD D-Bus Bus Configuration 1.0//EN\"\n"
                + " \"http://www.freedesktop.org/standards/dbus/1.0/busconfig.dtd\">\n"
                + "<busconfig>\n"
                + "  <type>system</type>\n"
                + "  <listen>unix:path=/tmp/dbus-sys/system_bus_socket</listen>\n"
                + "  <policy context=\"default\">\n"
                + "    <allow send_destination=\"*\" eavesdrop=\"true\"/>\n"
                + "    <allow eavesdrop=\"true\"/>\n"
                + "    <allow own=\"*\"/>\n"
                + "  </policy>\n"
                + "</busconfig>\n"
                + "DBUSEOF\n"
                + "  dbus-daemon --config-file=/tmp/udroid-sysdbus.conf --nofork >/tmp/sysdbus.log 2>&1 &\n"
                + "  SDBUS_PID=$!\n"
                + "  export DBUS_SYSTEM_BUS_ADDRESS=unix:path=/tmp/dbus-sys/system_bus_socket\n"
                + "  s=0; while [ \"$s\" -lt 20 ]; do [ -S /tmp/dbus-sys/system_bus_socket ] && break; sleep 0.05; s=$((s + 1)); done\n"
                + "  mkdir -p /run/dbus 2>/dev/null || true\n"
                + "  ln -sf /tmp/dbus-sys/system_bus_socket /run/dbus/system_bus_socket 2>/dev/null || true\n"
                + "fi\n"
                + "\n"
                + "if command -v pulseaudio >/dev/null 2>&1; then\n"
                + "  pulseaudio --kill 2>/dev/null || true\n"
                + "  pulseaudio --start --exit-idle-time=-1 --disallow-exit --log-target=stderr 2>/dev/null || true\n"
                + "  sleep 0.15\n"
                + "  pactl load-module module-null-sink sink_name=udroid_sink sink_properties=device.description=uDroid_Speaker 2>/dev/null || true\n"
                + "  pactl set-default-sink udroid_sink 2>/dev/null || true\n"
                + "  pactl load-module module-simple-protocol-tcp rate=48000 format=s16le channels=2 source=udroid_sink.monitor record=true port=\"${AUDIO_PORT}\" listen=127.0.0.1 2>/dev/null || true\n"
                + "fi\n"
                + "\n"
                + "if [ \"$DIRECT\" = \"1\" ] && [ \"$DE\" = \"gnome\" ] && [ -x /usr/local/bin/udroid-bridge ] && command -v gnome-shell >/dev/null 2>&1; then\n"
                + "  echo \"[uDroid] Direct SHM Mode: GNOME --headless + PipeWire + udroid-bridge (${W}x${H}, port=${BRIDGE_PORT})\"\n"
                + "  if [ -d /usr/share/ubuntu ]; then\n"
                + "    export XDG_CURRENT_DESKTOP=ubuntu:GNOME\n"
                + "    export DESKTOP_SESSION=ubuntu\n"
                + "    export GNOME_SHELL_SESSION_MODE=ubuntu\n"
                + "    export XDG_DATA_DIRS=/usr/share/ubuntu:/usr/local/share:/usr/share\n"
                + "    export XDG_CONFIG_DIRS=/etc/xdg/xdg-ubuntu:/etc/xdg\n"
                + "    export UDROID_SHELL_MODE=--mode=ubuntu\n"
                + "  else\n"
                + "    export XDG_CURRENT_DESKTOP=GNOME\n"
                + "    export DESKTOP_SESSION=gnome\n"
                + "    export UDROID_SHELL_MODE=\n"
                + "  fi\n"
                + "  unset DISPLAY\n"
                + "  export XDG_SESSION_TYPE=wayland\n"
                + "  export GDK_BACKEND=wayland,x11\n"
                + "  export QT_QPA_PLATFORM='wayland;xcb'\n"
                + "  export UDROID_GNOME_BACKEND=headless\n"
                + "  if [ \"$UDROID_GPU_BRIDGE\" = 1 ] && [ -x /usr/local/bin/udroid-gpu ]; then\n"
                + "    /usr/local/bin/udroid-gpu --session\n"
                + "  else\n"
                + "    dbus-run-session -- /usr/local/bin/udroid-gnome-session\n"
                + "  fi\n"
                + "  kill \"$SDBUS_PID\" 2>/dev/null || true\n"
                + "  exit 0\n"
                + "fi\n"
                + "\n"
                + "VNCBIN=$(command -v Xtigervnc || command -v Xvnc)\n"
                + "echo \"[uDroid] Starting ${VNCBIN} ${W}x${H} @ ${DPI}dpi on 127.0.0.1:${VNC_PORT} (DE=${DE}, user=${USER})\"\n"
                + "\"$VNCBIN\" :1 -localhost yes -rfbport \"${VNC_PORT}\" -SecurityTypes None \\\n"
                + "  -geometry \"${W}x${H}\" -depth 24 -dpi \"${DPI}\" -AlwaysShared \\\n"
                + "  -AcceptSetDesktopSize=1 -FrameRate=60 -ZlibLevel 1 +extension GLX +extension RANDR +extension RENDER \\\n"
                + "  -desktop \"" + d.name + " (uDroid)\" &\n"
                + "VNC_PID=$!\n"
                + "\n"
                + "i=0\n"
                + "while [ \"$i\" -lt 60 ]; do\n"
                + "  [ -S /tmp/.X11-unix/X1 ] && break\n"
                + "  sleep 0.05\n"
                + "  i=$((i + 1))\n"
                + "done\n"
                + "\n"
                + "if ! kill -0 \"$VNC_PID\" 2>/dev/null; then\n"
                + "  echo '[uDroid] ERROR: Xtigervnc exited prematurely'\n"
                + "  exit 1\n"
                + "fi\n"
                + "\n"
                + "xset -dpms s off s noblank 2>/dev/null || true\n"
                + "xsetroot -solid '#2C001E' 2>/dev/null || true\n"
                + "\n"
                + "if [ \"$DE\" = \"gnome\" ] && command -v gnome-shell >/dev/null 2>&1; then\n"
                + "  echo '[uDroid] Launching Full GNOME Desktop...'\n"
                + "  if [ -d /usr/share/ubuntu ]; then\n"
                + "    export XDG_CURRENT_DESKTOP=ubuntu:GNOME\n"
                + "    export DESKTOP_SESSION=ubuntu\n"
                + "    export GNOME_SHELL_SESSION_MODE=ubuntu\n"
                + "    export XDG_DATA_DIRS=/usr/share/ubuntu:/usr/local/share:/usr/share\n"
                + "    export XDG_CONFIG_DIRS=/etc/xdg/xdg-ubuntu:/etc/xdg\n"
                + "    export UDROID_SHELL_MODE=--mode=ubuntu\n"
                + "  else\n"
                + "    export XDG_CURRENT_DESKTOP=GNOME\n"
                + "    export DESKTOP_SESSION=gnome\n"
                + "    export UDROID_SHELL_MODE=\n"
                + "  fi\n"
                + "  if gnome-shell --help 2>&1 | grep -q -- '--x11'; then\n"
                + "    echo '[uDroid] GNOME backend: native X11 + Mesa llvmpipe'\n"
                + "    export XDG_SESSION_TYPE=x11\n"
                + "    export CLUTTER_BACKEND=x11\n"
                + "    export UDROID_GNOME_BACKEND=x11\n"
                + "    dbus-run-session -- /usr/local/bin/udroid-gnome-session &\n"
                + "    DE_PID=$!\n"
                + "  else\n"
                + "    echo '[uDroid] GNOME 50 Wayland: Weston pixman kiosk + PipeWire + mutter-devkit'\n"
                + "    export XDG_SESSION_TYPE=wayland\n"
                + "    export GDK_BACKEND=wayland,x11\n"
                + "    export QT_QPA_PLATFORM='wayland;xcb'\n"
                + "    export UDROID_GNOME_BACKEND=devkit\n"
                + "    DISPLAY=:1 weston --backend=x11-backend.so --renderer=pixman --shell=kiosk-shell.so --width=\"${W}\" --height=\"${H}\" --socket=wayland-host >/tmp/weston.log 2>&1 &\n"
                + "    WESTON_PID=$!\n"
                + "    k=0\n"
                + "    while [ \"$k\" -lt 40 ]; do\n"
                + "      [ -S \"$XDG_RUNTIME_DIR/wayland-host\" ] && break\n"
                + "      sleep 0.05\n"
                + "      k=$((k + 1))\n"
                + "    done\n"
                + "    unset DISPLAY\n"
                + "    export WAYLAND_DISPLAY=wayland-host\n"
                + "    dbus-run-session -- /usr/local/bin/udroid-gnome-session &\n"
                + "    DE_PID=$!\n"
                + "  fi\n"
                + "else\n"
                + "  echo '[uDroid] ERROR: No desktop environment binary found'\n"
                + "  exit 1\n"
                + "fi\n"
                + "\n"
                + "wait \"$VNC_PID\"\n"
                + "kill \"$DE_PID\" \"$WESTON_PID\" \"$SDBUS_PID\" 2>/dev/null || true\n";
        writeFileQuiet(script, body, 0755);
    }

    static boolean startDesktop(Context c, String distroId, int width, int height, int dpi) {
        synchronized (LOCK) {
            if (sessionProcess != null && sessionProcess.isAlive()) {
                return distroId.equals(activeDistroId);
            }
            if (!isInstalled(c, distroId)) return false;
            // No current leader. Reap orphaned helpers from a previous app process.
            if (!DesktopSession.reap(c)) return false;
            if (sessionGpu != null) {
                sessionGpu.stop();
                sessionGpu = null;
            }

            // htop counts cpuN directories at launch. Prepare the topology
            // before creating any desktop processes, never during a session.
            int cores = Runtime.getRuntime().availableProcessors();
            for (int i = 0; i < cores; ++i) {
                guestDirectory(rootfsDir(c, distroId), "sys/devices/system/cpu/cpu" + i);
            }
            NetworkBridge.start(c.getApplicationContext(), distroId);
            installSessionScript(c, distroId);

            boolean rewrite = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .getBoolean(PREF_REWRITE, true);
            String desktop = "gnome";
            boolean useDirect = shouldUseDirectBridge(c, distroId);
            activeUsesDirectBridge = useDirect;
            File tmp = tmpDir(c, distroId);
            File root = rootfsDir(c, distroId);
            File shared = sharedDir(c);
            String shell = new File(root, "bin/bash").exists() ? "/bin/bash" : "/bin/sh";
            boolean hasNormalUser = new File(root, "home/ubuntu").exists();
            String guestUser = hasNormalUser ? "ubuntu" : "root";
            String guestHome = hasNormalUser ? "/home/ubuntu" : "/root";

            List<String> cmd = new ArrayList<>();
            cmd.add(binaryPath(c));
            if (hasNormalUser) {
                cmd.add("--fake-id=1000:1000");
                cmd.add("--setuid-root");
                cmd.add("--setgid-root");
            } else {
                cmd.add("-u");
            }
            cmd.add("-l");
            if (rewrite) cmd.add("-R");
            cmd.add("--shared-proc");
            addMonitorFiles(cmd, root);
            cmd.add("-w");
            cmd.add(guestHome);
            cmd.add("-b");
            cmd.add(shared.getPath() + ":" + guestHome + "/AndroidShared");
            cmd.add("-E"); cmd.add("PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin");
            cmd.add("-E"); cmd.add("HOME=" + guestHome);
            cmd.add("-E"); cmd.add("USER=" + guestUser);
            cmd.add("-E"); cmd.add("LOGNAME=" + guestUser);
            cmd.add("-E"); cmd.add("TERM=xterm-256color");
            cmd.add("-E"); cmd.add("LANG=zh_CN.UTF-8");
            cmd.add("-E"); cmd.add("TZ=" + java.util.TimeZone.getDefault().getID());
            cmd.add("-E"); cmd.add("UDROID_WIDTH=" + width);
            cmd.add("-E"); cmd.add("UDROID_HEIGHT=" + height);
            cmd.add("-E"); cmd.add("UDROID_DPI=" + dpi);
            cmd.add("-E"); cmd.add("UDROID_VNC_PORT=" + VNC_PORT);
            cmd.add("-E"); cmd.add("UDROID_BRIDGE_PORT=" + BRIDGE_PORT);
            cmd.add("-E"); cmd.add("UDROID_AUDIO_PORT=" + AUDIO_PORT);
            cmd.add("-E"); cmd.add("UDROID_DESKTOP=" + desktop);
            cmd.add("-E"); cmd.add("UDROID_DIRECT_BRIDGE=" + (useDirect ? "1" : "0"));
            final GpuBridge gpu = useDirect ? GpuBridge.start(c, distroId) : null;
            cmd.add("-E"); cmd.add("UDROID_GPU_BRIDGE=" + (gpu != null ? "1" : "0"));
            cmd.add(root.getPath());
            cmd.add(shell);
            cmd.add("/usr/local/bin/udroid-session");

            appendLog("[uDroid] Booting " + distroId + " (" + desktop
                    + (useDirect ? ", direct-SHM" : ", VNC") + ", "
                    + (rewrite ? "svc-rewrite + SIGSYS" : "SIGSYS") + ")");
            try {
                ProcessBuilder pb = new ProcessBuilder(cmd);
                pb.environment().put("TMPDIR", tmp.getPath());
                pb.redirectErrorStream(true);
                Process p = pb.start();
                sessionProcess = p;
                sessionGpu = gpu;
                activeDistroId = distroId;
                Thread reader = new Thread(() -> {
                    try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                        String line;
                        while ((line = br.readLine()) != null) {
                            if (gpu != null) gpu.onSessionLine(line);
                            appendLog(line);
                        }
                    } catch (IOException ignored) {
                    } finally {
                        appendLog("[uDroid] Session exited (" + distroId + ")");
                    }
                }, "udroid-session-log");
                reader.setDaemon(true);
                reader.start();
                // stdout can stay open in a daemon even after the session exits.
                Thread waiter = new Thread(() -> {
                    try { p.waitFor(); }
                    catch (InterruptedException e) { Thread.currentThread().interrupt(); return; }
                    DesktopSession.exited(c.getApplicationContext(), p);
                }, "udroid-session-wait");
                waiter.setDaemon(true);
                waiter.start();
                return true;
            } catch (IOException e) {
                if (gpu != null) gpu.stop();
                appendLog("[uDroid] Failed to start session: " + e.getMessage());
                return false;
            }
        }
    }

    static int runInRootfs(Context c, String distroId, String command, boolean rewrite, LogSink log) throws IOException {
        File tmp = tmpDir(c, distroId);
        File root = rootfsDir(c, distroId);
        String shell = new File(root, "bin/bash").exists() ? "/bin/bash" : "/bin/sh";
        List<String> cmd = new ArrayList<>();
        cmd.add(binaryPath(c));
        cmd.add("-u");
        cmd.add("-l");
        if (rewrite) cmd.add("-R");
        cmd.add("--shared-proc");
        cmd.add("-w");
        cmd.add("/root");
        cmd.add("-E"); cmd.add("PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin");
        cmd.add("-E"); cmd.add("HOME=/root");
        cmd.add("-E"); cmd.add("USER=root");
        cmd.add("-E"); cmd.add("DEBIAN_FRONTEND=noninteractive");
        cmd.add("-E"); cmd.add("DISPLAY=:1");
        cmd.add("-E"); cmd.add("LANG=C.UTF-8");
        cmd.add(root.getPath());
        cmd.add(shell);
        cmd.add("-c");
        cmd.add(command);

        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.environment().put("TMPDIR", tmp.getPath());
        pb.redirectErrorStream(true);
        Process p = pb.start();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
            String line;
            while ((line = br.readLine()) != null) {
                appendLog(line);
                if (log != null) log.onLogLine(line);
            }
        }
        try {
            return p.waitFor();
        } catch (InterruptedException e) {
            p.destroyForcibly();
            Thread.currentThread().interrupt();
            return -1;
        }
    }

    private static boolean readable(String path) {
        try (java.io.FileInputStream in = new java.io.FileInputStream(path)) {
            in.read();
            return true;
        } catch (IOException | SecurityException ignored) {
            return false;
        }
    }

    private static boolean guestDirectory(File root, String path) {
        File dir = new File(root, path);
        try {
            if (!dir.getCanonicalFile().equals(new File(root.getCanonicalFile(), path))) return false;
            return dir.isDirectory() || dir.mkdirs() || dir.isDirectory();
        } catch (IOException | SecurityException ignored) {
            return false;
        }
    }

    // GNOME System Monitor and libgtop abort if Android refuses these opens.
    // Supply an empty, read-only stream only for unavailable optional counters.
    private static void addMonitorFiles(List<String> cmd, File root) {
        if (new File(root, "usr/bin/gnome-system-monitor").isFile()) {
            guestDirectory(root, "sys/dev/block");
            for (String file : new String[]{"/proc/cgroups", "/proc/vmstat", "/proc/diskstats"}) {
                if (!readable(file)) {
                    // Each mount needs its own inode. Binding /dev/null read-only
                    // also makes ordinary shell redirections fail in chroot-ng.
                    File empty = new File(root.getParentFile(), ".empty-" + new File(file).getName());
                    try {
                        if (!empty.getCanonicalFile().equals(new File(root.getParentFile().getCanonicalFile(),
                                empty.getName()))) continue;
                        if (!empty.createNewFile() && (!empty.isFile() || empty.length() != 0)) continue;
                        cmd.add("-b");
                        cmd.add(empty.getPath() + ":" + file + ":ro");
                    } catch (IOException | SecurityException e) {
                        appendLog("[uDroid] Monitor counter unavailable " + file);
                    }
                }
            }
        }
        // Expose only individual readable counters.
        for (String file : new String[]{"/sys/kernel/gpu/gpu_busy", "/sys/kernel/gpu/gpu_clock",
                "/sys/devices/system/cpu/possible", "/sys/devices/system/cpu/present",
                "/sys/devices/system/cpu/online"}) {
            if (!readable(file)) continue;
            if (!guestDirectory(root, file.substring(1, file.lastIndexOf('/')))) continue;
            cmd.add("-b");
            cmd.add(file + ":" + file + ":ro");
        }
    }

    static int runAsSessionUser(Context c, String distroId, String command, boolean rewrite) throws IOException {
        File tmp = tmpDir(c, distroId);
        File root = rootfsDir(c, distroId);
        String shell = new File(root, "bin/bash").exists() ? "/bin/bash" : "/bin/sh";
        boolean hasNormalUser = new File(root, "home/ubuntu").exists();
        String guestUser = hasNormalUser ? "ubuntu" : "root";
        String guestHome = hasNormalUser ? "/home/ubuntu" : "/root";
        List<String> cmd = new ArrayList<>();
        cmd.add(binaryPath(c));
        if (hasNormalUser) {
            cmd.add("--fake-id=1000:1000");
            cmd.add("--setuid-root");
            cmd.add("--setgid-root");
        } else {
            cmd.add("-u");
        }
        cmd.add("-l");
        if (rewrite) cmd.add("-R");
        cmd.add("--shared-proc");
        addMonitorFiles(cmd, root);
        cmd.add("-w");
        cmd.add(guestHome);
        cmd.add("-E"); cmd.add("PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin");
        cmd.add("-E"); cmd.add("HOME=" + guestHome);
        cmd.add("-E"); cmd.add("USER=" + guestUser);
        cmd.add("-E"); cmd.add("XDG_RUNTIME_DIR=/tmp/runtime-" + guestUser);
        cmd.add("-E"); cmd.add("DISPLAY=:1");
        cmd.add("-E"); cmd.add("LANG=zh_CN.UTF-8");
        cmd.add("-E"); cmd.add("DBUS_SYSTEM_BUS_ADDRESS=unix:path=/tmp/dbus-sys/system_bus_socket");
        cmd.add(root.getPath());
        cmd.add(shell);
        cmd.add("-c");
        cmd.add(command);

        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.environment().put("TMPDIR", tmp.getPath());
        pb.redirectErrorStream(true);
        Process p = pb.start();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
            while (br.readLine() != null) { /* drain */ }
        }
        try {
            return p.waitFor();
        } catch (InterruptedException e) {
            p.destroyForcibly();
            Thread.currentThread().interrupt();
            return -1;
        }
    }

    static void syncClipboardBlocking(Context c, String distroId, String text) {
        if (text == null || text.isEmpty() || distroId == null) return;
        try {
            File clip = new File(rootfsDir(c, distroId), "tmp/.udroid_clip");
            writeFileQuiet(clip, text, 0644);
            runAsSessionUser(c, distroId,
                    "if [ -S \"$XDG_RUNTIME_DIR/wayland-0\" ] && command -v wl-copy >/dev/null 2>&1; then "
                            + "WAYLAND_DISPLAY=wayland-0 wl-copy < /tmp/.udroid_clip >/dev/null 2>&1 & "
                            + "fi; "
                            + "if command -v xclip >/dev/null 2>&1; then "
                            + "DISPLAY=:1 xclip -selection clipboard -i /tmp/.udroid_clip >/dev/null 2>&1 & "
                            + "DISPLAY=:1 xclip -selection primary -i /tmp/.udroid_clip >/dev/null 2>&1 & "
                            + "fi; sleep 0.05",
                    true);
        } catch (IOException ignored) {
        }
    }

    static void syncClipboardToX11Async(Context c, String distroId, String text) {
        if (text == null || text.isEmpty() || distroId == null) return;
        new Thread(() -> syncClipboardBlocking(c, distroId, text), "udroid-clip").start();
    }

    static void toggleAnimations(Context context, String distroId) {
        Context app = context.getApplicationContext();
        new Thread(() -> {
            int result = -1;
            try {
                result = runAsSessionUser(app, distroId,
                        "export DBUS_SESSION_BUS_ADDRESS=$(cat /tmp/.udroid_dbus_addr); "
                                + "key='org.gnome.desktop.interface enable-animations'; "
                                + "prev=$(gsettings get $key) || exit 1; "
                                + "if [ \"$prev\" = true ]; then gsettings set $key false && exit 2; "
                                + "else gsettings set $key true && exit 0; fi; exit 1", true);
            } catch (IOException ignored) {}
            String msg = result == 0 ? "GNOME 窗口动画已开启" : result == 2
                    ? "GNOME 窗口动画已关闭" : "无法切换动画，请在 Ubuntu 设置中调整";
            new android.os.Handler(android.os.Looper.getMainLooper()).post(() ->
                    android.widget.Toast.makeText(app, msg, android.widget.Toast.LENGTH_SHORT).show());
        }, "udroid-animations").start();
    }

    static void openTerminalAsync(Context c, String distroId) {
        if (distroId == null) return;
        new Thread(() -> {
            try {
                GpuBridge gpu = sessionGpu;
                String launcher = gpu != null && gpu.isReady() ? "udroid-gpu --zink " : "";
                runAsSessionUser(c, distroId,
                        "if [ -f /tmp/.udroid_dbus_addr ]; then export DBUS_SESSION_BUS_ADDRESS=$(cat /tmp/.udroid_dbus_addr); fi; "
                                + "if [ -S \"$XDG_RUNTIME_DIR/wayland-0\" ]; then export WAYLAND_DISPLAY=wayland-0 GDK_BACKEND=wayland,x11; fi; "
                                + "for t in gnome-terminal kgx xterm; do "
                                + "if command -v $t >/dev/null 2>&1; then "
                                + "nohup " + launcher + "$t >/dev/null 2>&1 & break; fi; done",
                        true);
            } catch (IOException e) {
                appendLog("[uDroid] Failed to launch terminal: " + e.getMessage());
            }
        }, "udroid-term").start();
    }

    static boolean stopAll(Context app) {
        synchronized (LOCK) {
            Process leader = sessionProcess;
            sessionProcess = null;
            activeDistroId = null;
            activeUsesDirectBridge = false;
            GpuBridge gpu = sessionGpu;
            sessionGpu = null;
            if (leader != null && leader.isAlive()) leader.destroy();
            boolean done = DesktopSession.reap(app);
            if (gpu != null) gpu.stop();
            if (leader != null && leader.isAlive()) leader.destroyForcibly();
            appendLog("[uDroid] Ubuntu shutdown " + (done ? "complete" : "incomplete"));
            return done;
        }
    }

    static void writeFileQuiet(File f, String content, int mode) {
        try {
            File p = f.getParentFile();
            if (p != null && !p.exists()) p.mkdirs();
            try (FileOutputStream fos = new FileOutputStream(f)) {
                fos.write(content.getBytes(StandardCharsets.UTF_8));
            }
            Os.chmod(f.getPath(), mode);
        } catch (Throwable e) {
            Log.w(UdroidApp.TAG, "writeFileQuiet failed: " + f, e);
        }
    }
}
