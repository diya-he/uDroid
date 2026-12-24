#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Measure a foreground uDroid window drag on one connected Android device.

Example on the SM-X926B with the terminal title under (1460, 188):
python tests/measure-drag.py 1460 188 1090 --runs 3
All coordinates are physical screen pixels. Keep the display unlocked.
"""
import argparse
import re
import statistics
import subprocess

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("x", type=int, help="starting X on a draggable title bar")
parser.add_argument("y", type=int, help="title bar Y")
parser.add_argument("end_x", type=int, help="ending X")
parser.add_argument("--runs", type=int, choices=range(1, 11), default=3)
args = parser.parse_args()
if min(args.x, args.y, args.end_x) < 0 or args.x == args.end_x:
    parser.error("choose a nonzero horizontal swipe within the visible screen")


def shell(command):
    return subprocess.check_output(["adb", "shell", command], text=True, timeout=20).strip()


def sample():
    info = shell("dumpsys activity dev.udroid.panel/.MainActivity | grep 'uDroid desktop draws'")
    match = re.search(r"draws=(\d+) uptimeMs=(\d+)", info)
    if not match:
        raise SystemExit("No desktop draw counter. Open the v0.4.0 desktop first.")
    return tuple(map(int, match.groups()))


rates = []
for i in range(args.runs):
    if ("dev.udroid.panel.MainActivity" not in shell("dumpsys window | grep mCurrentFocus")
            or "inputRestricted=false" not in shell("dumpsys window policy | grep inputRestricted")):
        raise SystemExit("The uDroid desktop must be in front and unlocked.")
    start, a = sample()
    shell(f"for i in 1 2; do input swipe {args.x} {args.y} {args.end_x} {args.y} 1200; "
          f"input swipe {args.end_x} {args.y} {args.x} {args.y} 1200; done")
    end, b = sample()
    if end <= start or b <= a:
        raise SystemExit("No new desktop draws or activity restarted. Check the window position.")
    rates.append((end - start) * 1000 / (b - a))
    print(f"Run {i+1}: {end-start} desktop draws in {b-a} ms, {rates[-1]:.1f} fps")
print(f"Median GLES desktop draw rate: {statistics.median(rates):.1f} fps")
