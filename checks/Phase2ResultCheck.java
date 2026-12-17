package dev.openstation.installer;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/** Test the Java reader against actual reports from checks/phase2_apps.sh. */
public final class Phase2ResultCheck {
    private static int passed;

    private static void accept(String output) throws IOException {
        Phase2Result.verify(0, output);
        passed++;
    }

    private static void reject(int status, String output, String reason) {
        try {
            Phase2Result.verify(status, output);
        } catch (IOException expected) {
            if (!expected.getMessage().contains(reason)) throw new AssertionError(expected);
            passed++;
            return;
        }
        throw new AssertionError("Accepted invalid reply: " + reason);
    }

    public static void main(String[] args) throws IOException {
        String normal = Files.readString(Path.of(args[0]));
        accept(normal);
        accept(Files.readString(Path.of(args[1])));
        accept(normal.replace("\n", "\r\n"));
        reject(1, Files.readString(Path.of(args[2])), "Подпись");
        reject(1, normal, "код 1");
        reject(-1, normal, Phase2Result.NO_REPLY);
        reject(-1, "", Phase2Result.NO_REPLY);
        reject(0, "", "итоговый отчёт");
        reject(0, "[phase2] PHASE2_DONE\n", "итоговый отчёт");
        reject(0, normal.replace("PHASE2_DONE", "PHASE2_DONE_EXTRA"), "итоговый отчёт");
        reject(0, normal.substring(0, normal.indexOf("AB_HOME=")), "итоговый отчёт");
        reject(0, normal.replace("AB_IME=package:/", "AB_IME=package:"), "пути обоих APK");
        reject(0, normal.replace("AB_LAUNCHER=", "AB_IME="), "пути обоих APK");
        reject(0, normal.replace("AB_IME=package:/apps/com.openstation.ime/base.apk",
                "AB_IME=package:/apps/com.openstation.launcher/base.apk"), "пути обоих APK");
        reject(0, normal.replace("AB_LAUNCHER=package:/apps/com.openstation.launcher/base.apk",
                "AB_LAUNCHER=package:/apps/com.openstation.ime/base.apk"), "пути обоих APK");
        reject(0, normal.replace("AB_IME=package:/apps/com.openstation.ime/",
                "AB_IME=package:/apps/other/"), "пути обоих APK");
        reject(0, normal + "[phase2] trailing\n", "итоговый отчёт");
        reject(0, normal.replace("/.OpenStationImeService", "/.Other"), "выбор клавиатуры");
        reject(0, normal.replace("AB_HOME=com.openstation.launcher/", "AB_HOME=other/"), "выбор домашнего экрана");
        reject(0, normal.replace("AB_DAEMON=123 456", "AB_DAEMON=123 0"), "запуск openstationd");
        reject(0, normal.replace("AB_PANEL=1", "AB_PANEL=0"), "панель :8080");
        reject(0, normal.replace("AB_PANEL=1\n", ""), "пути обоих APK");
        System.out.println("Phase2Result: " + passed + " checks passed");
    }
}
