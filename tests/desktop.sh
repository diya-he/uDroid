#!/bin/sh
# SPDX-License-Identifier: GPL-3.0-or-later
# Run in GNOME Terminal on the accelerated Ubuntu 26.04 desktop.
set -eu
python3 - <<'PY'
import os, struct, subprocess
from pathlib import Path

root = Path('/proc')
found = []
for path in root.glob('[0-9]*/comm'):
    try:
        if path.read_text().strip() == 'gnome-shell':
            maps = (path.parent/'maps').read_text()
            if all('/opt/udroid/gpu/' + lib in maps for lib in
                   ('libgallium-25.0.7.so', 'libvulkan_virtio.so', 'libudroid_capture.so')):
                found.append(path.parent.name)
    except (OSError, UnicodeError):
        continue
assert found, 'Live GNOME Shell with Zink, Venus and the capture library not found'
with open('/tmp/.udroid_fb', 'rb') as f:
    header = struct.unpack('<16I', f.read(64))
    magic, version, w, h, stride, fmt, buf, seq = header[:8]
    assert (magic, version) == (0x55444642, 1)
    assert seq > 0 and 320 <= w <= 4096 and 240 <= h <= 4096
    assert stride == 4*w and fmt in (0, 1) and buf in (0, 1)
    assert header[12+buf] + stride*h <= header[14] <= os.fstat(f.fileno()).st_size
state = subprocess.check_output([
    'gdbus', 'call', '--session', '--dest', 'org.gnome.Mutter.DisplayConfig',
    '--object-path', '/org/gnome/Mutter/DisplayConfig', '--method',
    'org.gnome.Mutter.DisplayConfig.GetCurrentState'], text=True, timeout=5)
assert f'{w}x{h}@120.000' in state, 'Unexpected virtual mode'
print(f'Live GNOME Shell {found}, virtual mode {w}x{h} at 120 Hz, frame {seq}')
PY
udroid-gpu --check
