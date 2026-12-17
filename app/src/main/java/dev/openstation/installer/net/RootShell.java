package dev.openstation.installer.net;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

/**
 * Minimal root command runner for the privileged network helpers.
 *
 * <p>Every command runs as {@code su -c <command>}. {@link #run} never throws: a missing
 * {@code su}, a timeout, or an interrupt is reported through the returned {@link Result}.</p>
 */
public final class RootShell {

    /** Maximum bytes captured from each of stdout/stderr; extra output is drained and dropped. */
    private static final int OUTPUT_CAP_BYTES = 16 * 1024;

    /** Exit code used when the command did not finish in time (coreutils timeout convention). */
    private static final int TIMEOUT_EXIT_CODE = 124;

    private RootShell() {
    }

    public static final class Result {
        public final int code;
        public final String output;
        public final String error;

        public Result(int code, String output, String error) {
            this.code = code;
            this.output = output == null ? "" : output;
            this.error = error == null ? "" : error;
        }
    }

    /**
     * Runs {@code command} through {@code su -c}. Waits at most {@code timeoutSeconds};
     * on timeout the process is killed and the error field contains {@code Command timed out}.
     */
    public static Result run(String command, int timeoutSeconds) {
        if (command == null) {
            return new Result(-1, "", "Command is null");
        }
        int timeout = Math.max(1, timeoutSeconds);

        Process process = null;
        ByteArrayOutputStream stdout = new ByteArrayOutputStream();
        ByteArrayOutputStream stderr = new ByteArrayOutputStream();
        Thread stdoutReader = null;
        Thread stderrReader = null;
        try {
            process = new ProcessBuilder("su", "-c", command).start();
            closeQuietly(process.getOutputStream());
            stdoutReader = drainThread("root-shell-stdout", process.getInputStream(), stdout);
            stderrReader = drainThread("root-shell-stderr", process.getErrorStream(), stderr);
            stdoutReader.start();
            stderrReader.start();

            if (!process.waitFor(timeout, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                try {
                    process.waitFor(1, TimeUnit.SECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
                // Closing the pipes unblocks reader threads even when a descendant kept
                // the write end open after su itself was killed.
                closeProcessStreams(process);
                joinQuietly(stdoutReader);
                joinQuietly(stderrReader);
                String capturedError = text(stderr);
                String error = capturedError.isEmpty()
                        ? "Command timed out"
                        : "Command timed out\n" + capturedError;
                return new Result(TIMEOUT_EXIT_CODE, text(stdout), error);
            }

            joinQuietly(stdoutReader);
            joinQuietly(stderrReader);
            return new Result(process.exitValue(), text(stdout), text(stderr));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            if (process != null) {
                process.destroyForcibly();
                closeProcessStreams(process);
            }
            joinQuietly(stdoutReader);
            joinQuietly(stderrReader);
            return new Result(-1, text(stdout), "Interrupted");
        } catch (Exception e) {
            if (process != null) {
                process.destroyForcibly();
                closeProcessStreams(process);
            }
            joinQuietly(stdoutReader);
            joinQuietly(stderrReader);
            String message = e.getMessage();
            return new Result(-1, text(stdout),
                    e.getClass().getName() + (message == null ? "" : ": " + message));
        }
    }

    private static void closeProcessStreams(Process process) {
        closeQuietly(process.getOutputStream());
        closeQuietly(process.getInputStream());
        closeQuietly(process.getErrorStream());
    }

    /** True when {@code su -c id} succeeds and reports uid 0. */
    public static boolean available() {
        Result result = run("id", 10);
        return result.code == 0 && result.output.contains("uid=0");
    }

    /** POSIX single-quote quoting, safe for arbitrary strings (including quotes/newlines). */
    public static String quote(String value) {
        if (value == null || value.isEmpty()) {
            return "''";
        }
        return "'" + value.replace("'", "'\\''") + "'";
    }

    private static Thread drainThread(String name, InputStream stream, ByteArrayOutputStream sink) {
        Thread thread = new Thread(() -> drain(stream, sink), name);
        thread.setDaemon(true);
        return thread;
    }

    /**
     * Reads the stream to EOF so the child never blocks on a full pipe, but keeps only the
     * first {@link #OUTPUT_CAP_BYTES} bytes.
     */
    private static void drain(InputStream stream, ByteArrayOutputStream sink) {
        byte[] buffer = new byte[8192];
        int captured = 0;
        try {
            int read;
            while ((read = stream.read(buffer)) != -1) {
                if (captured < OUTPUT_CAP_BYTES) {
                    int take = Math.min(read, OUTPUT_CAP_BYTES - captured);
                    sink.write(buffer, 0, take);
                    captured += take;
                }
            }
        } catch (IOException ignored) {
            // The process was killed or exited while we were reading.
        } finally {
            closeQuietly(stream);
        }
    }

    private static void joinQuietly(Thread thread) {
        if (thread == null || thread == Thread.currentThread()) {
            return;
        }
        try {
            thread.join(2000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static String text(ByteArrayOutputStream sink) {
        if (sink == null) {
            return "";
        }
        return new String(sink.toByteArray(), StandardCharsets.UTF_8);
    }

    private static void closeQuietly(OutputStream stream) {
        if (stream == null) {
            return;
        }
        try {
            stream.close();
        } catch (IOException ignored) {
        }
    }

    private static void closeQuietly(InputStream stream) {
        if (stream == null) {
            return;
        }
        try {
            stream.close();
        } catch (IOException ignored) {
        }
    }
}
