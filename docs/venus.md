# uDroid v0.4.0 · Mali-G720 Vulkan 转发

本版仅提供 Ubuntu 26.04 LTS。详见[实机帧率和 CPU、GPU 读数](performance.md)。

## 使用与回退

本版在 Android 10 及以上的 ARM64 设备上，为 **Ubuntu 26.04 的 GNOME 直连桌面**默认开启自动检测。只有 Venus 报告 ARM 集成 GPU（厂商 ID `0x13b5`、设备名包含 `Mali-G720`）并通过渲染测试才会尝试硬件桌面。已安装 Ubuntu 的用户可以直接覆盖安装同签名 APK，无需重装发行版。

1. 在 uDroid 首页的 Ubuntu 26.04 卡片点「管理 → GPU 转发 → 自动检测 Mali-G720」，启动或重启桌面。
2. 桌面菜单中的「GPU 转发」显示当前状态。看到 `Mali-G720 · Venus + Zink` 表示图形探测通过，GNOME 进程已加载两个驱动，且桌面桥已收到新帧。首页显示的是下次启动偏好。
3. 如果出现花屏、窗口黑屏或兼容性问题，先保存工作，再选「软件渲染（llvmpipe）」并重启桌面。若桌面无法操作，可从首页修改。仅返回首页会保留现有会话。
4. 如需排查，在「查看运行日志与诊断」中查找 `[uDroidGPU]` 和 `[Venus]`。启动探测超时或首帧验证失败时会尝试软件渲染。桌面启动后发生的故障需要手动重启，以免丢失尚未保存的工作。

新装镜像会安装 `libvulkan1`、`libegl1`、`libgles2` 和 `mesa-utils`。精简过的旧镜像若缺少这些包，可在 Ubuntu 内用 `sudo apt install libvulkan1 libegl1 libgles2 mesa-utils` 补齐。启动桌面时不联网下载 GPU 驱动。

## 图形路径

