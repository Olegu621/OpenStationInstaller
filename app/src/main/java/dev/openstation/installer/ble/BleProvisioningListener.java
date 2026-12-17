package dev.openstation.installer.ble;

/**
 * Receives events from {@link BleProvisioner}.
 *
 * <p>All callbacks are delivered on the main (UI) thread, so implementations may touch
 * views directly. Callbacks are never invoked after {@link BleProvisioner#stop()} has
 * taken effect, and {@link #onProvisioned(String)} is invoked at most once per run.</p>
 */
public interface BleProvisioningListener {

    /** Human-readable progress line for the setup log. */
    void onLog(String line);

    /**
     * A setup status notification arrived from the station.
     *
     * @param statusCode {@code SetupStatus} value from the station's JSON payload
     * @param name       symbolic name of that value
     */
    void onStatus(int statusCode, String name);

    /**
     * The station reported that it joined the requested network. Sent once, for
     * {@code NETWORK_CONNECT_OK} (101), {@code BACKEND_REGISTER_OK} (102) or
     * {@code CONFIGURATION_FINISHED} (108).
     */
    void onProvisioned(String ssid);

    /** Provisioning failed; the GATT connection (if any) has been closed. */
    void onError(String message, Throwable t);
}
