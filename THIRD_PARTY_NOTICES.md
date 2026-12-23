# Third-Party Licenses & Notices

uDroid is licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
It incorporates or is inspired by the following open-source projects:

1. **chroot-ng (`sylirre/fake-chroot-ng`)** — Apache License 2.0
   - Repository: https://github.com/sylirre/fake-chroot-ng
   - Used as the freestanding ARM64 user-space container runtime (`app/lib/arm64-v8a/libchrootng.so`), providing ptrace-free `seccomp(SECCOMP_RET_TRAP) -> SIGSYS` interception, AoT `svc #0` rewriting, userland ELF loading, fake root, link2symlink, System V IPC (`XShm`), `rtnetlink`, and `termios2` emulation.

2. **iDroid (`tiann/iDroid`)** — GNU General Public License v3.0 or later
   - Repository: https://github.com/tiann/iDroid
   - Architectural and UX inspiration for the standalone full-screen desktop panel, sticky immersive display mode, and pull-down desktop control bar.

3. **XZ for Java (`org.tukaani:xz` 1.10)** — Public Domain / 0BSD
   - Homepage: https://tukaani.org/xz/java.html
   - Bundled as `app/libs/xz-1.10.jar` for native streaming `.tar.xz` extraction of ARM64 Linux rootfs images.
