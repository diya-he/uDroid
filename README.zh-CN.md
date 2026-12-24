# uDroid

[English](README.md) · 简体中文 · [下载 ARM64 安装包](https://github.com/diya-he/uDroid/releases/download/v0.4.1/uDroid-v0.4.1-arm64.apk)

在 ARM64 Android 设备上运行 **Ubuntu 26.04 LTS**，使用 GNOME Shell 和 Ubuntu Dock。Ubuntu 用户空间与 Android 共用内核，无需 Root、虚拟机或 CPU 模拟。本版仅提供 Ubuntu 26.04。

**硬件加速指定 Arm Mali-G720。** 实测设备为三星 SM-X926B 平板，搭载 **Mali-G720-Immortalis MC12**，运行 Android 17、Vulkan 1.3.247、Ubuntu 26.04.1 和 GNOME Shell 50.1。

![三星平板上运行的 Ubuntu 26.04 桌面、Dock 和 GNOME 系统监视器](docs/ubuntu-26.04-gnome50.png)

## 安装与升级

1. 安装 [uDroid v0.4.1](https://github.com/diya-he/uDroid/releases/tag/v0.4.1)。应用要求 ARM64 和 Android 8.0 以上系统。GPU 转发需要 Android 10 或更高版本以及兼容的驱动。
2. 首次使用时，选择下载镜像源并点 **一键安装 · GNOME 50**。保持联网，等待应用下载 Ubuntu Base、校验 SHA-256 并安装桌面。Chromium 和 VS Code 为可选下载项。
3. 点 **启动桌面** 进入 Ubuntu。Android 控制栏使用中文，Ubuntu 默认使用中文环境，同时提供英文语言支持。

升级前先保存工作并结束 Ubuntu。直接覆盖安装同签名的 APK 可以保留 Ubuntu 文件和软件。卸载 Android 应用会删除其私有数据。

## 桌面操作

轻点屏幕**顶部中央**或从那里下拉，打开控制栏。

| 操作 | 方法 |
| --- | --- |
| 调清晰度与字号 | 点 **分辨率**。在 2960 × 1848 平板上，1.5× 对应 1972 × 1232，1.75× 对应 1690 × 1056，2× 对应 1480 × 924。应用会记住选择。 |
| 滚动与右键 | 双指滑动连续滚动，双指轻点触发右键。控制栏可在直触与触控板模式间切换。 |
| 切换中英文（v0.4.1） | 在默认的 Ubuntu 智能拼音下，单按左或右 **Shift**，松手切换。也可轻点控制栏的 **Shift**。 |
| 输入大写字母（v0.4.1） | 按 **Caps Lock** 或控制栏的 **Caps** 锁定大写，再按一次恢复小写。关闭大写锁定时，按住 **Shift** 输入一个或多个大写字母，松手后继续用原来的输入模式。 |
| 查看 CPU、GPU 与帧率 | 点 **性能** 开关浮窗。点 Ubuntu Dock 的系统监视器图标，查看各核心曲线和进程列表。 |
| 切换窗口动画 | **菜单 → 切换 GNOME 窗口动画**。旧版关闭过动画的用户也能重新开启。 |
| 保留后台运行 | **菜单 → 返回主页** 会保留会话。点 **回到桌面** 继续使用。 |
| 关机省电 | 保存工作后，在控制栏或首页点 **结束** 并确认。Ubuntu 应用、GPU 转发进程和 Android 前台服务会停止，已保存的文件仍在。 |

## GPU 和帧率

默认使用 **管理 → GPU 转发 → 自动检测 Mali-G720**。应用检查集成 GPU 的厂商 ID 是否为 `0x13b5`、名称是否包含 `Mali-G720`，验证 Vulkan 与 EGL 读回，再检查 GNOME 进程和桌面首帧。运行时在 **菜单 → GPU 转发** 看到 `Mali-G720 · Venus + Zink`，表示当前桌面已启用硬件路径。硬件不匹配或启动检测失败时，应用会尝试 Mesa llvmpipe 软件渲染。图形设置在下次启动桌面时生效。

GNOME Shell 通过 [Mesa Zink](https://docs.mesa3d.org/drivers/zink.html) 和 [Venus](https://docs.mesa3d.org/drivers/venus.html) 调用 Android Vulkan。在 Mutter 50 上，uDroid 可以复用已合成的画面，仅读取有变化的矩形区域。画面仍需经过 PipeWire、共享内存和 Android OpenGL ES，全屏特效比移动小窗口更耗资源。

实测平板在 **1972 × 1232** 下拖动运行 `htop` 的终端窗口，Android 桌面绘制六轮测得 **66.6–69.8 帧/秒**。最大化终端每秒输出 100 行长文本时约 **21 帧/秒**。硬件路径的虚拟屏上限为 120 Hz，实际帧率随应用负载、温度和显示设置变化。画面静止时可以降到 0 帧/秒。详见[测试方法与数据](docs/performance.md)和[驱动说明](docs/venus.md)。

在 GNOME 终端运行以下命令可查看整机 GPU 忙碌率或检查渲染是否正常。

```sh
watch -n 1 udroid-gpu --stats
udroid-gpu --check
```

按 Ctrl+C 退出 `watch`。GPU 读数包含设备上的所有应用。浮窗无法读取计数器时显示横线。[tests/desktop.sh](tests/desktop.sh) 检查当前桌面进程和画面，[tests/gpu-launcher.sh](tests/gpu-launcher.sh) 则单独模拟启动失败，验证回退逻辑。

## 从源码构建

仓库已包含 ARM64 运行时、显示桥和 GPU 组件。Windows 上使用 PowerShell、JDK、Android SDK 平台 36、Build Tools 和 Platform Tools。SDK 不在 `%LOCALAPPDATA%\Android\Sdk` 时，请设置 `ANDROID_HOME`。

```powershell
powershell -ExecutionPolicy Bypass -File scripts\build-apk.ps1
adb install -r build\apk\udroid.apk
```

脚本首次构建会在 `build\debug.keystore` 生成本地调试签名密钥。请妥善保管，后续自行构建时沿用同一密钥。新生成的密钥无法覆盖安装其他签名的 APK。

重新编译原生组件可参考 [build-chrootng.sh](scripts/build-chrootng.sh)、[build-bridge.sh](scripts/build-bridge.sh) 和 [GPU 构建说明](docs/venus.md)。显示桥构建脚本会同时编译 [Mutter 50 画面读取组件](bridge/udroid_capture.c)。

## 限制与许可

当前为实验性调试版本。Ubuntu 中的 Chromium 和 VS Code 使用 `--no-sandbox` 启动，请仅打开可信内容。部分 XWayland 和 3D 程序可能出现兼容性问题。Ubuntu 软件包来自选择的镜像源，可选的 Chromium 来自 [XtraDeb PPA](https://launchpad.net/~xtradeb/+archive/ubuntu/apps)。

[GPL-3.0-or-later](LICENSE) · [第三方组件与许可](THIRD_PARTY_NOTICES.md)
