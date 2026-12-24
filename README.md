# uDroid

English · [简体中文](README.zh-CN.md) · [Download the ARM64 APK](https://github.com/diya-he/uDroid/releases/download/v0.4.1/uDroid-v0.4.1-arm64.apk)

Run **Ubuntu 26.04 LTS** with GNOME Shell and Ubuntu Dock on an ARM64 Android device. uDroid runs the Ubuntu user space on the Android kernel without root, a virtual machine or CPU emulation. This release offers Ubuntu 26.04 only.

**Hardware acceleration targets the Arm Mali-G720.** The tested tablet is a Samsung SM-X926B running Android 17 with a **Mali-G720-Immortalis MC12**, Vulkan 1.3.247, Ubuntu 26.04.1 and GNOME Shell 50.1.

![Ubuntu 26.04 on a Samsung tablet with Ubuntu Dock and GNOME System Monitor](docs/ubuntu-26.04-gnome50.png)

## Install or upgrade

1. Install [uDroid v0.4.1](https://github.com/diya-he/uDroid/releases/tag/v0.4.1). The APK requires ARM64 Android 8.0 or later. GPU forwarding requires Android 10 or later and a compatible driver.
2. For a new desktop, choose a download mirror and tap **一键安装 · GNOME 50**. Keep the device online while uDroid downloads Ubuntu Base, checks its SHA-256 and installs the desktop. Chromium and VS Code are optional downloads.
3. Tap **启动桌面** to start Ubuntu. The Android controls use Chinese labels. The Ubuntu session starts with a Chinese locale and includes English language support.

For an upgrade, save your work and stop Ubuntu first. Install over the existing app with a matching signing key to keep your Ubuntu files and packages. Uninstalling the Android app deletes its private storage.

## Desktop controls

Tap or pull down from the **top centre** of the desktop to open the control bar.

| Action | Control |
| --- | --- |
| Make text sharper or larger | **分辨率**. On a 2960 × 1848 tablet, 1.5× gives 1972 × 1232, 1.75× gives 1690 × 1056 and 2× gives 1480 × 924. The app remembers your choice. |
| Scroll and right-click | Slide two fingers to scroll. Tap with two fingers to right-click. Switch between direct touch and trackpad mode in the bar. |
| Switch between Chinese and English (v0.4.1) | With the default Intelligent Pinyin input method, tap either **Shift** key or the **Shift** button on the control bar. The language changes on release. |
| Type uppercase letters (v0.4.1) | Press **Caps Lock** or tap **Caps** on the bar to toggle uppercase. With Caps Lock off, hold **Shift** while typing one or more letters. Release it to continue in the same input mode. |
| See CPU, GPU and frame rate | **性能** toggles the live overlay. The System Monitor icon in Ubuntu Dock opens the per-core graphs and process list. |
| Change window animations | **菜单 → 切换 GNOME 窗口动画**. This also works if a previous version switched animations off. |
| Leave programs running | **菜单 → 返回主页** preserves the session. Tap **回到桌面** to resume. |
| Stop Ubuntu | Save your work, tap **结束** on the bar or home screen, then confirm. This stops Ubuntu applications, the GPU bridge and the Android foreground service. Saved files stay on the device. |

## GPU and frame rate

The default **管理 → GPU 转发 → 自动检测 Mali-G720** option checks for an integrated Arm GPU with vendor ID `0x13b5` and `Mali-G720` in the reported name. uDroid verifies Vulkan and EGL readback, then checks the GNOME process and the first desktop frame. **菜单 → GPU 转发** shows `Mali-G720 · Venus + Zink` for an active hardware session. Unsupported devices and failed startup checks use Mesa llvmpipe where available. GPU settings apply on the next desktop start.

GNOME Shell uses [Mesa Zink](https://docs.mesa3d.org/drivers/zink.html) and [Venus](https://docs.mesa3d.org/drivers/venus.html) to reach Android Vulkan. On Mutter 50, uDroid can read the already composited view and update changed rectangles. PipeWire, shared memory and Android OpenGL ES still move and present pixels. Full-screen effects cost more than moving a small window.

At **1972 × 1232**, the Android renderer drew **66.6–69.8 desktop frames/s** across six runs dragging a Terminal window running `htop`. A maximised terminal printing 100 long lines/s averaged about **21 frames/s**. The hardware path negotiates a 120 Hz virtual display. The actual rate depends on the workload, temperature and display. Static desktops can report zero. See the [measurement method and results](docs/performance.md) and [driver notes](docs/venus.md) in Chinese.

Run these commands in GNOME Terminal to inspect or test graphics.

```sh
watch -n 1 udroid-gpu --stats
udroid-gpu --check
```

Press Ctrl+C to leave `watch`. GPU busy time covers the whole device. Unreadable counters appear as a dash. For a live session check, run [tests/desktop.sh](tests/desktop.sh) in Ubuntu. [tests/gpu-launcher.sh](tests/gpu-launcher.sh) separately simulates a failed startup.

## Build

The repository includes the ARM64 runtime, display bridge and GPU libraries. Use PowerShell with a JDK, Android SDK platform 36, Build Tools and Platform Tools. Set `ANDROID_HOME` if your SDK is outside `%LOCALAPPDATA%\Android\Sdk`.

```powershell
powershell -ExecutionPolicy Bypass -File scripts\build-apk.ps1
adb install -r build\apk\udroid.apk
```

The build creates a local debug key at `build\debug.keystore` if needed. Keep the key private and reuse it for your own updates. A new key cannot upgrade a differently signed APK.

To rebuild the native components, see [build-chrootng.sh](scripts/build-chrootng.sh), [build-bridge.sh](scripts/build-bridge.sh) and the [GPU build instructions](docs/venus.md). The display build also compiles [the Mutter 50 capture helper](bridge/udroid_capture.c).

## Limitations and licence

This is an experimental debug build. Chromium and VS Code launch with `--no-sandbox` in the guest. Use trusted content only. Some XWayland and 3D programs may have driver or rendering issues. Ubuntu package downloads use the selected mirror. The optional Chromium package comes from the [XtraDeb PPA](https://launchpad.net/~xtradeb/+archive/ubuntu/apps).

[GPL-3.0-or-later](LICENSE) · [Third-party notices](THIRD_PARTY_NOTICES.md)
