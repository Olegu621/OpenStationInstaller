package dev.openstation.installer;

import java.io.IOException;

/** Validate the final state reported by phase2.sh on its original shell channel. */
final class Phase2Result {
    static final String NO_REPLY = "Фаза 2: нет подтверждения завершения от ADB. "
            + "Приложения могли установиться. Автоматического повтора не будет.";

    private Phase2Result() {}

    static void verify(int exitCode, String stdout) throws IOException {
        if (exitCode < 0) {
            throw new IOException(NO_REPLY);
        }
        String[] lines = stdout.replace("\r", "").split("\n");
        if (exitCode != 0) {
            String detail = lines.length == 0 ? "" : lines[lines.length - 1];
            throw new IOException("Фаза 2 завершилась с ошибкой (код " + exitCode + "). " + detail);
        }

        // The last seven lines form one snapshot. Never combine earlier log lines
        // or a partial snapshot with a success marker from another command.
        int start = lines.length - 7;
        if (start < 0 || !lines[lines.length - 1].equals("[phase2] PHASE2_DONE")) {
            throw new IOException("Фаза 2: не получен полный итоговый отчёт.");
        }
        if (!lines[start].matches("AB_IME=package:/\\S*com\\.openstation\\.ime\\S*\\.apk")
                || !lines[start + 1].matches("AB_LAUNCHER=package:/\\S*com\\.openstation\\.launcher\\S*\\.apk")) {
            throw new IOException("Фаза 2: не подтверждены пути обоих APK.");
        }
        if (!component(lines[start + 2], "AB_DEFAULT_IME=com.openstation.ime/",
                "com.openstation.ime", ".OpenStationImeService")) {
            throw new IOException("Фаза 2: не подтверждён выбор клавиатуры OpenStation.");
        }
        if (!component(lines[start + 3], "AB_HOME=com.openstation.launcher/",
                "com.openstation.launcher", ".MainActivity")) {
            throw new IOException("Фаза 2: не подтверждён выбор домашнего экрана OpenStation.");
        }
        if (!lines[start + 4].matches("AB_DAEMON=[1-9][0-9]*( [1-9][0-9]*)*")) {
            throw new IOException("Фаза 2: не подтверждён запуск openstationd.");
        }
        if (!lines[start + 5].equals("AB_PANEL=1")) {
            throw new IOException("Фаза 2: не подтверждена панель :8080.");
        }
    }

    private static boolean component(String line, String prefix, String pkg, String name) {
        return line.equals(prefix + name) || line.equals(prefix + pkg + name);
    }
}
