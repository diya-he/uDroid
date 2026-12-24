#!/bin/sh
# SPDX-License-Identifier: GPL-3.0-or-later
# Run in the guest with the desktop up. The mock only handles this script's
# session launcher. No desktop is restarted and no GPU files are overwritten.
set -eu
testdir=$(mktemp -d)
trap 'rm -f "$testdir/dbus-run-session" "$testdir/calls"; rmdir "$testdir"' EXIT
cat > "$testdir/dbus-run-session" <<'EOF'
#!/bin/sh
set -eu
if [ "${UDROID_GPU_SESSION:-}" = 1 ]; then
    test "$GALLIUM_DRIVER" = zink
    test "$ZINK_DEBUG" = ioopt
    test "$GSK_RENDERER" = vulkan
    test -z "${LIBGL_ALWAYS_SOFTWARE:-}"
    echo gpu >> "$calls"
    exit 75
fi
test "$LIBGL_ALWAYS_SOFTWARE" = 1
test "$GALLIUM_DRIVER" = llvmpipe
test "$GSK_RENDERER" = cairo
test -z "${VTEST_SOCKET_NAME:-}"
echo software >> "$calls"
EOF
chmod 700 "$testdir/dbus-run-session"
export calls="$testdir/calls"
export PATH="$testdir:$PATH"
if ! result=$(udroid-gpu --software udroid-gpu --session 2>&1); then
    printf '%s\n' "$result" >&2
    exit 1
fi
printf '%s\n' "$result" | grep -qF '[uDroidGPU] fallback: llvmpipe'
echo 'Simulated fallback passed. The running desktop was not restarted.'
if [ -S /opt/udroid/gpu/vtest.sock ]; then
    test "$(cat "$calls")" = "$(printf 'gpu\nsoftware\n')"
    udroid-gpu --vulkan /opt/udroid/gpu/udroid-gpu-check --vulkan
    udroid-gpu --zink /opt/udroid/gpu/udroid-gpu-check --egl
else
    test "$(cat "$calls")" = software
    if udroid-gpu --check; then exit 1; fi
fi
if udroid-gpu --first-frame 99999999 99999998; then exit 1; fi
if missing=$(udroid-gpu --zink 2>&1); then exit 1; fi
test "$missing" = "Expected a command"
echo 'uDroid GPU launcher checks OK'
