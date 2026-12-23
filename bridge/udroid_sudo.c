// SPDX-License-Identifier: GPL-3.0-or-later
/*
 * udroid-sudo: Lightweight setuid-root sudo replacement for chroot-ng (--fake-id=1000:1000 --setuid-root --setgid-root).
 *
 * Stock /usr/bin/sudo refuses to run under --fake-id=1000:1000 because /etc/sudoers appears
 * owned by uid 1000. Because chroot-ng elevates any 06755 binary to fake euid=0/egid=0 on exec,
 * this wrapper promotes ruid/euid/suid & rgid/egid/sgid to target user (default root 0:0) cleanly.
 */

#define _GNU_SOURCE
#include <errno.h>
#include <pwd.h>
#include <stdbool.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

static void usage(void) {
    fprintf(stderr, "Usage: sudo [-i|-s] [-E] [-H] [-n] [-u user] [--] command [args...]\n");
}

int main(int argc, char **argv) {
    bool login_shell = false;
    bool run_shell = false;
    bool preserve_env = false;
    const char *target_user = "root";

    int i = 1;
    while (i < argc && argv[i][0] == '-' && argv[i][1] != '\0') {
        const char *arg = argv[i];
        if (strcmp(arg, "--") == 0) {
            i++;
            break;
        }
        if (strcmp(arg, "-h") == 0 || strcmp(arg, "--help") == 0) {
            usage();
            return 0;
        }
        if (strcmp(arg, "-V") == 0 || strcmp(arg, "--version") == 0) {
            printf("uDroid sudo 1.0 (chroot-ng setuid-root)\n");
            return 0;
        }
        if (strcmp(arg, "-v") == 0 || strcmp(arg, "-k") == 0 || strcmp(arg, "-K") == 0) {
            return 0;
        }
        if (strcmp(arg, "-u") == 0 && i + 1 < argc) {
            target_user = argv[++i];
            i++;
            continue;
        }
        if (strcmp(arg, "-g") == 0 && i + 1 < argc) {
            i += 2;
            continue;
        }
        if (strcmp(arg, "-p") == 0 && i + 1 < argc) {
            i += 2;
            continue;
        }
        /* Handle combined short flags like -iE, -nE, -H, -s */
        bool valid = true;
        for (size_t k = 1; arg[k] != '\0'; k++) {
            switch (arg[k]) {
                case 'i': login_shell = true; break;
                case 's': run_shell = true; break;
                case 'E': preserve_env = true; break;
                case 'H': break;
                case 'n': break;
                case 'b': break;
                case 'A': break;
                default: valid = false; break;
            }
        }
        if (!valid) {
            break;
        }
        i++;
    }

    if (!login_shell && !run_shell && i >= argc) {
        usage();
        return 1;
    }

    uid_t uid = 0;
    gid_t gid = 0;
    const char *home = "/root";
    const char *shell = "/bin/bash";
    struct passwd *pw = getpwnam(target_user);
    if (pw) {
        uid = pw->pw_uid;
        gid = pw->pw_gid;
        if (pw->pw_dir && pw->pw_dir[0]) home = pw->pw_dir;
        if (pw->pw_shell && pw->pw_shell[0]) shell = pw->pw_shell;
    } else if (strcmp(target_user, "root") != 0) {
        char *end = NULL;
        long parsed = strtol(target_user, &end, 10);
        if (end && *end == '\0' && parsed >= 0) {
            uid = (uid_t)parsed;
            gid = (gid_t)parsed;
        } else {
            fprintf(stderr, "sudo: unknown user: %s\n", target_user);
            return 1;
        }
    }

    if (setresgid(gid, gid, gid) != 0) {
        fprintf(stderr, "sudo: setresgid(%u) failed: %s (euid=%u)\n",
                (unsigned)gid, strerror(errno), (unsigned)geteuid());
        return 1;
    }
    if (setresuid(uid, uid, uid) != 0) {
        fprintf(stderr, "sudo: setresuid(%u) failed: %s (euid=%u)\n",
                (unsigned)uid, strerror(errno), (unsigned)geteuid());
        return 1;
    }

    if (!preserve_env) {
        setenv("USER", target_user, 1);
        setenv("LOGNAME", target_user, 1);
        setenv("HOME", home, 1);
        setenv("PATH", "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin", 1);
    }

    if (access(shell, X_OK) != 0) shell = "/bin/sh";

    if (login_shell) {
        if (chdir(home) != 0) { /* ignore */ }
        if (i >= argc) {
            char *sh_argv[] = { (char *)"-bash", NULL };
            if (strcmp(shell, "/bin/sh") == 0) sh_argv[0] = (char *)"-sh";
            execv(shell, sh_argv);
            perror("sudo: execv");
            return 127;
        }
    } else if (run_shell && i >= argc) {
        char *sh_argv[] = { (char *)shell, NULL };
        execv(shell, sh_argv);
        perror("sudo: execv");
        return 127;
    }

    execvp(argv[i], &argv[i]);
    fprintf(stderr, "sudo: %s: %s\n", argv[i], strerror(errno));
    return (errno == ENOENT) ? 127 : 126;
}
