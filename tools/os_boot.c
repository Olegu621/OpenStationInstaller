#include <errno.h>
#include <fcntl.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/types.h>
#include <sys/wait.h>
#include <unistd.h>

#define SELINUX_ENFORCE_PATH "/sys/fs/selinux/enforce"
#define MALI_DEV_PATH "/dev/mali0"
#define PERMISSIVE_BIN "/odm/bin/permissive"
#define FLIP_ADDR_0921 "0x291352c"
#define BOOT_SCRIPT "/data/local/openstation/os_boot.sh"
#define BOOT_LOG "/data/local/openstation/os-boot.log"

static volatile sig_atomic_t g_stop = 0;
static volatile pid_t g_child_pid = -1;

static void on_stop_signal(int sig) {
    (void)sig;
    g_stop = 1;
    pid_t child = g_child_pid;
    if (child > 0) {
        kill(-child, SIGTERM);
        kill(child, SIGTERM);
    }
}

static int is_permissive(void) {
    int fd = open(SELINUX_ENFORCE_PATH, O_RDONLY);
    if (fd < 0) {
        return 0;
    }
    char c = '\0';
    ssize_t n = read(fd, &c, 1);
    close(fd);
    return (n == 1 && c == '0') ? 1 : 0;
}

static int wait_for_mali(void) {
    for (int i = 0; i < 45 && !g_stop; i++) {
        if (access(MALI_DEV_PATH, F_OK) == 0) {
            return i;
        }
        sleep(2);
    }
    return -1;
}

static void run_permissive_args(char *const argv[]) {
    pid_t pid = fork();
    if (pid < 0) {
        return;
    }
    if (pid == 0) {
        int devnull = open("/dev/null", O_RDWR);
        if (devnull >= 0) {
            dup2(devnull, STDIN_FILENO);
            dup2(devnull, STDOUT_FILENO);
            dup2(devnull, STDERR_FILENO);
            if (devnull > STDERR_FILENO) {
                close(devnull);
            }
        }
        char *envp[] = {(char *)"PATH=/sbin:/system/bin:/vendor/bin:/odm/bin", NULL};
        execve(PERMISSIVE_BIN, argv, envp);
        _exit(127);
    }

    int status = 0;
    while (waitpid(pid, &status, 0) < 0) {
        if (errno != EINTR) {
            return;
        }
        if (g_stop) {
            kill(pid, SIGTERM);
        }
    }
}

static int ensure_permissive(int *out_flips) {
    int flips = 0;
    for (int attempt = 0; attempt < 24 && !g_stop; attempt++) {
        if (is_permissive()) {
            *out_flips = flips;
            return 1;
        }
        flips++;
        if (attempt < 14) {
            char *flip_argv[] = {
                (char *)PERMISSIVE_BIN,
                (char *)"esc-flip",
                (char *)FLIP_ADDR_0921,
                (char *)"1",
                (char *)"0",
                NULL
            };
            run_permissive_args(flip_argv);
        } else {
            char *scan_argv[] = {
                (char *)PERMISSIVE_BIN,
                (char *)"esc-permissive",
                NULL
            };
            run_permissive_args(scan_argv);
        }
        if (is_permissive()) {
            *out_flips = flips;
            return 1;
        }
        sleep(2);
    }
    *out_flips = flips;
    return is_permissive();
}

static void write_log_header(int log_fd, int mali_waits, int flips, int perm_ok) {
    if (log_fd < 0) {
        return;
    }
    char buf[160];
    int len = snprintf(buf, sizeof(buf),
                       "[os-boot] pid=%d uid=%u mali_waits=%d flips=%d permissive=%d\n",
                       (int)getpid(), (unsigned)getuid(), mali_waits, flips, perm_ok ? 1 : 0);
    if (len > 0) {
        (void)write(log_fd, buf, (size_t)len);
    }
}

int main(void) {
    signal(SIGPIPE, SIG_IGN);

    struct sigaction sa;
    memset(&sa, 0, sizeof(sa));
    sa.sa_handler = on_stop_signal;
    sigemptyset(&sa.sa_mask);
    sigaction(SIGTERM, &sa, NULL);
    sigaction(SIGINT, &sa, NULL);

    int mali_waits = wait_for_mali();
    int flips = 0;
    int perm_ok = ensure_permissive(&flips);
    if (g_stop) {
        return 0;
    }

    for (int wait_s = 0; wait_s < 30 && !g_stop; wait_s++) {
        if (access(BOOT_SCRIPT, R_OK) == 0) {
            break;
        }
        sleep(1);
    }
    if (g_stop || access(BOOT_SCRIPT, R_OK) != 0) {
        return perm_ok ? 0 : 1;
    }

    int log_fd = open(BOOT_LOG, O_WRONLY | O_CREAT | O_TRUNC, 0644);
    write_log_header(log_fd, mali_waits, flips, perm_ok);

    pid_t pid = fork();
    if (pid < 0) {
        if (log_fd >= 0) {
            close(log_fd);
        }
        return 1;
    }
    if (pid == 0) {
        setpgid(0, 0);
        int devnull = open("/dev/null", O_RDONLY);
        if (devnull >= 0) {
            dup2(devnull, STDIN_FILENO);
            if (devnull > STDERR_FILENO) {
                close(devnull);
            }
        }
        if (log_fd >= 0) {
            dup2(log_fd, STDOUT_FILENO);
            dup2(log_fd, STDERR_FILENO);
            if (log_fd > STDERR_FILENO) {
                close(log_fd);
            }
        }
        char *argv[] = {(char *)"/system/bin/sh", (char *)BOOT_SCRIPT, NULL};
        char *envp[] = {
            (char *)"PATH=/sbin:/system/sbin:/system/bin:/system/xbin:/vendor/bin:/odm/bin",
            (char *)"HOME=/data/local/openstation",
            NULL
        };
        execve("/system/bin/sh", argv, envp);
        _exit(127);
    }

    if (log_fd >= 0) {
        close(log_fd);
    }
    g_child_pid = pid;

    int status = 0;
    while (waitpid(pid, &status, 0) < 0) {
        if (errno != EINTR) {
            break;
        }
    }
    g_child_pid = -1;
    return 0;
}
