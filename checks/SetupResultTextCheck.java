package dev.openstation.installer;

public final class SetupResultTextCheck {
    public static void main(String[] args) {
        String refused = "failed to connect to /192.0.2.1 (port 5555) from /192.0.2.2 "
                + "(port 44206) after 5000ms: isConnected failed: ECONNREFUSED (Connection refused)";
        String shown = SetupResultText.format(false, refused);
        if (!shown.contains("ADB") || !shown.contains("точку доступа") || shown.contains("192.0.2.")) {
            throw new AssertionError(shown);
        }
        for (String other : new String[] {
                refused.replace("5555", "443").replace("44206", "5555"),
                refused.replace("ECONNREFUSED", "ETIMEDOUT"), "cancelled"}) {
            if (!SetupResultText.format(false, other).endsWith(other)) throw new AssertionError(other);
        }
        String scanFail = "root-bridge: RESULT: init_task not confirmed; structural fallback (diagnostic only):";
        String scanShown = SetupResultText.format(false, scanFail);
        if (!scanShown.contains("init_task not confirmed")
                || !scanShown.contains("В /odm ничего не записано")
                || !scanShown.contains("розетк")) {
            throw new AssertionError(scanShown);
        }
        String credFail = "root-bridge: shell: cred write failed";
        String credShown = SetupResultText.format(false, credFail);
        if (!credShown.contains("cred write failed")
                || !credShown.contains("В /odm ничего не записано")
                || !credShown.contains("розетк")) {
            throw new AssertionError(credShown);
        }
        if (!SetupResultText.format(true, "OK").equals("Готово — OK")) throw new AssertionError();
        System.out.println("SetupResultText: 7 checks passed");
    }
}
