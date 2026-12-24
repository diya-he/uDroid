#!/usr/bin/env bash
# Cross-compiles bridge/udroid_bridge.c into an ARM64 ELF binary (app/assets/udroid-bridge-arm64)
# using Ubuntu 22.04 aarch64-linux-gnu-gcc and unversioned stub .so libs (GLIBC >= 2.17/2.34, works on all modern ARM64 distros).
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
ROOT_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
SRC="$ROOT_DIR/bridge/udroid_bridge.c"
OUT="$ROOT_DIR/app/assets/udroid-bridge-arm64"
SYS="${UDROID_SYSROOT:-$ROOT_DIR/build/bridge-sysroot}"
STUBS="$SYS/stubs"

mkdir -p "$SYS/debs" "$STUBS" "$(dirname "$OUT")"

if [ ! -f "$SYS/usr/include/pipewire-0.3/pipewire/pipewire.h" ]; then
  (cd "$SYS/debs" && apt-get download libpipewire-0.3-dev libspa-0.2-dev)
  for d in "$SYS/debs"/*.deb; do dpkg -x "$d" "$SYS"; done
fi

# Generate minimal unversioned ARM64 shared-library link stubs matching runtime SONAMEs
cat > "$STUBS/stub_pw.c" << 'EOF'
void pw_init(void){}
void pw_thread_loop_new(void){}
void pw_thread_loop_get_loop(void){}
void pw_thread_loop_start(void){}
void pw_thread_loop_stop(void){}
void pw_thread_loop_lock(void){}
void pw_thread_loop_unlock(void){}
void pw_thread_loop_destroy(void){}
void pw_context_new(void){}
void pw_context_connect(void){}
void pw_context_destroy(void){}
void pw_core_disconnect(void){}
void pw_properties_new(void){}
void pw_stream_new(void){}
void pw_stream_add_listener(void){}
void pw_stream_connect(void){}
void pw_stream_update_params(void){}
void pw_stream_dequeue_buffer(void){}
void pw_stream_queue_buffer(void){}
void pw_stream_destroy(void){}
void pw_stream_state_as_string(void){}
EOF

cat > "$STUBS/stub_glib.c" << 'EOF'
void g_free(void){}
void g_strdup(void){}
void g_error_free(void){}
void g_main_loop_new(void){}
void g_main_loop_run(void){}
void g_main_loop_quit(void){}
void g_io_channel_unix_new(void){}
void g_io_channel_unix_get_fd(void){}
void g_io_channel_unref(void){}
void g_io_add_watch(void){}
void g_variant_new(void){}
void g_variant_new_string(void){}
void g_variant_new_uint32(void){}
void g_variant_new_boolean(void){}
void g_variant_get(void){}
void g_variant_get_child(void){}
void g_variant_n_children(void){}
void g_variant_get_string(void){}
void g_variant_lookup(void){}
void g_variant_unref(void){}
void g_variant_builder_init(void){}
void g_variant_builder_add(void){}
void g_variant_type_checked_(void){}
EOF

cat > "$STUBS/stub_gio.c" << 'EOF'
void g_settings_new(void){}
void g_settings_get_value(void){}
void g_bus_get_sync(void){}
void g_dbus_connection_call(void){}
void g_dbus_connection_call_finish(void){}
void g_dbus_connection_call_sync(void){}
void g_dbus_connection_signal_subscribe(void){}
EOF

aarch64-linux-gnu-gcc -shared -fPIC -Wl,-soname,libpipewire-0.3.so.0 "$STUBS/stub_pw.c" -o "$STUBS/libpipewire-0.3.so"
aarch64-linux-gnu-gcc -shared -fPIC -Wl,-soname,libglib-2.0.so.0     "$STUBS/stub_glib.c" -o "$STUBS/libglib-2.0.so"
aarch64-linux-gnu-gcc -shared -fPIC -Wl,-soname,libgio-2.0.so.0      "$STUBS/stub_gio.c" -o "$STUBS/libgio-2.0.so"

aarch64-linux-gnu-gcc -O3 -Wall -Wextra -Wno-unused-parameter \
  -I"$SYS/usr/include/pipewire-0.3" \
  -I"$SYS/usr/include/spa-0.2" \
  -I/usr/include/glib-2.0 \
  -I/usr/lib/x86_64-linux-gnu/glib-2.0/include \
  "$SRC" \
  -L"$STUBS" -lpipewire-0.3 -lgio-2.0 -lglib-2.0 -lpthread \
  -o "$OUT"

aarch64-linux-gnu-strip "$OUT"
ls -la "$OUT"
aarch64-linux-gnu-readelf -d "$OUT" | grep NEEDED

# Also compile setuid-root udroid-sudo wrapper for chroot-ng (--fake-id=1000:1000 --setuid-root)
SUDO_SRC="$ROOT_DIR/bridge/udroid_sudo.c"
SUDO_OUT="$ROOT_DIR/app/assets/udroid-sudo-arm64"
aarch64-linux-gnu-gcc -O2 -Wall -Wextra "$SUDO_SRC" -o "$SUDO_OUT"
aarch64-linux-gnu-strip "$SUDO_OUT"
ls -la "$SUDO_OUT"

# Single-view readback for the Ubuntu 26.04 GNOME compositor.
aarch64-linux-gnu-gcc -O3 -Wall -Wextra -Werror -fPIC -shared -s -Wl,-z,relro,-z,now \
  "$ROOT_DIR/bridge/udroid_capture.c" -o "$ROOT_DIR/app/assets/gpu/libudroid_capture.so" -ldl
