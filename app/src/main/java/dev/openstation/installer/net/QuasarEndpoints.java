package dev.openstation.installer.net;

/**
 * Endpoint configuration for {@link QuasarServer}.
 *
 * <p>Plain data holder: the orchestrator fills these fields before {@link QuasarServer#start()}
 * and may update {@code otaCrc32} / {@code localIp} later; the server reads them per request.</p>
 */
public final class QuasarEndpoints {

    /** Platform path segment the station's OTA client expects. */
    public String platform = "yandexstation_2";

    /** OTA version string reported to the station. */
    public String otaVersion = "5000000921";

    /** CRC32 of the OTA payload, set by the caller before the station asks for updates. */
    public long otaCrc32;

    /** Phone/hotspot IP the station should use (reported as {@code fallbackIp}). */
    public String localIp;

    /**
     * When false, update checks answer "no update" so an already-updated station does not
     * reinstall 921 in a loop. The orchestrator flips this after the station reaches 0921.
     */
    public volatile boolean offerOta = true;
}
