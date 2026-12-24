#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-or-later
# Restore the pinned upstream arm64 binaries. No runtime downloads.
set -euo pipefail
ROOT=$(cd "$(dirname "$0")/.." && pwd)
W="$ROOT/build/venus"
HOST="$ROOT/app/lib/arm64-v8a"
GUEST="$ROOT/app/assets/gpu"
mkdir -p "$W" "$HOST" "$GUEST"
cd "$W"
url=https://github.com/Droid-Deck/DroidDeck-Components/releases/download/venus-dualsrc-463ba9ef/venus.tzst
curl -fsSL --retry 3 "$url" -o venus.tzst
echo "ace6f4c3e62db0c7487859d8cebdcdd83656272951f84c00471fafc364ae30af  venus.tzst" | sha256sum -c -
tar --zstd -xf venus.tzst ./assets/venus/libvulkan_virtio.so ./jniLibs/arm64-v8a
for f in libepoxy.so libvirglrenderer.so libvirgl_test_server.so libvirgl_render_server.so; do
    install -m 644 "jniLibs/arm64-v8a/$f" "$HOST/"
done
install -m 644 assets/venus/libvulkan_virtio.so "$GUEST/"
