package dev.openstation.installer.ble;

/** Presentation only: a network request is not a BLE acknowledgement. */
public final class SetupReport {
    private int lastStatus = SetupStatus.NONE;

    public synchronized void reset() {
        lastStatus = SetupStatus.NONE;
    }

    public synchronized void record(int code) {
        if (code >= SetupStatus.STARTED && code <= SetupStatus.OK) {
            lastStatus = code;
        }
    }

    public synchronized String failure(int code) {
        String detail = lastStatus == SetupStatus.NONE
                ? "Нет подтверждения подключения от станции."
                : "Предыдущий статус: " + SetupStatus.name(lastStatus) + " (" + lastStatus + ").";
        if (lastStatus == SetupStatus.NETWORK_CONNECT_OK) {
            detail = "Станция подтвердила подключение к Wi-Fi (101).";
        }
        return detail + " Ошибка станции: " + SetupStatus.name(code) + " (" + code + ")."
                + (code == SetupStatus.SOMETHING_WENT_WRONG
                        ? " Станция не уточнила причину. Проверьте настройку в «Доме с Алисой» на обычной сети Wi-Fi."
                        : "");
    }
}
