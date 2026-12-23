// SPDX-License-Identifier: GPL-3.0-or-later

package dev.udroid.panel;

import android.content.Context;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * Multi-distro on-device installer supporting Ubuntu (GNOME), Debian (GNOME),
 * Fedora (GNOME), Kali (XFCE4), and Alpine (XFCE4) directly from mirror repositories.
 */
final class UbuntuInstaller {
    interface Callback {
        void onPhase(String title, int percent);
        void onLog(String line);
        void onDone();
        void onError(String message);
    }

    private UbuntuInstaller() {}

    static void install(Context context, DistroCatalog.Distro distro, String mirror, Callback cb) {
        try {
            File base = UbuntuRuntime.distroDir(context, distro.id);
            if (!base.exists()) base.mkdirs();
            File rootfs = UbuntuRuntime.rootfsDir(context, distro.id);

            cb.onPhase("正在从 " + DistroCatalog.mirrorDisplayName(mirror) + " 解析镜像地址...", 2);
            String url = DistroCatalog.resolveRootfsUrl(distro, mirror);
            String ext = url.endsWith(".tar.xz") ? ".tar.xz" : ".tar.gz";
            File archive = new File(base, "rootfs" + ext);

            if (archive.exists() && archive.length() > 3_000_000L) {
                cb.onPhase("复用本地已下载镜像...", 16);
                cb.onLog("Reusing cached archive: " + archive.getName());
            } else {
                cb.onPhase("正在下载 " + distro.name + " 基础镜像...", 4);
                cb.onLog("GET " + url);
                downloadFile(url, archive, (done, total) -> {
                    int pct = total > 0 ? (int) (4 + (done * 18L) / total) : 12;
                    cb.onPhase(String.format("正在下载镜像 %.1f / %.1f MB...",
                            done / 1048576.0, total > 0 ? total / 1048576.0 : 35.0), pct);
                });
            }

            cb.onPhase("正在解压 " + distro.name + " 根文件系统...", 24);
            if (!new File(rootfs, "bin/sh").exists() && !new File(rootfs, "bin/bash").exists()) {
                TarExtractor.extract(archive, rootfs, (count, path) -> {
                    cb.onPhase("正在解压 (" + count + " 文件): " + path, Math.min(38, 24 + count / 450));
                });
            } else {
                cb.onLog("Rootfs already extracted, continuing package setup.");
            }

            // Prepare live Android network/VPN DNS bridge and /tmp
            NetworkBridge.start(context.getApplicationContext(), distro.id);
            File guestTmp = new File(rootfs, "tmp");
            if (!guestTmp.exists()) guestTmp.mkdirs();
            try { android.system.Os.chmod(guestTmp.getPath(), 01777); } catch (Throwable ignored) {}

            switch (distro.family) {
                case UBUNTU:
                    provisionUbuntu(context, distro, mirror, cb);
                    break;
                case DEBIAN:
                    provisionDebian(context, distro, mirror, cb);
                    break;
                case KALI:
                    provisionKali(context, distro, mirror, cb);
                    break;
                case FEDORA:
                    provisionFedora(context, distro, mirror, cb);
                    break;
                case ALPINE:
                    provisionAlpine(context, distro, mirror, cb);
                    break;
                default:
                    throw new IOException("Unsupported distro family: " + distro.family);
            }

            UbuntuRuntime.installSessionScript(context, distro.id);
            UbuntuRuntime.writeFileQuiet(UbuntuRuntime.installedMarker(context, distro.id),
                    distro.id + "\n", 0644);
            archive.delete();

            cb.onPhase(distro.name + " 完整桌面安装完成！", 100);
            cb.onDone();
        } catch (Throwable e) {
            cb.onError(e.getMessage() != null ? e.getMessage() : e.toString());
        }
    }