| 客户端 | Ubuntu 内的调用路径 |
| --- | --- |
| GNOME Shell / Mutter | EGL → [Zink](https://docs.mesa3d.org/drivers/zink.html) → Vulkan |
| GTK 4 支持 Vulkan 的应用 | GSK Vulkan → Vulkan |
| Chromium / VS Code 的 Wayland 启动器 | ANGLE → Vulkan |
| 原生 Vulkan 应用 | Vulkan 加载器 → 私有 Venus ICD |

上述 Vulkan 请求经 [Mesa Venus](https://docs.mesa3d.org/drivers/venus.html)、私有 Unix 套接字和 virglrenderer 送往 Android Vulkan 驱动。宿主进程使用 Bionic，Ubuntu 驱动使用 glibc。uDroid 将客体组件放在 `/opt/udroid/gpu`，按进程选择 ICD 和 EGL 实现，保留发行版的 Mesa 文件和全局配置。宿主和套接字随桌面退出而清理。

Mutter 的窗口合成使用 `ZINK_DEBUG=ioopt`，用于修复实测中出现的多层窗口纹理异常。呈现保留 `MESA_VK_WSI_DEBUG=sw`，经过 CPU 可访问的缓冲区，再沿用 PipeWire、共享内存和 Android GLES 显示桥。此路径仍有图像复制开销，未实现 DRM/KMS 直接扫描输出。

## GNOME 50 的局部读回

Ubuntu 26.04 的 [Mutter 虚拟显示器](https://github.com/GNOME/mutter/blob/50.1/src/backends/meta-screen-cast-virtual-stream-src.c)在绘制结束后请求缓冲区。[Clutter 的通用读回函数](https://github.com/GNOME/mutter/blob/50.1/clutter/clutter/clutter-stage.c)会为此创建离屏纹理，再次绘制舞台。uDroid 在已通过探测的无头 GNOME 进程中加载 [libudroid_capture.so](../bridge/udroid_capture.c)，仅在匹配 libmutter-clutter-18、单视图、单位缩放、整屏请求和指针独立传输等条件时复用已合成的帧缓冲。其他请求交还 Clutter。加载设置不会传给桌面启动的应用。

组件监听舞台的 `paint-view` 信号。每个 PipeWire 缓冲区分别累计自上次写入后发生变化的区域，读回 RGBA 像素时通过 ARM NEON 转成 BGRA。首帧、视图变化、尺寸变化或区域无效时完整刷新。桥接仍按需推送画面。GPU 路径请求 120 Hz 虚拟显示器，软件路径请求 60 Hz。最高刷新率和实际绘制速度分别测量。

执行 [tests/desktop.sh](../tests/desktop.sh) 可以核对 GNOME 的实际库映射、虚拟显示模式、共享帧头与硬件读回。日志中出现 `Capturing composed GNOME view` 表示复用已合成画面的代码实际执行过。

## 自检与复测

在已启用 GPU 的 Ubuntu 桌面终端中运行以下命令。

```sh
udroid-gpu --check
udroid-gpu --zink eglinfo -B
udroid-gpu --software eglinfo -B
```

`--check` 先用 Vulkan 命令队列填充并逐字核对 4096 字节缓冲区，再通过 EGL/GLES 绘制 8×8 三角形并检查 56 个非边界像素。两项检查通过后，启动器还会等待 GNOME 和桌面桥产生首帧。探测限时 8 秒，首帧等待约 15 秒。单个程序可使用 `udroid-gpu --vulkan 命令`、`udroid-gpu --zink 命令` 或 `udroid-gpu --software 命令`。前两个选项需要正在运行的 Venus 宿主。

将仓库中的 [tests/webgl.html](../tests/webgl.html) 复制到 Ubuntu 内，用桌面 Chromium 打开。页面检查 WebGL 2、渲染器字符串与像素读回值。已有后台 Chromium 进程时应先完整退出再测试，避免复用旧的图形参数。

在已部署过 GPU 组件的 Ubuntu 中执行 `sh tests/gpu-launcher.sh`，可检查 [启动器回退逻辑](../tests/gpu-launcher.sh)。脚本在临时目录中替换测试进程的 D-Bus 入口，模拟首帧失败。宿主关闭时检查直接回退。测试不会重启当前桌面。

### 实机记录与限制

在 SM-X926B、Android 17、Ubuntu 26.04.1、GNOME Shell 50.1 上测得以下结果。Chromium 和 VS Code 数据来自 v0.3.0，在 v0.4.0 中复测的项目详见[性能记录](performance.md)。

- 宿主加载 `vulkan.mali.so`。客体报告 `Vulkan 1.3.247 | Virtio-GPU Venus (Mali-G720-Immortalis MC12)`。队列读回和 Zink 三角形均通过。
- GNOME 首帧、窗口拖动、计算器输入、分辨率切换及退出清理通过。Chromium 156 的 WebGL 2 读回 RGBA 为 `51, 128, 178, 255`。VS Code 1.151.1 在空白配置下能显示窗口，进程加载了 Venus。
- v0.3.0 的验证使用设备上的应用入口、桌面输入桥和帧缓冲。v0.3.1 另外验证了 Android 前台触控和窗口拖动，尚未测量从触控到屏幕发光的端到端延迟或持续能耗。
- 设备驱动缺少 Zink 请求的 `logicOp`、`fillModeNonSolid`、`shaderClipDistance` 和 `VK_EXT_depth_clip_enable`。部分 3D 程序可能显示错误。XWayland 的 GBM 初始化在测试中失败，优先使用原生 Wayland。无头环境中的 `egltri_wayland` 和 `es2gears_wayland` 在软件与硬件模式下均出现过崩溃。
- Chromium 和 VS Code 沿用原项目的 `--no-sandbox`，请仅打开可信内容。构建脚本生成调试签名 APK，签名密钥留在本地。

## 重新获取与构建

仓库含打包需要的预编译文件。通常按 [README](../README.md) 构建 APK 即可。以下步骤供重建原生组件时使用。

显示桥及局部读回组件由 `bash scripts/build-bridge.sh` 一起构建。先在 Ubuntu 22.04 构建机安装 `gcc-aarch64-linux-gnu libc6-dev-arm64-cross libglib2.0-dev`。

1. 在 Linux 或 WSL 安装 `curl`、`tar`、`zstd`，运行 `bash scripts/fetch-venus.sh`。脚本校验 [DroidDeck 固定版本组件](https://github.com/Droid-Deck/DroidDeck-Components/releases/tag/venus-dualsrc-463ba9ef) 的 SHA-256，再取出四个 Android 文件与一个 Ubuntu ICD。源代码补丁见 [上游构建目录](https://github.com/Droid-Deck/DroidDeck/tree/463ba9ef79b2934a9a620e3d8d96b484d341ad75/tools/venus)。
2. 在独立的 Ubuntu 24.04 amd64 构建环境中启用 arm64 多架构。分别使用 amd64 的 Ubuntu archive 与 arm64 的 Ubuntu ports 软件源，启用 main、universe 及更新源。安装以下工具和库。

```sh
apt-get install --no-install-recommends \
  ca-certificates curl xz-utils meson ninja-build pkg-config build-essential \
  g++-aarch64-linux-gnu python3-mako python3-yaml python3-packaging \
  bison flex glslang-tools libwayland-bin wayland-protocols \
  libdrm-dev:arm64 libwayland-dev:arm64 libwayland-egl-backend-dev:arm64 \
  libexpat1-dev:arm64 zlib1g-dev:arm64 libzstd-dev:arm64 \
  libglvnd-dev:arm64 libvulkan-dev:arm64
```

3. 在仓库根目录运行 `bash scripts/build-zink.sh`。脚本校验 [Mesa 25.0.7](https://docs.mesa3d.org/relnotes/25.0.7.html) 源码，编译独立的 EGL、Zink 和 [自检程序](../bridge/udroid_gpu_check.c)。可以设置 `JOBS` 控制并发，或设置绝对路径 `WORK` 和 `OUT` 指向独立构建目录和输出目录。
4. 用 Windows PowerShell 运行 `scripts\build-apk.ps1`，检查 APK 签名与版本。覆盖安装必须使用相同签名，请保留原构建目录中的签名密钥，勿将其打入源码包。

许可与来源见 [THIRD_PARTY_NOTICES.md](../THIRD_PARTY_NOTICES.md)。
