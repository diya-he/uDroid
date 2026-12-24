#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-or-later
# Isolated Wayland/surfaceless EGL driver. Toolchain listed in docs/venus.md.
set -euo pipefail
ROOT=$(cd "$(dirname "$0")/.." && pwd)
W=${WORK:-"$ROOT/build/zink"}
OUT=${OUT:-"$ROOT/app/assets/gpu"}
mkdir -p "$W" "$OUT"
cd "$W"
if [[ ! -f mesa.tar.xz ]]; then
    curl -fLSs --retry 3 https://archive.mesa3d.org/mesa-25.0.7.tar.xz -o mesa.tar.xz
fi
echo '592272df3cf01e85e7db300c449df5061092574d099da275d19e97ef0510f8a6  mesa.tar.xz' | sha256sum -c -
[[ -d mesa-25.0.7 ]] || tar -xf mesa.tar.xz
cat > arm64.ini <<'EOF'
[binaries]
c = 'aarch64-linux-gnu-gcc'
cpp = 'aarch64-linux-gnu-g++'
ar = 'aarch64-linux-gnu-ar'
strip = 'aarch64-linux-gnu-strip'
pkg-config = '/usr/bin/pkg-config'
[properties]
pkg_config_libdir = ['/usr/lib/aarch64-linux-gnu/pkgconfig', '/usr/share/pkgconfig']
[host_machine]
system = 'linux'
cpu_family = 'aarch64'
cpu = 'armv8-a'
endian = 'little'
EOF
meson setup zink-build mesa-25.0.7 --cross-file arm64.ini \
    --prefix=/opt/udroid/gpu --libdir=lib --buildtype=release -Db_ndebug=true \
    -Dgallium-drivers=zink -Dvulkan-drivers= -Dplatforms=wayland -Dglvnd=enabled \
    -Degl=enabled -Dglx=disabled -Dgbm=disabled -Dllvm=disabled -Dvideo-codecs= \
    -Dbuild-tests=false -Dvalgrind=disabled -Dlibunwind=disabled -Dshared-glapi=enabled
ninja -C zink-build -j "${JOBS:-10}"
DESTDIR="$W/staged" meson install -C zink-build --no-rebuild --strip
lib=staged/opt/udroid/gpu/lib
install -m 644 "$lib/libgallium-25.0.7.so" "$OUT/"
install -m 644 "$lib/libEGL_mesa.so.0" "$OUT/libEGL_udroid.so.0"
aarch64-linux-gnu-gcc -O2 -Wall -Wextra -Werror -s "$ROOT/bridge/udroid_gpu_check.c" \
    -o "$OUT/udroid-gpu-check" -lvulkan -lEGL -lGLESv2
