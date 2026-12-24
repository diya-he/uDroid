#!/bin/sh
# SPDX-License-Identifier: GPL-3.0-or-later
# Run from a GNOME terminal opened from the Ubuntu 26.04 Dock.
set -eu
# These libgtop inputs may be empty when Android restricts access.
for path in /proc/cgroups /proc/vmstat /proc/diskstats; do
    head -c 1 "$path" >/dev/null
done
echo 'Monitor inputs and shell redirection OK'
python3 - <<'PY'
import time
def counters():
    with open('/proc/stat') as f:
        entries = [line.split() for line in f if line.startswith('cpu')]
    assert len(entries) >= 2
    return {row[0]: tuple(map(int, row[1:9])) for row in entries}
before = counters()
time.sleep(2)
after = counters()
assert before.keys() == after.keys()
for name, values in after.items():
    delta = [a-b for a, b in zip(values, before[name])]
    assert sum(delta) > 0 and min(delta) >= 0, (name, delta)
    print('%s %.1f%%' % (name, 100*(1-sum(delta[3:5])/sum(delta))))
assert after['cpu'][3] > 0, 'No idle accounting available'
PY
udroid-gpu --stats
echo 'uDroid CPU and GPU checks OK'
