# Third-Party Licenses & Notices

uDroid is licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
It incorporates or is inspired by the following open-source projects:

1. **chroot-ng (`sylirre/fake-chroot-ng`)** — Apache License 2.0
   - Repository: https://github.com/sylirre/fake-chroot-ng
   - From v0.3.1, the APK uses [chroot-ng 1.6.0](https://github.com/sylirre/fake-chroot-ng/tree/869c42b705e889a487a9503e219fedfab71f4d88) with a [uDroid change to the synthetic CPU counters](bridge/chroot-ng-cpuidle.patch). The build script pins the revision and applies the patch in a temporary directory.
   - Used as the freestanding ARM64 user-space container runtime (`app/lib/arm64-v8a/libchrootng.so`), providing ptrace-free `seccomp(SECCOMP_RET_TRAP) -> SIGSYS` interception, AoT `svc #0` rewriting, userland ELF loading, fake root, link2symlink, System V IPC (`XShm`), `rtnetlink`, and `termios2` emulation.

2. **iDroid (`tiann/iDroid`)** — GNU General Public License v3.0 or later
   - Repository: https://github.com/tiann/iDroid
   - Architectural and UX inspiration for the standalone full-screen desktop panel, sticky immersive display mode, and pull-down desktop control bar.

3. **[virglrenderer 1.3.0](https://gitlab.freedesktop.org/virgl/virglrenderer) and [libepoxy 1.5.10](https://github.com/anholt/libepoxy)** — MIT
   - The Android arm64 host includes libvirglrenderer, the vtest and render servers, and libepoxy. See [COPYING.virglrenderer](app/assets/gpu/COPYING.virglrenderer) and [COPYING.libepoxy](app/assets/gpu/COPYING.libepoxy).

4. **[Mesa 3D](https://docs.mesa3d.org/license.html)** — MIT and other licenses as specified per file
   - The guest uses the patched Mesa 26.2.5 Venus ICD and a separate Wayland EGL/Zink build from [Mesa 25.0.7](https://docs.mesa3d.org/relnotes/25.0.7.html). See [Mesa copyright and license notices](app/assets/gpu/COPYING.mesa).
   - The Android host and guest Venus ICD come from the [DroidDeck Components release](https://github.com/Droid-Deck/DroidDeck-Components/releases/tag/venus-dualsrc-463ba9ef). Thanks to David Cimo and the DroidDeck contributors for the [build recipes and patches](https://github.com/Droid-Deck/DroidDeck/tree/463ba9ef79b2934a9a620e3d8d96b484d341ad75/tools/venus). uDroid omits the optional Mali compatibility layer. [Fetch script](scripts/fetch-venus.sh) and [Zink build script](scripts/build-zink.sh) pin the input hashes.

5. **XtraDeb Apps archive key**
   - The optional Chromium installer uses the public [Launchpad archive key](https://api.launchpad.net/1.0/~xtradeb/+archive/ubuntu/apps) with fingerprint `5301FA4FD93244FBC6F6149982BB6851C64F6880`. [The bundled public key](app/assets/xtradeb.asc) is scoped to that archive using APT's `signed-by` option. Ubuntu and optional applications are downloaded at installation time.
