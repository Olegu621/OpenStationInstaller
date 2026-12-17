package dev.openstation.installer;

import java.io.Closeable;
import java.io.IOException;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * Runtime root obtained through the YNDX-0008 kernel exploit bundled by AliceBridge
 * (root-bridge + permissive binaries, assets verified by SHA-256 before use).
 *
 * The kit's own path is `root-bridge esc-shell < script`: after the Mali reclaim the
 * binary execs /system/bin/sh with uid=0 and stdio inherited (its own log line is
 * "shell: exec /system/bin/sh (root, u:r:shell:s0, stdio inherited)"). esc-shell has
 * no READY banner, so the first command doubles as the readiness probe. The shell
 * stays interactive until "exit"; it dies on station reboot, which is expected.
 */
final class RootBridge implements Closeable {
    static final String BASE = "/data/local/tmp/alicebridge-max";

    interface Logger {
        void log(String line);
    }

    private final AdbClient.ShellStream shell;
    private final Logger log;
    private volatile boolean closed;
    private boolean lastCycleNoReclaim;
    private boolean scanReadFailNoReclaim;
    private boolean writePhaseStarted;

    private RootBridge(AdbClient.ShellStream shell, Logger log) {
        this.shell = shell;
        this.log = log;
    }

    /**
     * The documented transient failures of the Mali reclaim race: the worker gives up
     * before touching anything ("NO writes done"), so a full re-run is safe. The kit
     * retries exactly these two lines with backoff (station-max.sh); any other fatal
     * line must not be retried blindly.
     */
    static final class RetryableFailure extends IOException {
        RetryableFailure(String message) {
            super(message);
        }
    }

    /** Transport failure before root-bridge was launched: guaranteed zero remote side effects. */
    static final class PreLaunchTransportException extends IOException {
        PreLaunchTransportException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** Transient ADB stream loss after launching root-bridge before root was confirmed. */
    static final class PostLaunchTransportException extends IOException {
        PostLaunchTransportException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** @param readyTimeoutMs per-attempt bound on the whole escalation, min(remaining budget, 300 s) in practice */
    static RootBridge open(AdbClient adb, Logger log, int readyTimeoutMs) throws Exception {
        // The kit refuses to start over a live second channel and matches four names.
        final AdbClient.ShellResult existing;
        try {
            existing = adb.shell(
                    "ps -A -o PID,NAME 2>/dev/null | grep -E 'root-bridge|esc-bridge|esc36449|cve36449'", 10);
        } catch (IOException e) {
            throw new PreLaunchTransportException(e.getMessage(), e);
        }
        if (!existing.stdout.trim().isEmpty()) {
            throw new IOException("На станции уже работает root-канал (" + existing.stdout.trim()
                    + "). Перезагрузите станцию и повторите, второй экземпляр не запускается.");
        }
        log.log("Запуск root-bridge (эксплойт ядра)… до " + (readyTimeoutMs / 1000) + " с на попытку");
        final AdbClient.ShellStream stream;
        try {
            stream = adb.openShellStream(BASE + "/root-bridge esc-shell");
        } catch (IOException e) {
            throw new PreLaunchTransportException(e.getMessage(), e);
        }
        RootBridge bridge = new RootBridge(stream, log);
        try {
            final String ident;
            try {
                ident = bridge.exec(
                        "id; cat /proc/self/status | grep CapEff; cat /proc/self/attr/current",
                        readyTimeoutMs);
            } catch (RetryableFailure e) {
                throw e;
            } catch (IOException e) {
                String m = e.getMessage();
                if (m != null && m.startsWith("root-bridge: RESULT:")) {
                    throw e;
                }
                if (m != null && (m.contains("обрыв") || m.contains("тайм-аут")
                        || m.contains("закрыт") || m.contains("ADB:"))) {
                    throw new PostLaunchTransportException(m, e);
                }
                throw e;
            }
            if (!ident.contains("uid=0")) {
                throw new IOException("Root worker не подтвердил uid=0: " + ident.trim());
            }
            String sid = "";
            int sidIdx = ident.indexOf("u:r:");
            if (sidIdx >= 0) {
                int end = ident.indexOf('\n', sidIdx);
                sid = (end < 0 ? ident.substring(sidIdx) : ident.substring(sidIdx, end)).trim();
            }
            java.util.regex.Matcher cap = java.util.regex.Pattern
                    .compile("CapEff:\\s*([0-9a-fA-F]+)").matcher(ident);
            if (!cap.find()) {
                throw new IOException("Root worker не показал CapEff: " + ident.trim());
            }
            long caps = Long.parseUnsignedLong(cap.group(1), 16);
            if ((caps & 0x200002L) != 0x200002L) {
                throw new IOException("Root worker без нужных capabilities: 0x"
                        + Long.toHexString(caps));
            }
            if (!sid.contains("u:r:shell:s0") && !sid.contains("u:r:init:s0")) {
                log.log("ВНИМАНИЕ: SELinux-контекст worker: " + sid);
            } else {
                log.log("Root worker готов: uid=0, CapEff=0x" + Long.toHexString(caps) + ", " + sid);
            }
            return bridge;
        } catch (Exception e) {
            bridge.close();
            throw e;
        }
    }

