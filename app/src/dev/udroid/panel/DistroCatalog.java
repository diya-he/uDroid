// SPDX-License-Identifier: GPL-3.0-or-later
package dev.udroid.panel;

/** The existing ID is also the data directory and preference key on upgrades. */
final class DistroCatalog {
    static final String MIRROR_TUNA = "tuna";
    static final String MIRROR_USTC = "ustc";
    static final String MIRROR_OFFICIAL = "official";

    static final class Distro {
        final String id = "ubuntu-26.04";
        final String name = "Ubuntu 26.04 LTS";
        final String version = "Resolute Raccoon";
        final String desktopLabel = "GNOME 50";
        final String emblem = "U";
        final int brandColor = 0xFFE95420;
        final String releaseCodename = "resolute";
        final String directFilename = "ubuntu-base-26.04.1-base-arm64.tar.gz";
    }

    static final Distro UBUNTU = new Distro();

    private DistroCatalog() {}

    static String mirrorDisplayName(String mirror) {
        if (MIRROR_USTC.equals(mirror)) return "中科大 USTC";
        if (MIRROR_OFFICIAL.equals(mirror)) return "官方源";
        return "清华 TUNA";
    }

    static String resolveRootfsUrl(Distro d, String mirror) {
        String base = MIRROR_USTC.equals(mirror) ? "https://mirrors.ustc.edu.cn/ubuntu-cdimage/"
                : MIRROR_OFFICIAL.equals(mirror) ? "https://cdimage.ubuntu.com/"
                : "https://mirrors.tuna.tsinghua.edu.cn/ubuntu-cdimage/";
        return base + "ubuntu-base/releases/" + d.releaseCodename + "/release/" + d.directFilename;
    }
}
