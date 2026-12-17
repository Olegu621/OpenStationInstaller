#include <errno.h>
#include <fcntl.h>
#include <signal.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/types.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

#define SELINUX_ENFORCE_PATH "/sys/fs/selinux/enforce"
#define MALI_DEV_PATH "/dev/mali0"
#define PERMISSIVE_BIN "/odm/bin/permissive"
#define FLIP_ADDR_0921 "0x291352c"
#define BOOT_SCRIPT "/data/local/openstation/os_boot.sh"
#define BOOT_LOG "/data/local/openstation/os-boot.log"
/* /data/local/openstation is system_data_file, which the adbd domain cannot
 * write while SELinux is still Enforcing. /data/local/tmp is shell_data_file,
 * writable from adbd, so every step of the cold-boot chain is visible here
 * even when the permissive flip never succeeds. */
#define EARLY_LOG "/data/local/tmp/os-boot.log"
/* adbd's SELinux policy differs from shell's on resources the Mali helper
 * touches (the kit's rootd runs /odm/bin/permissive through /system/bin/sh to
 * reach the shell domain where phase 1 proved the flip). Executing shell_exec
 * performs the adbd -> shell transition; the helper then runs in that proven
 * domain and its own output is captured in the early log. */
#define SHELL_WRAPPER \
    "echo \"[os-boot] sh uid=$(id -u 2>/dev/null) ctx=$(cat /proc/self/attr/current 2>/dev/null)\"; exec \"$0\" \"$@\""

/* The kit bounds each rootd helper attempt at 10 s; a wedged Mali ioctl must
 * not hold the whole cold-boot chain past phase 2's 4-minute daemon wait. */
#define PERMISSIVE_TIMEOUT_S 10
#define KILL_GRACE_S 2

static volatile sig_atomic_t g_stop = 0;
static volatile sig_atomic_t g_child_pid = -1;
static int g_log_fd = -1;

/* NDK r26's static libc (bionic_elf_tls.cpp) aborts on ARM64 when an
 * executable's PT_TLS segment is underaligned: the Bionic TCB layout needs
 * align(2*sizeof(void*), p_align) >= 64, and lld otherwise emits p_align=8
 * from libc's own TLS. This anchor forces PT_TLS p_align=64 only when the
 * translation unit is compiled with -fno-emulated-tls (NDK clang otherwise
 * lowers __thread to __emutls, which leaves the PT_TLS alignment at 8); the
 * gate-57 hardware run hit the abort at phase-1's os-boot --check. */
__attribute__((used, unused, aligned(64), tls_model("initial-exec")))
static __thread unsigned char g_tls_alignment_anchor;

static long long now_ms(void) {
    struct timespec ts;
    if (clock_gettime(CLOCK_MONOTONIC, &ts) != 0) {
        return 0;
    }
    return (long long)ts.tv_sec * 1000LL + (long long)(ts.tv_nsec / 1000000L);
}

static void log_write_all(int fd, const char *buf, size_t len) {
    while (len > 0) {
        ssize_t n = write(fd, buf, len);
        if (n < 0) {
            if (errno == EINTR) {
                continue;
            }
            return;
        }
        buf += n;
        len -= (size_t)n;
    }
}

static void log_printf(const char *fmt, ...) {
    if (g_log_fd < 0) {
        return;
    }
    char buf[512];
    va_list ap;
    va_start(ap, fmt);
    int n = vsnprintf(buf, sizeof(buf), fmt, ap);
    va_end(ap);
    if (n <= 0) {
        return;
    }
    size_t len = (size_t)n;
    if (len >= sizeof(buf)) {
        len = sizeof(buf) - 1;
    }
    log_write_all(g_log_fd, buf, len);
}

static int open_log_file(const char *path, int flags) {
    int fd;
    do {
        fd = open(path, flags | O_CLOEXEC | O_NOFOLLOW,
                  S_IRUSR | S_IWUSR | S_IRGRP | S_IROTH);
    } while (fd < 0 && errno == EINTR);
    if (fd < 0) {
        return -1;
    }
    /* init starts services with umask(077), so the mode passed to open() would
     * yield 0600. ADB diagnostics run as uid 2000 and must read the log. */
    if (fchmod(fd, S_IRUSR | S_IWUSR | S_IRGRP | S_IROTH) != 0) {
        int saved_errno = errno;
        close(fd);
        errno = saved_errno;
        return -1;
    }
    if (fd <= STDERR_FILENO) {
        int high;
        do {
            high = fcntl(fd, F_DUPFD_CLOEXEC, 3);
        } while (high < 0 && errno == EINTR);
        close(fd);
        return high;
    }
    return fd;
}

