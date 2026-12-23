// SPDX-License-Identifier: GPL-3.0-or-later

package dev.udroid.panel;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.ProxyInfo;

import java.io.File;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Keeps Linux guest networking seamlessly bridged with Android's active network and VPN
 * (v2rayNG, Clash, WireGuard, etc.):
 * - Live /etc/resolv.conf updates when VPN/Wi-Fi/Cellular changes (prioritizing VPN DNS)
 * - Smart /etc/gai.conf (prefers IPv4 when an IPv4-only VPN is active so IPv6 never bypasses tun0)
 * - Syncs Android HTTP proxy (if configured) to /etc/profile.d/udroid-proxy.sh
 */
final class NetworkBridge {
    private static ConnectivityManager.NetworkCallback activeCallback;
    private static volatile String watchedDistroId;
    private static volatile String lastSummary = "未同步";

    private NetworkBridge() {}

    static synchronized void start(Context context, String distroId) {
        stop(context);
        watchedDistroId = distroId;
        syncNow(context, distroId);

        ConnectivityManager cm = context.getSystemService(ConnectivityManager.class);
        if (cm == null) return;

        ConnectivityManager.NetworkCallback cb = new ConnectivityManager.NetworkCallback() {
            @Override
            public void onAvailable(Network network) {
                syncNow(context.getApplicationContext(), watchedDistroId);
            }

            @Override
            public void onLost(Network network) {
                syncNow(context.getApplicationContext(), watchedDistroId);
            }

            @Override
            public void onLinkPropertiesChanged(Network network, LinkProperties lp) {
                syncNow(context.getApplicationContext(), watchedDistroId);
            }

            @Override
            public void onCapabilitiesChanged(Network network, NetworkCapabilities nc) {
                syncNow(context.getApplicationContext(), watchedDistroId);
            }
        };
        try {
            NetworkRequest req = new NetworkRequest.Builder()
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                    .build();
            cm.registerNetworkCallback(req, cb);
            activeCallback = cb;
        } catch (Throwable e) {
            UbuntuRuntime.appendLog("[uDroidNet] NetworkCallback registration skipped: " + e.getMessage());
        }
    }

    static synchronized void stop(Context context) {
        if (activeCallback != null) {
            try {
                ConnectivityManager cm = context.getSystemService(ConnectivityManager.class);
                if (cm != null) cm.unregisterNetworkCallback(activeCallback);
            } catch (Throwable ignored) {
            }
            activeCallback = null;
        }
        watchedDistroId = null;
    }

    static String statusSummary() {
        return lastSummary;
    }

