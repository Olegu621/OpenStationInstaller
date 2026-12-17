package dev.openstation.installer.net.shizuku;

import android.os.Binder;
import android.os.IBinder;
import android.os.IInterface;
import android.os.Parcel;
import android.os.Parcelable;
import android.os.ParcelFileDescriptor;
import android.os.RemoteException;

/**
 * Binder contract between the app process and the Shizuku shell user service.
 *
 * <p>Hand-written instead of AIDL so the module needs no {@code aidl} build feature. The
 * transaction numbers mirror the reference implementation, including the special
 * {@code 16777115} transaction Shizuku sends to a user service when it is removed; the
 * service handles it by shutting down and exiting its process.</p>
 */
public interface IShizukuNetwork extends IInterface {

    String DESCRIPTOR = "dev.openstation.installer.net.shizuku.IShizukuNetwork";

    /**
     * Creates the test network, publishes it, and returns a duplicated TUN file descriptor.
     *
     * @param dnsResolver IPv4 literal the test network advertises as its DNS server
     * @param lifetime    binder whose death tears the test network down
     * @param log         callback that receives human-readable progress messages
     */
    ParcelFileDescriptor prepare(String dnsResolver, IBinder lifetime, IShizukuNetworkLog log)
            throws RemoteException;

    /** Configures and starts the SoftAP bound to the test network; returns status JSON. */
    String startHotspot(String ssid, String password) throws RemoteException;

    /** Current state as JSON (interface, upstream, ready, error, ...). */
    String status() throws RemoteException;

    /**
     * {@code ip -4 neigh show dev <iface>} as shell: the station appears here once it has
     * associated and completed DHCP. Empty string when unavailable.
     */
    String neighbors(String iface) throws RemoteException;

    /**
     * End-to-end check through the test network: hijacked DNS (UDP+TCP), AAAA suppression,
     * ordinary DNS, and plain HTTP {@code /generate_204} served by the local Quasar server.
     * Returns JSON with {@code http} and probe details; throws on a broken tunnel.
     */
    String probe() throws RemoteException;

    /**
     * Association diagnostics while the SoftAP is up: AP interface sysfs counters,
     * {@code ip -4/-6 neigh}, the SoftAP/tethering sections of {@code dumpsys}, and
     * hostapd/wpa_supplicant logcat lines. Returns JSON; large sections are pre-filtered.
     */
    String apTelemetry() throws RemoteException;

    /** Tears down the hotspot and the test network. Keeps the process alive. */
    void stop() throws RemoteException;

    /** Shizuku-initiated shutdown: teardown and process exit. */
    void destroy() throws RemoteException;

    abstract class Stub extends Binder implements IShizukuNetwork {

        private static final int TRANSACTION_prepare = 1;
        private static final int TRANSACTION_startHotspot = 2;
        private static final int TRANSACTION_status = 3;
        private static final int TRANSACTION_neighbors = 4;
        private static final int TRANSACTION_stop = 5;
        private static final int TRANSACTION_probe = 6;
        private static final int TRANSACTION_apTelemetry = 7;
        private static final int TRANSACTION_destroy = 16777115;
        private static final int TRANSACTION_interface = 1598968902;

        public Stub() {
            attachInterface(this, DESCRIPTOR);
        }

        public static IShizukuNetwork asInterface(IBinder binder) {
            if (binder == null) {
                return null;
            }
            IInterface local = binder.queryLocalInterface(DESCRIPTOR);
            if (local instanceof IShizukuNetwork) {
                return (IShizukuNetwork) local;
            }
            return new Proxy(binder);
        }

