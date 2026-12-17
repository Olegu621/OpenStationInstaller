package dev.openstation.installer;

final class SetupResultText {
    private SetupResultText() {}

    static String format(boolean ok, String message) {
        String detail = message == null ? "" : message;
        if (ok) {
            return "Готово — " + detail;
        }
        // The exploit reached the scan phase and aborted without proving a write-free
        // state (kit wording: "not the Mali reclaim race, so it was not retried").
        // A rerun on the same boot is unsafe; the boot lock stays set.
        if (detail.contains("init_task not confirmed") || detail.contains("cred write failed")) {
            String reason = detail.contains("init_task not confirmed")
                    ? "эксплойт не подтвердил структуру ядра (init_task not confirmed)"
                    : "эксплойт не завершил запись прав процесса (" + detail.trim() + ")";
            return "Ошибка — " + reason + ". "
                    + "В /odm ничего не записано, станция не изменена. "
                    + "Выключите станцию из розетки, включите снова и запустите установку ещё раз.";
        }
        // Android reports the remote port first, then the phone's local port.
        int remotePort = detail.indexOf("(port ");
        if (remotePort >= 0 && detail.startsWith("(port 5555)", remotePort)
                && detail.contains("ECONNREFUSED")) {
            return "Ошибка — подключение к ADB отклонено (порт 5555). "
                    + "Это не обязательно обрыв Wi-Fi. При завершении настройки приложение "
                    + "может выключить созданную им точку доступа. Проверьте сеть в настройках телефона.";
        }
        return "Ошибка — " + detail;
    }
}