static void on_stop_signal(int sig) {
    (void)sig;
    int saved_errno = errno;
    g_stop = 1;
    pid_t child = (pid_t)g_child_pid;
    if (child > 0) {
        kill(-child, SIGTERM);
        kill(child, SIGTERM);
    }
    errno = saved_errno;
}

static void block_stop_signals(sigset_t *old) {
    sigset_t set;
    sigemptyset(&set);
    sigaddset(&set, SIGTERM);
    sigaddset(&set, SIGINT);
    sigprocmask(SIG_BLOCK, &set, old);
}

static void restore_stop_signals(const sigset_t *old) {
    sigprocmask(SIG_SETMASK, old, NULL);
}

static void reset_child_signals(void) {
    signal(SIGTERM, SIG_DFL);
    signal(SIGINT, SIG_DFL);
    signal(SIGPIPE, SIG_DFL);
}

static void selinux_state(char *out, size_t out_size) {
    if (out_size < 1) {
        return;
    }
    snprintf(out, out_size, "unknown");
    int fd = open(SELINUX_ENFORCE_PATH, O_RDONLY | O_CLOEXEC);
    if (fd < 0) {
        return;
    }
    char c = '\0';
    ssize_t n;
    do {
        n = read(fd, &c, 1);
    } while (n < 0 && errno == EINTR);
    close(fd);
    if (n == 1) {
        if (c == '0') {
            snprintf(out, out_size, "Permissive");
        } else if (c == '1') {
            snprintf(out, out_size, "Enforcing");
        }
    }
}

static int is_permissive(void) {
    int fd = open(SELINUX_ENFORCE_PATH, O_RDONLY | O_CLOEXEC);
    if (fd < 0) {
        return 0;
    }
    char c = '\0';
    ssize_t n;
    do {
        n = read(fd, &c, 1);
    } while (n < 0 && errno == EINTR);
    close(fd);
    return (n == 1 && c == '0') ? 1 : 0;
}