        @Override
        public IBinder asBinder() {
            return this;
        }

        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags)
                throws RemoteException {
            if (code >= 1 && code <= 0xFFFFFF) {
                data.enforceInterface(DESCRIPTOR);
            }
            if (code == TRANSACTION_interface) {
                reply.writeString(DESCRIPTOR);
                return true;
            }
            switch (code) {
                case TRANSACTION_prepare: {
                    String dnsResolver = data.readString();
                    IBinder lifetime = data.readStrongBinder();
                    IShizukuNetworkLog log =
                            IShizukuNetworkLog.Stub.asInterface(data.readStrongBinder());
                    ParcelFileDescriptor tun = prepare(dnsResolver, lifetime, log);
                    reply.writeNoException();
                    writeDescriptor(reply, tun);
                    return true;
                }
                case TRANSACTION_startHotspot: {
                    String status = startHotspot(data.readString(), data.readString());
                    reply.writeNoException();
                    reply.writeString(status);
                    return true;
                }
                case TRANSACTION_status: {
                    String status = status();
                    reply.writeNoException();
                    reply.writeString(status);
                    return true;
                }
                case TRANSACTION_neighbors: {
                    String neighbors = neighbors(data.readString());
                    reply.writeNoException();
                    reply.writeString(neighbors);
                    return true;
                }
                case TRANSACTION_probe: {
                    String probe = probe();
                    reply.writeNoException();
                    reply.writeString(probe);
                    return true;
                }
                case TRANSACTION_apTelemetry: {
                    String telemetry = apTelemetry();
                    reply.writeNoException();
                    reply.writeString(telemetry);
                    return true;
                }
                case TRANSACTION_stop:
                    stop();
                    reply.writeNoException();
                    return true;
                case TRANSACTION_destroy:
                    destroy();
                    reply.writeNoException();
                    return true;
                default:
                    return super.onTransact(code, data, reply, flags);
            }
        }

        private static void writeDescriptor(Parcel parcel, ParcelFileDescriptor descriptor) {
            if (descriptor == null) {
                parcel.writeInt(0);
            } else {
                parcel.writeInt(1);
                descriptor.writeToParcel(parcel, Parcelable.PARCELABLE_WRITE_RETURN_VALUE);
            }
        }

        private static ParcelFileDescriptor readDescriptor(Parcel parcel) {
            if (parcel.readInt() == 0) {
                return null;
            }
            return ParcelFileDescriptor.CREATOR.createFromParcel(parcel);
        }

        private static final class Proxy implements IShizukuNetwork {

            private final IBinder remote;

            Proxy(IBinder remote) {
                this.remote = remote;
            }

            @Override
            public IBinder asBinder() {
                return remote;
            }

            @Override
            public ParcelFileDescriptor prepare(String dnsResolver, IBinder lifetime,
                                                IShizukuNetworkLog log) throws RemoteException {
                Parcel data = Parcel.obtain();
                Parcel reply = Parcel.obtain();
                try {
                    data.writeInterfaceToken(DESCRIPTOR);
                    data.writeString(dnsResolver);
                    data.writeStrongBinder(lifetime);
                    data.writeStrongBinder(log == null ? null : log.asBinder());
                    remote.transact(TRANSACTION_prepare, data, reply, 0);
                    reply.readException();
                    return readDescriptor(reply);
                } finally {
                    reply.recycle();
                    data.recycle();
                }
            }

            @Override
            public String startHotspot(String ssid, String password) throws RemoteException {
                Parcel data = Parcel.obtain();
                Parcel reply = Parcel.obtain();
                try {
                    data.writeInterfaceToken(DESCRIPTOR);
                    data.writeString(ssid);
                    data.writeString(password);
                    remote.transact(TRANSACTION_startHotspot, data, reply, 0);
                    reply.readException();
                    return reply.readString();
                } finally {
                    reply.recycle();
                    data.recycle();
                }
            }

            @Override
            public String status() throws RemoteException {
                Parcel data = Parcel.obtain();
                Parcel reply = Parcel.obtain();
                try {
                    data.writeInterfaceToken(DESCRIPTOR);
                    remote.transact(TRANSACTION_status, data, reply, 0);
                    reply.readException();
                    return reply.readString();
                } finally {
                    reply.recycle();
                    data.recycle();
                }
            }

