#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-or-later
# Compile an isolated, patched copy of chroot-ng 1.6.0. Leave refs/ untouched.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
SRC="${1:-$ROOT/refs/fake-chroot-ng}"
REV=869c42b705e889a487a9503e219fedfab71f4d88
WORK=$(mktemp -d /tmp/udroid-chroot.XXXXXXXX)
cleanup() {
    [[ "$WORK" == /tmp/udroid-chroot.???????? && "$(realpath -e "$WORK")" == "$WORK" ]] && rm -rf -- "$WORK"
}
trap cleanup EXIT
if ! git -C "$SRC" cat-file -e "$REV^{commit}" 2>/dev/null; then
    SRC="$WORK/upstream"
    git init -q "$SRC"
    git -C "$SRC" fetch --depth 1 https://github.com/sylirre/fake-chroot-ng.git "$REV"
fi
git -C "$SRC" archive "$REV" | tar -x -C "$WORK"
patch --batch -d "$WORK" -p1 < "$ROOT/bridge/chroot-ng-cpuidle.patch"
# Fix the link order across ext4 / WSL / NTFS builds.
make -C "$WORK" -j"${JOBS:-6}" CC="${CC:-aarch64-linux-gnu-gcc}" \
    'CSRC=$(sort $(shell find src -name "*.c"))' 'ASRC=$(sort $(shell find src -name "*.S"))'
"${STRIP:-aarch64-linux-gnu-strip}" -o "$WORK/libchrootng.so" "$WORK/build/chroot-ng"
mkdir -p "$ROOT/app/lib/arm64-v8a"
install -m 644 "$WORK/libchrootng.so" "$ROOT/app/lib/arm64-v8a/libchrootng.so"
ls -lh "$ROOT/app/lib/arm64-v8a/libchrootng.so"