    private static void provisionUbuntu(Context c, DistroCatalog.Distro d, String mirror, Callback cb) throws IOException {
        File rootfs = UbuntuRuntime.rootfsDir(c, d.id);
        String aptUri;
        if (DistroCatalog.MIRROR_USTC.equals(mirror)) {
            aptUri = "http://mirrors.ustc.edu.cn/ubuntu-ports";
        } else if (DistroCatalog.MIRROR_OFFICIAL.equals(mirror)) {
            aptUri = "http://ports.ubuntu.com/ubuntu-ports";
        } else {
            aptUri = "http://mirrors.tuna.tsinghua.edu.cn/ubuntu-ports";
        }
        String suite = d.releaseCodename;
        String sources = "Types: deb\n"
                + "URIs: " + aptUri + "\n"
                + "Suites: " + suite + " " + suite + "-updates " + suite + "-backports " + suite + "-security\n"
                + "Components: main universe restricted multiverse\n"
                + "Signed-By: /usr/share/keyrings/ubuntu-archive-keyring.gpg\n";
        UbuntuRuntime.writeFileQuiet(new File(rootfs, "etc/apt/sources.list.d/ubuntu.sources"), sources, 0644);
        UbuntuRuntime.writeFileQuiet(new File(rootfs, "etc/apt/apt.conf.d/99udroid"),
                "APT::Sandbox::User \"root\";\nAcquire::Retries \"3\";\n", 0644);

        cb.onPhase("正在更新 Ubuntu 软件源...", 42);
        runChecked(c, d.id, "mkdir -p /usr/share/qt5; dpkg --configure -a || true; apt-get update", cb);

        cb.onPhase("正在安装显示服务、PipeWire 与中文环境...", 52);
        runChecked(c, d.id,
                "apt-get install -y --no-install-recommends ca-certificates locales sudo dbus-x11 "
                        + "x11-xserver-utils x11-xkb-utils x11-utils xauth xkb-data xfonts-base "
                        + "tigervnc-standalone-server tigervnc-tools pulseaudio pipewire pipewire-bin wireplumber "
                        + "weston xwayland libgl1-mesa-dri libglx-mesa0 mesa-utils xclip wl-clipboard "
                        + "ibus ibus-libpinyin ibus-gtk3 ibus-gtk4 "
                        + "fonts-noto-cjk fonts-noto-color-emoji fonts-ubuntu", cb);

        cb.onPhase("正在安装完整 Ubuntu GNOME 桌面与核心套件...", 68);
        runChecked(c, d.id,
                "mkdir -p /usr/share/qt5; "
                        + "apt-get install -y --no-install-recommends ubuntu-session gnome-shell gnome-session "
                        + "gnome-shell-extension-ubuntu-dock gnome-shell-extension-desktop-icons-ng "
                        + "gnome-shell-extension-appindicator gnome-settings-daemon "
                        + "gnome-control-center nautilus gnome-terminal gnome-text-editor "
                        + "gnome-system-monitor gnome-calculator gnome-tweaks eog evince "
                        + "xdg-desktop-portal xdg-desktop-portal-gtk gnupg gpg "
                        + "yaru-theme-gnome-shell yaru-theme-gtk yaru-theme-icon yaru-theme-sound "
                        + "language-pack-zh-hans language-pack-gnome-zh-hans "
                        + "ubuntu-wallpapers curl wget git nano vim python3 htop; "
                        + "apt-get install -y --no-install-recommends mutter-dev-bin 2>/dev/null || true; "
                        + "dpkg --configure -a",
                cb);

        cb.onPhase("正在安装 Chromium (Chrome 内核) 与 VS Code...", 82);
        String appsCmd = "set -e\n"
                + "# 1. Non-snap ARM64 Chromium (Chrome engine) via xtradeb PPA\n"
                + "mkdir -p /etc/apt/keyrings /etc/chromium.d\n"
                + "echo 'deb [trusted=yes] https://ppa.launchpadcontent.net/xtradeb/apps/ubuntu " + suite + " main' > /etc/apt/sources.list.d/xtradeb-chromium.list\n"
                + "apt-get update && apt-get install -y --no-install-recommends chromium chromium-l10n || true\n"
                + "# 2. Official Microsoft VS Code ARM64\n"
                + "curl -fsSL 'https://code.visualstudio.com/sha/download?build=stable&os=linux-deb-arm64' -o /tmp/vscode-arm64.deb && (\n"
                + "  apt-get install -y --no-install-recommends /tmp/vscode-arm64.deb || apt-get install -f -y --no-install-recommends\n"
                + "  rm -f /tmp/vscode-arm64.deb\n"
                + ") || true\n";
        UbuntuRuntime.runInRootfs(c, d.id, appsCmd, true, cb::onLog);

        cb.onPhase("正在配置中文语言、用户与 GNOME 桌面预设...", 94);
        runChecked(c, d.id,
                "sed -i 's/^# *zh_CN.UTF-8/zh_CN.UTF-8/' /etc/locale.gen; "
                        + "sed -i 's/^# *en_US.UTF-8/en_US.UTF-8/' /etc/locale.gen; "
                        + "locale-gen; update-locale LANG=zh_CN.UTF-8; "
                        + "if ! id -u ubuntu >/dev/null 2>&1; then groupadd -g 1000 ubuntu 2>/dev/null || true; useradd -m -u 1000 -g 1000 -s /bin/bash ubuntu 2>/dev/null || true; fi; "
                        + "mkdir -p /etc/sudoers.d /home/ubuntu/Desktop /home/ubuntu/AndroidShared; "
                        + "echo 'ubuntu ALL=(ALL) NOPASSWD:ALL' > /etc/sudoers.d/99-ubuntu-nopasswd; "
                        + "chmod 440 /etc/sudoers.d/99-ubuntu-nopasswd; "
                        + "chmod 755 /home/ubuntu/Desktop; "
                        + "chown -R 1000:1000 /home/ubuntu 2>/dev/null || true; "
                        + "apt-get clean", cb);
    }

