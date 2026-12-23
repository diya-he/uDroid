// SPDX-License-Identifier: GPL-3.0-or-later

package dev.udroid.panel;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;

/**
 * Registry of ARM64 Linux distributions with full desktop environments and mirror URLs.
 */
final class DistroCatalog {
    static final String MIRROR_TUNA = "tuna";
    static final String MIRROR_USTC = "ustc";
    static final String MIRROR_OFFICIAL = "official";

    enum Family {
        UBUNTU, DEBIAN, KALI, FEDORA, ARCH, ALPINE
    }

    static final class Distro {
        final String id;
        final String name;
        final String version;
        final String badge;
        final String desktopLabel;
        final String description;
        final String emblem;
        final int brandColor;
        final Family family;
        final String defaultDesktop; // "gnome" | "kde" | "xfce"
        final String releaseCodename; // e.g., "resolute", "noble", "trixie", "44"
        final String lxcProduct;      // non-null for LXC SimpleStreams (.tar.xz)
        final String directFilename;  // non-null for direct ubuntu-base / alpine (.tar.gz)

        Distro(String id, String name, String version, String badge, String desktopLabel,
               String description, String emblem, int brandColor, Family family,
               String defaultDesktop, String releaseCodename, String lxcProduct, String directFilename) {
            this.id = id;
            this.name = name;
            this.version = version;
            this.badge = badge;
            this.desktopLabel = desktopLabel;
            this.description = description;
            this.emblem = emblem;
            this.brandColor = brandColor;
            this.family = family;
            this.defaultDesktop = defaultDesktop;
            this.releaseCodename = releaseCodename;
            this.lxcProduct = lxcProduct;
            this.directFilename = directFilename;
        }
    }

    static final List<Distro> ALL = Arrays.asList(
            new Distro(
                    "ubuntu-26.04",
                    "Ubuntu 26.04 LTS",
                    "Resolute Raccoon · 最新版",
                    "最新 LTS",
                    "完整 GNOME 桌面",
                    "最新长期支持版，搭载完整 Ubuntu GNOME 桌面、中文环境、浏览器与开发套件。",
                    "U", 0xFFE95420, Family.UBUNTU, "gnome", "resolute",
                    null, "ubuntu-base-26.04.1-base-arm64.tar.gz"
            ),
            new Distro(
                    "ubuntu-24.04",
                    "Ubuntu 24.04 LTS",
                    "Noble Numbat · 稳定推荐",
                    "经典稳定",
                    "完整 GNOME 46 桌面",
                    "原生 X11 GNOME 46 完整桌面，含 Ubuntu Dock、设置中心、Nautilus 文件与中文支持。",
                    "U", 0xFFD94A1E, Family.UBUNTU, "gnome", "noble",
                    null, "ubuntu-base-24.04.5-base-arm64.tar.gz"
            ),
            new Distro(
                    "debian-13",
                    "Debian 13",
                    "Trixie · 稳定版",
                    "纯净稳定",
                    "完整 GNOME 桌面",
                    "纯净稳定的 Debian 13 ARM64，预装完整 GNOME 桌面与常用开发/办公软件。",
                    "D", 0xFFA80030, Family.DEBIAN, "gnome", "trixie",
                    "debian:trixie:arm64:default", null
            ),
            new Distro(
                    "fedora-44",
                    "Fedora 44",
                    "Workstation · 前沿桌面",
                    "前沿尝鲜",
                    "完整 GNOME 桌面",
                    "紧跟上游的 Fedora Workstation，搭配原生 GNOME 桌面与 DNF 软件生态。",
                    "F", 0xFF3C6EB4, Family.FEDORA, "gnome", "44",
                    "fedora:44:arm64:default", null
            ),
            new Distro(
                    "kali-rolling",
                    "Kali Linux",
                    "Rolling · 安全研究",
                    "安全渗透",
                    "完整 XFCE4 桌面",
                    "官方 Kali ARM64 滚动发行版，搭载完整 Kali XFCE 桌面与基础网络工具。",
                    "K", 0xFF2672EC, Family.KALI, "xfce", "kali-rolling",
                    "kali:current:arm64:default", null
            ),
            new Distro(
                    "alpine-3.25",
                    "Alpine Linux 3.25",
                    "Edge/Stable · 极速轻量",
                    "极速轻量",
                    "完整 XFCE4 桌面",
                    "体积最小、启动最快的 musl Linux，配备完整 XFCE4 桌面与浏览器。",
                    "A", 0xFF0D597F, Family.ALPINE, "xfce", "v3.25",
                    null, "alpine-minirootfs-3.25.1-aarch64.tar.gz"
            )
    );