    static void syncNow(Context context, String distroId) {
        if (context == null || distroId == null) return;
        File root = UbuntuRuntime.rootfsDir(context, distroId);
        File etc = new File(root, "etc");
        if (!etc.exists()) return;

        boolean vpnActive = false;
        boolean vpnHasIpv6 = false;
        Set<String> dnsList = new LinkedHashSet<>();
        String httpProxy = null;
        String activeIface = "unknown";

        try {
            ConnectivityManager cm = context.getSystemService(ConnectivityManager.class);
            if (cm != null) {
                Network defaultNet = cm.getActiveNetwork();
                Network vpnNet = null;
                for (Network n : cm.getAllNetworks()) {
                    NetworkCapabilities nc = cm.getNetworkCapabilities(n);
                    if (nc != null && nc.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                        vpnNet = n;
                        vpnActive = true;
                        break;
                    }
                }

                // 1. Prioritize active Android VPN DNS & proxy
                if (vpnNet != null) {
                    LinkProperties vlp = cm.getLinkProperties(vpnNet);
                    if (vlp != null) {
                        if (vlp.getInterfaceName() != null) activeIface = vlp.getInterfaceName() + " (VPN)";
                        collectDns(vlp, dnsList);
                        for (LinkAddress la : vlp.getLinkAddresses()) {
                            if (la.getAddress() instanceof Inet6Address && !la.getAddress().isLinkLocalAddress()) {
                                vpnHasIpv6 = true;
                            }
                        }
                        httpProxy = extractProxy(vlp.getHttpProxy());
                    }
                }

                // 2. Active default network DNS & proxy
                if (defaultNet != null) {
                    LinkProperties dlp = cm.getLinkProperties(defaultNet);
                    if (dlp != null) {
                        if (!vpnActive && dlp.getInterfaceName() != null) activeIface = dlp.getInterfaceName();
                        collectDns(dlp, dnsList);
                        if (httpProxy == null) httpProxy = extractProxy(dlp.getHttpProxy());
                    }
                }
            }
        } catch (Throwable ignored) {
        }

        // Check JVM/Android default proxy property as fallback
        if (httpProxy == null) {
            String ph = System.getProperty("http.proxyHost");
            String pp = System.getProperty("http.proxyPort");
            if (ph != null && !ph.isEmpty() && pp != null && !pp.isEmpty()) {
                httpProxy = "http://" + ph + ":" + pp;
            }
        }

        // Reliable fallbacks
        if (vpnActive) {
            dnsList.add("1.1.1.1");
            dnsList.add("8.8.8.8");
            dnsList.add("223.5.5.5");
        } else {
            dnsList.add("223.5.5.5");
            dnsList.add("119.29.29.29");
            dnsList.add("8.8.8.8");
            dnsList.add("1.1.1.1");
        }

        // Write /etc/resolv.conf atomically
        StringBuilder resolv = new StringBuilder();
        resolv.append("# Managed live by uDroid NetworkBridge (").append(activeIface).append(")\n");
        resolv.append("options timeout:2 attempts:2\n");
        int count = 0;
        for (String dns : dnsList) {
            // Skip IPv6 DNS when IPv4-only VPN is active to prevent IPv6 leaks/timeouts
            if (vpnActive && !vpnHasIpv6 && dns.contains(":")) continue;
            resolv.append("nameserver ").append(dns).append('\n');
            if (++count >= 4) break;
        }
        UbuntuRuntime.writeFileQuiet(new File(etc, "resolv.conf"), resolv.toString(), 0644);

        // Prefer IPv4 over IPv6 when an IPv4-only Android VPN is active (prevents IPv6 bypass on dual-stack Wi-Fi)
        String gai = (vpnActive && !vpnHasIpv6)
                ? "# uDroid: prefer IPv4 so traffic routes through IPv4 Android VPN (tun0)\nprecedence ::ffff:0:0/96  100\n"
                : "# uDroid: default dual-stack preference\n";
        UbuntuRuntime.writeFileQuiet(new File(etc, "gai.conf"), gai, 0644);

        // Sync HTTP proxy to /etc/profile.d/udroid-proxy.sh
        File profDir = new File(etc, "profile.d");
        if (!profDir.exists()) profDir.mkdirs();
        String proxyScript;
        if (httpProxy != null) {
            proxyScript = "export http_proxy=\"" + httpProxy + "\"\n"
                    + "export https_proxy=\"" + httpProxy + "\"\n"
                    + "export HTTP_PROXY=\"" + httpProxy + "\"\n"
                    + "export HTTPS_PROXY=\"" + httpProxy + "\"\n"
                    + "export no_proxy=\"localhost,127.0.0.1,::1\"\n";
        } else {
            proxyScript = "unset http_proxy https_proxy HTTP_PROXY HTTPS_PROXY\n";
        }
        UbuntuRuntime.writeFileQuiet(new File(profDir, "udroid-proxy.sh"), proxyScript, 0644);

        List<String> shownDns = new ArrayList<>(dnsList);
        if (shownDns.size() > 3) shownDns = shownDns.subList(0, 3);
        lastSummary = "出口接口：" + activeIface
                + "\nAndroid VPN 通道：" + (vpnActive ? "已激活（Linux 流量自动走 VPN）" : "未开启（直连安卓当前网络）")
                + "\nIPv4 优先防泄漏：" + (vpnActive && !vpnHasIpv6 ? "已开启" : "双栈默认")
                + "\n当前 DNS：" + String.join(", ", shownDns)
                + (httpProxy != null ? ("\n系统代理：" + httpProxy) : "");
    }

    private static void collectDns(LinkProperties lp, Set<String> out) {
        if (lp == null) return;
        // Prefer IPv4 DNS servers first for compatibility
        for (InetAddress dns : lp.getDnsServers()) {
            if (dns instanceof Inet4Address) {
                addAddr(dns, out);
            }
        }
        for (InetAddress dns : lp.getDnsServers()) {
            if (!(dns instanceof Inet4Address)) {
                addAddr(dns, out);
            }
        }
    }

    private static void addAddr(InetAddress addr, Set<String> out) {
        String h = addr.getHostAddress();
        if (h == null || h.isEmpty()) return;
        int pct = h.indexOf('%');
        if (pct > 0) h = h.substring(0, pct);
        out.add(h);
    }

    private static String extractProxy(ProxyInfo pi) {
        if (pi == null) return null;
        String host = pi.getHost();
        int port = pi.getPort();
        if (host != null && !host.isEmpty() && port > 0) {
            return "http://" + host + ":" + port;
        }
        return null;
    }
}