    private static void provisionDebian(Context c, DistroCatalog.Distro d, String mirror, Callback cb) throws IOException {
        File rootfs = UbuntuRuntime.rootfsDir(c, d.id);
        String host = DistroCatalog.MIRROR_USTC.equals(mirror) ? "mirrors.ustc.edu.cn"
                : DistroCatalog.MIRROR_OFFICIAL.equals(mirror) ? "deb.debian.org"
                : "mirrors.tuna.tsinghua.edu.cn";
        String list = "deb http://" + host + "/debian " + d.releaseCodename + " main contrib non-free non-free-firmware\n"
                + "deb http://" + host + "/debian " + d.releaseCodename + "-updates main contrib non-free non-free-firmware\n";
        UbuntuRuntime.writeFileQuiet(new File(rootfs, "etc/apt/sources.list"), list, 0644);
        UbuntuRuntime.writeFileQuiet(new File(rootfs, "etc/apt/apt.conf.d/99udroid"),
                "APT::Sandbox::User \"root\";\nAcquire::Retries \"3\";\n", 0644);

        cb.onPhase("正在更新 Debian 软件源...", 42);
        runChecked(c, d.id, "apt-get update", cb);

        cb.onPhase("正在安装 Debian 13 完整 GNOME 桌面、Chromium 与 VS Code...", 62);
        runChecked(c, d.id,
                "apt-get install -y --no-install-recommends ca-certificates locales sudo dbus-x11 "
                        + "tigervnc-standalone-server tigervnc-tools x11-xserver-utils x11-xkb-utils "
                        + "xkb-data xfonts-base pulseaudio pipewire pipewire-bin wireplumber "
                        + "weston xwayland libgl1-mesa-dri libglx-mesa0 "
                        + "gnome-core gnome-shell gnome-settings-daemon gnome-control-center nautilus "
                        + "gnome-terminal gnome-text-editor fonts-noto-cjk xclip wl-clipboard "
                        + "ibus ibus-libpinyin ibus-gtk3 ibus-gtk4 chromium chromium-l10n curl git vim python3; "
                        + "curl -fsSL 'https://code.visualstudio.com/sha/download?build=stable&os=linux-deb-arm64' -o /tmp/vscode-arm64.deb && ("
                        + "apt-get install -y --no-install-recommends /tmp/vscode-arm64.deb || apt-get install -f -y --no-install-recommends; rm -f /tmp/vscode-arm64.deb) || true", cb);

        cb.onPhase("正在配置中文语言环境...", 92);
        runChecked(c, d.id,
                "sed -i 's/^# *zh_CN.UTF-8/zh_CN.UTF-8/' /etc/locale.gen; "
                        + "sed -i 's/^# *en_US.UTF-8/en_US.UTF-8/' /etc/locale.gen; "
                        + "locale-gen; apt-get clean", cb);
    }

