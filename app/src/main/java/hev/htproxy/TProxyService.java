package hev.htproxy;

public final class TProxyService {
    static {
        System.loadLibrary("hev-socks5-tunnel");
    }

    private TProxyService() {
    }

    public static native long[] TProxyGetStats();

    public static native boolean TProxyIsRunning();

    public static native boolean TProxyStartService(String str, int i);

    public static native boolean TProxyStopService();
}
