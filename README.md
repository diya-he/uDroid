# uDroid — ARM64 原生 Linux 完整桌面（Android · 免 Root · 免 AVF · 免模拟）

[![Arch](https://img.shields.io/badge/Arch-ARM64%20(aarch64)-E95420?style=flat-square)](https://github.com/diya-he/uDroid)
[![Android](https://img.shields.io/badge/Android-8.0%20~%2017-3DDC84?style=flat-square)](https://github.com/diya-he/uDroid)
[![License](https://img.shields.io/badge/License-GPL--3.0--or--later-blue?style=flat-square)](LICENSE)

受 [tiann/iDroid](https://github.com/tiann/iDroid) 启发，**uDroid** 是一款采用清爽 **Android Material Design 3（Material You）** 风格的独立 Android 应用。无需 Root、无需 AVF/pKVM、无需 `/dev/kvm`、无需 QEMU 指令模拟，在普通 Android 应用沙箱内以原生 ARM64 速度一键下载并运行多个**完整图形桌面 Linux 发行版**（Ubuntu 默认搭载完整 GNOME 桌面）。

![Ubuntu 26.04 LTS GNOME 50 running natively on Android 17 via uDroid](docs/ubuntu-26.04-gnome50.png)

## 核心特性

- **清爽的 Material Design 3 界面**：支持 Android 12+ Material You 动态取色、浅色/深色主题自适应、平板双列响应式卡片布局。
- **一键镜像下载多款完整桌面 Linux**：内置 **清华 TUNA / 中科大 USTC / 官方源** 切换，支持实时解析 `.tar.gz` 与 `.tar.xz` 镜像并自动完成桌面环境部署：
  - **Ubuntu 26.04 LTS (Resolute)** — 完整 GNOME 50 桌面（最新 LTS，预装原生 ARM64 Chromium 浏览器、微软官方 VS Code、IBus 智能拼音中文输入法）
  - **Ubuntu 24.04 LTS (Noble)** — 完整 GNOME 46 桌面（含 Ubuntu Dock、Yaru 主题、Chromium、VS Code、Nautilus、设置中心与中文输入法）
  - **Debian 13 (Trixie)** — 完整 GNOME 桌面（含 Chromium、VS Code 与 IBus 中文输入）
  - **Fedora 44 Workstation** — 完整 GNOME 桌面
  - **Kali Linux (Rolling)** — 完整 XFCE4 桌面
  - **Alpine Linux 3.25** — 完整 XFCE4 桌面（轻量极速）
- **免 Root / 免 `ptrace` 高速用户态内核**：内置基于 [sylirre/fake-chroot-ng](https://github.com/sylirre/fake-chroot-ng) 编译的 ARM64 独立运行时 `libchrootng.so`，默认开启加载期 `svc #0` 重写加速（`-R`）+ `seccomp(SECCOMP_RET_TRAP) -> SIGSYS`，配合 Weston Pixman 2D 合成与 GPU 硬件脏矩形渲染，约 3 秒冷启动完整 Ubuntu 26.04 GNOME 50 桌面。
- **Android 网络与 VPN 无缝共享**：内置 `NetworkBridge` 实时监听 Android 网络与 VPN 状态（支持 v2rayNG / Clash / WireGuard 等），自动优先同步 VPN DNS、按需开启 IPv4 优先防泄漏策略（`/etc/gai.conf`）与系统 HTTP 代理同步。
- **完整桌面级键鼠与中文输入体验**：
  - **外接鼠标防重叠**：桌面区域自动隐藏 Android 系统光标（`PointerIcon.TYPE_NULL`），只显示 Ubuntu 原生光标，完整拦截物理鼠标右键避免误触返回
  - **原生中文输入法 + 软键盘双轨支持**：物理键盘直通 Linux 快捷键并内置 GNOME 原生 **IBus 智能拼音**（`Super+Space` / `Ctrl+Space` 切换中英文，Chromium 与 VS Code 已启用 `--enable-wayland-ime`）；无键盘时支持通过 `wl-clipboard` 桥接 Android 软键盘中文输入与双向剪贴板
  - 内置高速本地 RFB 3.8 客户端（Raw + CopyRect + 脏矩形 GPU 加速 + 指针合并 + 动态 XRandR 分辨率缩放）
  - 顶部居中极简拉出控制栏（直触/触控板切换 / 软键盘 / 粘贴 / 终端 / 分辨率 / 声音 / Esc·Tab·Ctrl·Alt·Super·Shift·方向键 / 网络与 VPN 状态）
  - 自动隐藏 GNOME 50 `mutter-devkit` 右上角橙色投屏停止按钮（`udroid-fix@udroid` 扩展），彻底避免误点黑屏
  - 内置 PulseAudio → Android 低延迟 `AudioTrack` 音频桥接与后台前台服务保活

## 从源码构建

### 1. 构建 APK（Windows PowerShell，仅需 JDK + Android SDK，无需 Gradle）

```powershell
powershell -ExecutionPolicy Bypass -File scripts\build-apk.ps1
```

构建产物位于 `build\apk\udroid.apk`，安装到设备：

```powershell
adb install -r build\apk\udroid.apk
```

### 2. 重新编译 ARM64 运行时 `libchrootng.so`（Linux / WSL）

```bash
bash scripts/build-chrootng.sh
```

## 开源协议与致谢

本项目采用 [GPL-3.0-or-later](LICENSE) 开源协议，第三方组件许可详见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)。