    private static void provisionKali(Context c, DistroCatalog.Distro d, String mirror, Callback cb) throws IOException {
        File rootfs = UbuntuRuntime.rootfsDir(c, d.id);
        String host = DistroCatalog.MIRROR_USTC.equals(mirror) ? "mirrors.ustc.edu.cn"
                : DistroCatalog.MIRROR_OFFICIAL.equals(mirror) ? "http.kali.org"
                : "mirrors.tuna.tsinghua.edu.cn";
        String list = "deb http://" + host + "/kali kali-rolling main contrib non-free non-free-firmware\n";
        UbuntuRuntime.writeFileQuiet(new File(rootfs, "etc/apt/sources.list"), list, 0644);
        UbuntuRuntime.writeFileQuiet(new File(rootfs, "etc/apt/apt.conf.d/99udroid"),
                "APT::Sandbox::User \"root\";\nAcquire::Retries \"3\";\n", 0644);

        cb.onPhase("正在更新 Kali 软件源...", 42);
        runChecked(c, d.id, "apt-get update", cb);

        cb.onPhase("正在安装 Kali 完整 XFCE4 桌面...", 64);
        runChecked(c, d.id,
                "apt-get install -y --no-install-recommends ca-certificates locales sudo dbus-x11 "
                        + "tigervnc-standalone-server x11-xserver-utils x11-xkb-utils pulseaudio "
                        + "kali-desktop-xfce xfce4-terminal fonts-noto-cjk xclip curl git vim python3 && apt-get clean", cb);
    }

    private static void provisionFedora(Context c, DistroCatalog.Distro d, String mirror, Callback cb) throws IOException {
        cb.onPhase("正在安装 Fedora Workstation 完整 GNOME 桌面...", 55);
        runChecked(c, d.id,
                "dnf -y install --setopt=install_weak_deps=False "
                        + "tigervnc-server dbus-x11 weston xorg-x11-server-Xwayland mesa-dri-drivers "
                        + "gnome-shell gnome-session gnome-settings-daemon gnome-control-center "
                        + "nautilus gnome-terminal gnome-text-editor pulseaudio pulseaudio-utils "
                        + "google-noto-sans-cjk-ttc-fonts xclip git vim python3 && dnf clean all", cb);
    }

    private static void provisionAlpine(Context c, DistroCatalog.Distro d, String mirror, Callback cb) throws IOException {
        File rootfs = UbuntuRuntime.rootfsDir(c, d.id);
        String host = DistroCatalog.MIRROR_USTC.equals(mirror) ? "mirrors.ustc.edu.cn"
                : DistroCatalog.MIRROR_OFFICIAL.equals(mirror) ? "dl-cdn.alpinelinux.org"
                : "mirrors.tuna.tsinghua.edu.cn";
        String repos = "http://" + host + "/alpine/latest-stable/main\n"
                + "http://" + host + "/alpine/latest-stable/community\n";
        UbuntuRuntime.writeFileQuiet(new File(rootfs, "etc/apk/repositories"), repos, 0644);

        cb.onPhase("正在安装 Alpine 完整 XFCE4 桌面...", 55);
        runChecked(c, d.id,
                "apk update && apk add --no-cache bash dbus dbus-x11 tigervnc xfce4 xfce4-terminal "
                        + "xfce4-screenshooter mousepad thunar pulseaudio pulseaudio-utils "
                        + "font-noto-cjk xclip curl git vim python3", cb);
    }

    private static void runChecked(Context c, String distroId, String cmd, Callback cb) throws IOException {
        int rc = UbuntuRuntime.runInRootfs(c, distroId, cmd, true, cb::onLog);
        if (rc != 0) throw new IOException("Command exited with code " + rc);
    }

    private interface DownloadProgress {
        void onProgress(long done, long total);
    }

    private static void downloadFile(String urlStr, File dst, DownloadProgress progress) throws IOException {
        File tmp = new File(dst.getParentFile(), dst.getName() + ".part");
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(30000);
        conn.setInstanceFollowRedirects(true);
        int code = conn.getResponseCode();
        if (code != 200) throw new IOException("HTTP " + code + " downloading " + urlStr);
        long total = conn.getContentLengthLong();
        long done = 0;
        long lastNotify = 0;
        byte[] buf = new byte[65536];
        try (InputStream in = new BufferedInputStream(conn.getInputStream(), 65536);
             FileOutputStream fos = new FileOutputStream(tmp)) {
            int n;
            while ((n = in.read(buf)) >= 0) {
                fos.write(buf, 0, n);
                done += n;
                long now = System.currentTimeMillis();
                if (now - lastNotify > 250) {
                    lastNotify = now;
                    progress.onProgress(done, total);
                }
            }
        } finally {
            conn.disconnect();
        }
        if (dst.exists()) dst.delete();
        if (!tmp.renameTo(dst)) throw new IOException("Failed to rename downloaded file");
    }
}
