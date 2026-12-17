import dev.openstation.installer.ble.SetupReport;

public final class SetupReportTest {
    public static void main(String[] args) {
        SetupReport report = new SetupReport();
        for (int status : new int[]{100, 101, 1}) report.record(status);
        String message = report.failure(1);
        if (!message.contains("Wi-Fi (101)") || !message.contains("SOMETHING_WENT_WRONG (1)")
                || !message.contains("не уточнила причину") || message.contains("0921")
                || message.contains("403") || message.contains("регистрац")) {
            throw new AssertionError("100 -> 101 -> 1: " + message);
        }
        report.reset();
        if (!report.failure(1).startsWith("Нет подтверждения")) throw new AssertionError("stale status");
        report.record(102);
        if (!report.failure(1).contains("BACKEND_REGISTER_OK (102)")) throw new AssertionError("102");
        if (!report.failure(3).contains("WRONG_WIFI_PASSWORD (3)")
                || report.failure(3).contains("не уточнила")) throw new AssertionError("specific error");
        System.out.println("SetupReport: 4 PASS");
    }
}
