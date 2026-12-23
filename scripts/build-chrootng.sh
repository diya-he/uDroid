#!/usr/bin/env bash
# Rebuilds app/lib/arm64-v8a/libchrootng.so from sylirre/fake-chroot-ng (Apache-2.0).
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
SRC="${1:-$ROOT/refs/fake-chroot-ng}"
if [ ! -d "$SRC" ]; then
  git clone --depth 1 https://github.com/sylirre/fake-chroot-ng.git "$SRC"
fi
make -C "$SRC" clean
make -C "$SRC" CC="${CC:-aarch64-linux-gnu-gcc}"
mkdir -p "$ROOT/app/lib/arm64-v8a"
"${STRIP:-aarch64-linux-gnu-strip}" -o "$ROOT/app/lib/arm64-v8a/libchrootng.so" "$SRC/build/chroot-ng"
ls -lh "$ROOT/app/lib/arm64-v8a/libchrootng.so"