    private static final String[] FATAL_LINES = {
            "RESULT: init_task not confirmed",
            "RESULT: reader bring-up failed",
            "RESULT: scan phase failed",
            "RESULT: image base not found",
            "RESULT: own task not located",
            "RESULT: ESC-SCAN FAILED",
            "RESULT: access fault",
            "RESULT: own cred re-check INVALID",
            "init_task failed live validation",
            "init_taskview read failed",
            "bridge: reader bring-up failed",
            "bridge: worker never became ready",
            "bridge: worker response timeout",
            "bridge: scan phase failed",
            "bridge: cred write failed",
            "bridge: sid write failed",
            "shell: cred write failed",
            "shell: exec failed",
            "shell: read-back check failed",
            "AB_BRIDGE_IO:"
    };

    /**
     * The kit's exact retry rule (hybrid/station-max.sh, bootstrap_transient_failure):
     * retry only when the terminal line is one of the two documented failures and no
     * other RESULT line is present. Both lines mean the worker aborted before writing.
     * `RESULT: init_task not confirmed` is NOT one of them: the scan phase already ran
     * (usually ending in `scan: read fail`), so a write-free state is not proven.
     * The 17:36 and 20:38 runs retried that line and lost adbd at attempt 6-7; the kit
     * stops at the first such result and the flasher doc says power-cycle and retry
     * (НОВЫЕ-МЕТОДЫ.md:208). Package-private for the on-device self-test.
     */
    static boolean isRetryableFailure(String line) {
        return line.contains("RESULT: reader bring-up failed")
                || line.contains("RESULT: scan phase failed; NO writes done")
                || line.contains("bridge: reader bring-up failed")
                || line.contains("bridge: scan phase failed; NO writes done");
    }

    /**
     * When the post-scan write cycle misses its Mali reclaim window ("no reclaim after 24 blocks")
     * before any write primitive maps the credential page, cred write aborts cleanly without
     * modifying kernel memory and can be retried within the bootstrap budget.
     */
    static boolean isCredWriteNoReclaim(String line, boolean noReclaimSeen) {
        return noReclaimSeen
                && (line.contains("shell: cred write failed")
                || line.contains("bridge: cred write failed"));
    }

    /**
     * When the read-only kernel scan hits consecutive Mali reclaim misses ("no reclaim after 24 blocks"
     * followed immediately by "scan: read fail at ..."), root-bridge aborts scanning before locating
     * init_task and emits "RESULT: init_task not confirmed; structural fallback (diagnostic only):"
     * with zero kernel writes performed.
     */
    static boolean isScanReadFailInitTask(String line, boolean scanReadFailSeen, boolean writeStarted) {
        return scanReadFailSeen
                && !writeStarted
                && line.contains("RESULT: init_task not confirmed");
    }

    /** Logs a line and turns the kit's terminal failure lines into exceptions. */
    private void noteLine(String line) throws IOException {
        if (!line.isEmpty()) {
            log.log("  " + line);
        }
        if (lastCycleNoReclaim && line.contains("scan: read fail at ")) {
            scanReadFailNoReclaim = true;
        }
        if (line.contains("init_cred PA") || line.contains("walk: ")
                || line.contains("shell: writing") || line.contains("bridge: writing")
                || line.contains("RESULT: ESC-SCAN OK") || line.contains("scan: 5689 pages")) {
            writePhaseStarted = true;
            scanReadFailNoReclaim = false;
        }
        if (line.contains("no reclaim after 24 blocks")) {
            lastCycleNoReclaim = true;
        } else if (line.contains("ring freed") || line.startsWith("RESULT:") || line.contains("scan: ")) {
            lastCycleNoReclaim = false;
        }
        for (String fatal : FATAL_LINES) {
            if (line.contains(fatal)) {
                if (isRetryableFailure(line)
                        || isCredWriteNoReclaim(line, lastCycleNoReclaim)
                        || isScanReadFailInitTask(line, scanReadFailNoReclaim, writePhaseStarted)) {
                    throw new RetryableFailure("root-bridge: " + line.trim());
                }
                throw new IOException("root-bridge: " + line.trim());
            }
        }
    }

    String exec(String command, int timeoutMs) throws IOException, InterruptedException {
        if (closed) {
            throw new IOException("root-bridge закрыт");
        }
        if (command.indexOf('\n') >= 0 || command.indexOf('\r') >= 0
                || command.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 1800) {
            throw new IOException("Команда root-bridge слишком длинная");
        }
        String marker = "AB_MAX_" + UUID.randomUUID().toString().replace("-", "");
        shell.writeLine(command + "; echo " + marker);
        StringBuilder output = new StringBuilder();
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (true) {
            long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
            if (remainingMs <= 0) {
                throw new IOException("root-bridge: тайм-аут команды: " + command);
            }
            String line = shell.readLine((int) Math.min(Integer.MAX_VALUE, remainingMs));
            if (line == null) {
                throw new IOException("root-bridge: обрыв соединения при выполнении: " + command);
            }
            if (line.contains(marker)) {
                return output.toString();
            }
            noteLine(line);
            output.append(line).append('\n');
            if (output.length() > 2_000_000) {
                throw new IOException("root-bridge: слишком большой вывод команды");
            }
        }
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        try {
            shell.writeLine("exit");
        } catch (Exception ignored) {
        }
        shell.close();
    }
}