static void self_context(char *out, size_t out_size) {
    if (out_size < 1) {
        return;
    }
    snprintf(out, out_size, "unknown");
    int fd = open("/proc/self/attr/current", O_RDONLY | O_CLOEXEC);
    if (fd < 0) {
        return;
    }
    char buf[128];
    ssize_t n;
    do {
        n = read(fd, buf, sizeof(buf) - 1);
    } while (n < 0 && errno == EINTR);
    close(fd);
    if (n > 0) {
        buf[n] = '\0';
        while (n > 0 && (buf[n - 1] == '\n' || buf[n - 1] == '\0')) {
            buf[--n] = '\0';
        }
        if (n > 0) {
            snprintf(out, out_size, "%s", buf);
        }
    }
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

static void log_permissive_status(const char *mode, int status, int timed_out) {
    if (timed_out) {
        log_printf("[os-boot] permissive mode=%s timeout=%ds\n", mode, PERMISSIVE_TIMEOUT_S);
    }
    if (WIFEXITED(status)) {
        int code = WEXITSTATUS(status);
        log_printf("[os-boot] permissive mode=%s exit=%d\n", mode, code);
    } else if (WIFSIGNALED(status)) {
        log_printf("[os-boot] permissive mode=%s signal=%d\n", mode, WTERMSIG(status));
    } else {
        log_printf("[os-boot] permissive mode=%s status=0x%x\n", mode, (unsigned)status);
    }
}

static void run_permissive(const char *mode, const char *arg1, const char *arg2,
                           const char *arg3) {
    sigset_t old_mask;
    block_stop_signals(&old_mask);
    pid_t pid = fork();
    if (pid < 0) {
        int saved_errno = errno;
        restore_stop_signals(&old_mask);
        log_printf("[os-boot] fork failed errno=%d mode=%s\n", saved_errno, mode);
        return;
    }
    if (pid == 0) {
        setpgid(0, 0);
        reset_child_signals();
        restore_stop_signals(&old_mask);
        int devnull = open("/dev/null", O_RDONLY);
        if (devnull >= 0) {
            dup2(devnull, STDIN_FILENO);
            if (devnull > STDERR_FILENO) {
                close(devnull);
            }
        }
        if (g_log_fd >= 0) {
            if (dup2(g_log_fd, STDOUT_FILENO) < 0 || dup2(g_log_fd, STDERR_FILENO) < 0) {
                _exit(126);
            }
            if (g_log_fd > STDERR_FILENO) {
                close(g_log_fd);
            }
            g_log_fd = STDOUT_FILENO;
        }
        const char *perm_args[8];
        int n = 0;
        perm_args[n++] = PERMISSIVE_BIN;
        perm_args[n++] = mode;
        if (arg1 != NULL) {
            perm_args[n++] = arg1;
        }
        if (arg2 != NULL) {
            perm_args[n++] = arg2;
        }
        if (arg3 != NULL) {
            perm_args[n++] = arg3;
        }
        perm_args[n] = NULL;
        char *argv[12];
        int k = 0;
        argv[k++] = (char *)"/system/bin/sh";
        argv[k++] = (char *)"-c";
        argv[k++] = (char *)SHELL_WRAPPER;
        for (int i = 0; i <= n; i++) {
            argv[k++] = (char *)perm_args[i];
        }
        char *envp[] = {(char *)"PATH=/sbin:/system/bin:/vendor/bin:/odm/bin", NULL};
        execve("/system/bin/sh", argv, envp);
        log_printf("[os-boot] execve /system/bin/sh failed errno=%d mode=%s\n", errno, mode);
        _exit(127);
    }

    g_child_pid = pid;
    // Close the fork/exec race so kill(-pid, ...) always names the child's own group.
    setpgid(pid, pid);
    restore_stop_signals(&old_mask);
    if (g_stop) {
        kill(-pid, SIGTERM);
        kill(pid, SIGTERM);
    }

    long long start_ms = now_ms();
    long long term_deadline_ms = -1;
    int timed_out = 0;
    int status = 0;
    for (;;) {
        pid_t r = waitpid(pid, &status, WNOHANG);
        if (r == pid) {
            break;
        }
        if (r < 0 && errno != EINTR) {
            log_printf("[os-boot] waitpid failed errno=%d mode=%s\n", errno, mode);
            g_child_pid = -1;
            return;
        }
        long long now = now_ms();
        if (!timed_out && now - start_ms >= (long long)PERMISSIVE_TIMEOUT_S * 1000LL) {
            timed_out = 1;
            log_printf("[os-boot] permissive mode=%s timed out after %ds\n",
                       mode, PERMISSIVE_TIMEOUT_S);
            kill(-pid, SIGTERM);
            kill(pid, SIGTERM);
            term_deadline_ms = now + (long long)KILL_GRACE_S * 1000LL;
        }
        if (g_stop && term_deadline_ms < 0) {
            kill(-pid, SIGTERM);
            kill(pid, SIGTERM);
            term_deadline_ms = now + (long long)KILL_GRACE_S * 1000LL;
        }
        if (term_deadline_ms >= 0 && now >= term_deadline_ms) {
            log_printf("[os-boot] permissive mode=%s still alive after SIGTERM; SIGKILL\n", mode);
            kill(-pid, SIGKILL);
            kill(pid, SIGKILL);
            long long reap_deadline = now_ms() + (long long)KILL_GRACE_S * 1000LL;
            for (;;) {
                pid_t r2 = waitpid(pid, &status, WNOHANG);
                if (r2 == pid) {
                    g_child_pid = -1;
                    log_permissive_status(mode, status, timed_out);
                    return;
                }
                if (r2 < 0 && errno != EINTR) {
                    log_printf("[os-boot] waitpid after SIGKILL failed errno=%d mode=%s\n",
                               errno, mode);
                    g_child_pid = -1;
                    return;
                }
                if (now_ms() >= reap_deadline) {
                    log_printf("[os-boot] permissive mode=%s reap timeout after SIGKILL\n", mode);
                    g_child_pid = -1;
                    return;
                }
                usleep(50000);
            }
        }
        usleep(100000);
    }
    g_child_pid = -1;
    log_permissive_status(mode, status, timed_out);
}

static int ensure_permissive(int *out_flips) {
    int flips = 0;
    long long begin_ms = now_ms();
    // Keep the whole retry chain bounded: without this cap, 24 wedged attempts at
    // 12 s each plus sleeps could outlast phase 2's daemon wait.
    const long long budget_ms = 150000LL;
    for (int attempt = 0; attempt < 24 && !g_stop
            && now_ms() - begin_ms < budget_ms; attempt++) {
        if (is_permissive()) {
            *out_flips = flips;
            return 1;
        }
        flips++;
        if (attempt < 14) {
            log_printf("[os-boot] attempt=%d mode=esc-flip begin\n", attempt + 1);
            run_permissive("esc-flip", FLIP_ADDR_0921, "1", "0");
        } else {
            log_printf("[os-boot] attempt=%d mode=esc-permissive begin\n", attempt + 1);
            run_permissive("esc-permissive", NULL, NULL, NULL);
        }
        if (is_permissive()) {
            *out_flips = flips;
            log_printf("[os-boot] permissive ok flips=%d\n", flips);
            return 1;
        }
        char state[16];
        selinux_state(state, sizeof(state));
        log_printf("[os-boot] after attempt=%d enforce=%s\n", attempt + 1, state);
        sleep(2);
    }
    *out_flips = flips;
    if (!g_stop && !is_permissive()) {
        log_printf("[os-boot] permissive budget exhausted after %lld ms\n",
                   now_ms() - begin_ms);
    }
    return is_permissive();
}

static void write_log_header(int log_fd, int mali_waits, int flips, int perm_ok) {
    if (log_fd < 0) {
        return;
    }
    char buf[192];
    int len = snprintf(buf, sizeof(buf),
                       "[os-boot] pid=%d uid=%u mali_waits=%d flips=%d permissive=%d early=%s\n",
                       (int)getpid(), (unsigned)getuid(), mali_waits, flips, perm_ok ? 1 : 0,
                       EARLY_LOG);
    if (len > 0) {
        if (len >= (int)sizeof(buf)) {
            len = (int)sizeof(buf) - 1;
        }
        log_write_all(log_fd, buf, (size_t)len);
    }
}

int main(int argc, char **argv) {
    if (argc > 1 && strcmp(argv[1], "--check") == 0) {
        const char msg[] = "os-boot-check ok\n";
        ssize_t w;
        do {
            w = write(STDOUT_FILENO, msg, sizeof(msg) - 1);
        } while (w < 0 && errno == EINTR);
        return w == (ssize_t)(sizeof(msg) - 1) ? 0 : 1;
    }

    struct sigaction sa;
    memset(&sa, 0, sizeof(sa));
    sa.sa_handler = on_stop_signal;
    sigemptyset(&sa.sa_mask);
    sigaction(SIGTERM, &sa, NULL);
    sigaction(SIGINT, &sa, NULL);

    g_log_fd = open_log_file(EARLY_LOG, O_WRONLY | O_CREAT | O_TRUNC | O_APPEND);
    char state[16];
    char ctx[128];
    selinux_state(state, sizeof(state));
    self_context(ctx, sizeof(ctx));
    log_printf("[os-boot] start pid=%d uid=%u enforce=%s ctx=%s early=%s\n",
               (int)getpid(), (unsigned)getuid(), state, ctx, EARLY_LOG);

    int mali_waits = wait_for_mali();
    log_printf("[os-boot] mali_waits=%d stop=%d\n", mali_waits, (int)g_stop);
    int flips = 0;
    int perm_ok = ensure_permissive(&flips);
    selinux_state(state, sizeof(state));
    log_printf("[os-boot] permissive=%d flips=%d enforce=%s stop=%d\n",
               perm_ok, flips, state, (int)g_stop);
    if (g_stop) {
        return 0;
    }
    if (!perm_ok) {
        log_printf("[os-boot] boot_script=skipped reason=not_permissive\n");
        return 1;
    }

    int script_ok = 0;
    int script_errno = 0;
    for (int wait_s = 0; wait_s < 30 && !g_stop; wait_s++) {
        errno = 0;
        if (access(BOOT_SCRIPT, R_OK) == 0) {
            script_ok = 1;
            break;
        }
        script_errno = errno;
        sleep(1);
    }
    log_printf("[os-boot] boot_script=%s errno=%d stop=%d\n",
               script_ok ? "readable" : "unreachable", script_errno, (int)g_stop);
    if (g_stop) {
        return 0;
    }
    if (!script_ok) {
        return 1;
    }

    int log_fd = open_log_file(BOOT_LOG, O_WRONLY | O_CREAT | O_TRUNC);
    write_log_header(log_fd, mali_waits, flips, perm_ok);
    if (log_fd < 0) {
        log_printf("[os-boot] open %s failed errno=%d\n", BOOT_LOG, errno);
    }
    if (g_stop) {
        if (log_fd >= 0) {
            close(log_fd);
        }
        return 0;
    }

    sigset_t old_mask;
    block_stop_signals(&old_mask);
    pid_t pid = fork();
    if (pid < 0) {
        int saved_errno = errno;
        restore_stop_signals(&old_mask);
        log_printf("[os-boot] fork boot script failed errno=%d\n", saved_errno);
        if (log_fd >= 0) {
            close(log_fd);
        }
        return 1;
    }
    if (pid == 0) {
        // Own process group so the timeout/kill path reaches everything the script starts.
        setpgid(0, 0);
        reset_child_signals();
        restore_stop_signals(&old_mask);
        /* rc_block.sh creates boot.log by redirection; keep it readable for
         * phase-2 diagnostics instead of inheriting init's umask(077). */
        umask(022);
        int devnull = open("/dev/null", O_RDONLY);
        if (devnull >= 0) {
            dup2(devnull, STDIN_FILENO);
            if (devnull > STDERR_FILENO) {
                close(devnull);
            }
        }
        if (log_fd >= 0) {
            if (dup2(log_fd, STDOUT_FILENO) < 0 || dup2(log_fd, STDERR_FILENO) < 0) {
                _exit(126);
            }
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
        log_printf("[os-boot] execve boot script failed errno=%d\n", errno);
        _exit(127);
    }

    if (log_fd >= 0) {
        close(log_fd);
    }
    g_child_pid = pid;
    // Close the fork/exec race so kill(-pid, ...) always names the script's own group.
    setpgid(pid, pid);
    restore_stop_signals(&old_mask);
    if (g_stop) {
        kill(-pid, SIGTERM);
        kill(pid, SIGTERM);
    }

    int status = 0;
    long long kill_deadline_ms = -1;
    int reaped = 0;
    for (;;) {
        pid_t r = waitpid(pid, &status, WNOHANG);
        if (r == pid) {
            reaped = 1;
            break;
        }
        if (r < 0 && errno != EINTR) {
            g_child_pid = -1;
            log_printf("[os-boot] waitpid boot script failed errno=%d\n", errno);
            return 1;
        }
        long long now = now_ms();
        if (g_stop && kill_deadline_ms < 0) {
            kill(-pid, SIGTERM);
            kill(pid, SIGTERM);
            kill_deadline_ms = now + (long long)KILL_GRACE_S * 1000LL;
        }
        if (kill_deadline_ms >= 0 && now >= kill_deadline_ms) {
            kill(-pid, SIGKILL);
            kill(pid, SIGKILL);
            long long reap_deadline = now_ms() + (long long)KILL_GRACE_S * 1000LL;
            for (;;) {
                pid_t r2 = waitpid(pid, &status, WNOHANG);
                if (r2 == pid) {
                    reaped = 1;
                    break;
                }
                if ((r2 < 0 && errno != EINTR) || now_ms() >= reap_deadline) {
                    log_printf("[os-boot] boot_script reap timeout after SIGKILL\n");
                    g_child_pid = -1;
                    return 0;
                }
                usleep(50000);
            }
            break;
        }
        usleep(100000);
    }
    g_child_pid = -1;
    if (g_stop) {
        // The script shell may exit on SIGTERM while background members (rc_block.sh's
        // watchdog, openstationd) are still alive in its group; stop openstation_boot
        // must not leave them behind.
        kill(-pid, SIGKILL);
    }
    if (!reaped) {
        log_printf("[os-boot] boot_script was not reaped\n");
        return 1;
    }
    if (WIFEXITED(status)) {
        int code = WEXITSTATUS(status);
        log_printf("[os-boot] boot_script exit=%d\n", code);
        return code == 0 ? 0 : 1;
    }
    if (WIFSIGNALED(status)) {
        log_printf("[os-boot] boot_script signal=%d\n", WTERMSIG(status));
        return g_stop ? 0 : 1;
    }
    log_printf("[os-boot] boot_script status=0x%x\n", (unsigned)status);
    return 1;
}