            @Override
            public String neighbors(String iface) throws RemoteException {
                Parcel data = Parcel.obtain();
                Parcel reply = Parcel.obtain();
                try {
                    data.writeInterfaceToken(DESCRIPTOR);
                    data.writeString(iface);
                    remote.transact(TRANSACTION_neighbors, data, reply, 0);
                    reply.readException();
                    return reply.readString();
                } finally {
                    reply.recycle();
                    data.recycle();
                }
            }

            @Override
            public String probe() throws RemoteException {
                Parcel data = Parcel.obtain();
                Parcel reply = Parcel.obtain();
                try {
                    data.writeInterfaceToken(DESCRIPTOR);
                    remote.transact(TRANSACTION_probe, data, reply, 0);
                    reply.readException();
                    return reply.readString();
                } finally {
                    reply.recycle();
                    data.recycle();
                }
            }

            @Override
            public String apTelemetry() throws RemoteException {
                Parcel data = Parcel.obtain();
                Parcel reply = Parcel.obtain();
                try {
                    data.writeInterfaceToken(DESCRIPTOR);
                    remote.transact(TRANSACTION_apTelemetry, data, reply, 0);
                    reply.readException();
                    return reply.readString();
                } finally {
                    reply.recycle();
                    data.recycle();
                }
            }

            @Override
            public void stop() throws RemoteException {
                Parcel data = Parcel.obtain();
                Parcel reply = Parcel.obtain();
                try {
                    data.writeInterfaceToken(DESCRIPTOR);
                    remote.transact(TRANSACTION_stop, data, reply, 0);
                    reply.readException();
                } finally {
                    reply.recycle();
                    data.recycle();
                }
            }

            @Override
            public void destroy() throws RemoteException {
                Parcel data = Parcel.obtain();
                Parcel reply = Parcel.obtain();
                try {
                    data.writeInterfaceToken(DESCRIPTOR);
                    remote.transact(TRANSACTION_destroy, data, reply, 0);
                    reply.readException();
                } finally {
                    reply.recycle();
                    data.recycle();
                }
            }
        }
    }
}

/**
 * One-way log callback from the shell user service to the app process.
 *
 * <p>Package-private: both classes live in the same package inside the same APK, and the
 * user service is launched from that APK.</p>
 */
interface IShizukuNetworkLog extends IInterface {

    String DESCRIPTOR = "dev.openstation.installer.net.shizuku.IShizukuNetworkLog";

    void log(String message) throws RemoteException;

    abstract class Stub extends Binder implements IShizukuNetworkLog {

        private static final int TRANSACTION_log = 1;
        private static final int TRANSACTION_interface = 1598968902;

        public Stub() {
            attachInterface(this, DESCRIPTOR);
        }

        public static IShizukuNetworkLog asInterface(IBinder binder) {
            if (binder == null) {
                return null;
            }
            IInterface local = binder.queryLocalInterface(DESCRIPTOR);
            if (local instanceof IShizukuNetworkLog) {
                return (IShizukuNetworkLog) local;
            }
            return new Proxy(binder);
        }

        @Override
        public IBinder asBinder() {
            return this;
        }

        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags)
                throws RemoteException {
            if (code == TRANSACTION_interface) {
                reply.writeString(DESCRIPTOR);
                return true;
            }
            if (code == TRANSACTION_log) {
                data.enforceInterface(DESCRIPTOR);
                log(data.readString());
                reply.writeNoException();
                return true;
            }
            return super.onTransact(code, data, reply, flags);
        }

        private static final class Proxy implements IShizukuNetworkLog {

            private final IBinder remote;

            Proxy(IBinder remote) {
                this.remote = remote;
            }

            @Override
            public IBinder asBinder() {
                return remote;
            }

            @Override
            public void log(String message) throws RemoteException {
                Parcel data = Parcel.obtain();
                Parcel reply = Parcel.obtain();
                try {
                    data.writeInterfaceToken(DESCRIPTOR);
                    data.writeString(message);
                    remote.transact(TRANSACTION_log, data, reply, 0);
                    reply.readException();
                } finally {
                    reply.recycle();
                    data.recycle();
                }
            }
        }
    }
}