    private DistroCatalog() {}

    static Distro byId(String id) {
        if (id != null) {
            for (Distro d : ALL) {
                if (d.id.equals(id)) return d;
            }
        }
        return ALL.get(0);
    }

    static String mirrorDisplayName(String mirror) {
        if (MIRROR_USTC.equals(mirror)) return "中科大 USTC";
        if (MIRROR_OFFICIAL.equals(mirror)) return "官方源";
        return "清华 TUNA";
    }

    static String resolveRootfsUrl(Distro d, String mirror) throws IOException {
        if (d.family == Family.UBUNTU && d.directFilename != null) {
            String rel = d.releaseCodename;
            if (MIRROR_USTC.equals(mirror)) {
                return "https://mirrors.ustc.edu.cn/ubuntu-cdimage/ubuntu-base/releases/" + rel + "/release/" + d.directFilename;
            }
            if (MIRROR_OFFICIAL.equals(mirror)) {
                return "https://cdimage.ubuntu.com/ubuntu-base/releases/" + rel + "/release/" + d.directFilename;
            }
            return "https://mirrors.tuna.tsinghua.edu.cn/ubuntu-cdimage/ubuntu-base/releases/" + rel + "/release/" + d.directFilename;
        }
        if (d.family == Family.ALPINE && d.directFilename != null) {
            if (MIRROR_USTC.equals(mirror)) {
                return "https://mirrors.ustc.edu.cn/alpine/latest-stable/releases/aarch64/" + d.directFilename;
            }
            if (MIRROR_OFFICIAL.equals(mirror)) {
                return "https://dl-cdn.alpinelinux.org/alpine/latest-stable/releases/aarch64/" + d.directFilename;
            }
            return "https://mirrors.tuna.tsinghua.edu.cn/alpine/latest-stable/releases/aarch64/" + d.directFilename;
        }
        if (d.lxcProduct != null) {
            // USTC does not mirror lxc-images; use Tsinghua TUNA for China mirrors and linuxcontainers.org for official.
            String base = MIRROR_OFFICIAL.equals(mirror)
                    ? "https://images.linuxcontainers.org/"
                    : "https://mirrors.tuna.tsinghua.edu.cn/lxc-images/";
            return resolveLxcTarXzUrl(base, d.lxcProduct);
        }
        throw new IOException("No download URL configured for " + d.id);
    }

    private static String resolveLxcTarXzUrl(String baseUrl, String productKey) throws IOException {
        String indexUrl = baseUrl + "streams/v1/images.json";
        HttpURLConnection conn = (HttpURLConnection) new URL(indexUrl).openConnection();
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(25000);
        conn.setInstanceFollowRedirects(true);
        int code = conn.getResponseCode();
        if (code != 200) {
            throw new IOException("HTTP " + code + " fetching LXC index: " + indexUrl);
        }
        StringBuilder sb = new StringBuilder();
        try (BufferedReader br = new BufferedReader(
                new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
            char[] buf = new char[16384];
            int n;
            while ((n = br.read(buf)) >= 0) sb.append(buf, 0, n);
        } finally {
            conn.disconnect();
        }
        try {
            JSONObject root = new JSONObject(sb.toString());
            JSONObject products = root.getJSONObject("products");
            JSONObject product = products.optJSONObject(productKey);
            if (product == null) {
                throw new IOException("LXC product not found: " + productKey);
            }
            JSONObject versions = product.getJSONObject("versions");
            String latestVer = null;
            Iterator<String> keys = versions.keys();
            while (keys.hasNext()) {
                String k = keys.next();
                if (latestVer == null || k.compareTo(latestVer) > 0) {
                    latestVer = k;
                }
            }
            if (latestVer == null) throw new IOException("No versions for " + productKey);
            JSONObject items = versions.getJSONObject(latestVer).getJSONObject("items");
            JSONObject item = items.optJSONObject("root.tar.xz");
            if (item == null) item = items.optJSONObject("rootfs.tar.xz");
            if (item == null) throw new IOException("No root.tar.xz item for " + productKey);
            String path = item.getString("path");
            return baseUrl + path;
        } catch (org.json.JSONException e) {
            throw new IOException("Failed to parse LXC streams JSON", e);
        }
    }
}
