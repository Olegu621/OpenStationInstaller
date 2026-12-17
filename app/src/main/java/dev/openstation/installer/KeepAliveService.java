package dev.openstation.installer;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;

import java.util.LinkedHashSet;
import java.util.Set;

/**
 * Holds the process in the foreground while a multi-minute operation is running,
 * so the station reboot wait is not interrupted by the OS.
 *
 * <p>The service is reference-counted by owner: the first {@link #acquire} starts the
 * foreground service, later acquires only refresh it, and the last {@link #release} stops
 * it. A finished download must not tear the FGS out from under a running setup or a
 * manual station check.</p>
 */
public final class KeepAliveService extends Service {
    private static final String TAG = "OpenStationKeepAlive";
    private static final String CHANNEL_ID = "openstation-install";
    private static final int NOTIFICATION_ID = 1001;

    /** Owner names used by the app. */
    static final String OWNER_SETUP = "setup";
    static final String OWNER_OTA = "ota";
    static final String OWNER_IMPORT = "import";
    static final String OWNER_MANUAL = "manual";

    /** Owners currently needing the process in the foreground. */
    private static final Set<String> owners = new LinkedHashSet<>();

    /**
     * Returns an owner token unique to one operation. Releasing a token from an old
     * worker can then never remove the owner of a newer run using the same prefix.
     */
    static String uniqueOwner(String prefix) {
        return prefix + ":" + System.nanoTime();
    }

    private static boolean hasOwner(String prefix) {
        for (String owner : owners) {
            if (owner.equals(prefix) || owner.startsWith(prefix + ":")) {
                return true;
            }
        }
        return false;
    }

    static void acquire(Context context, String owner) {
        if (context == null || owner == null) {
            return;
        }
        // The service call is made under the same lock as the refcount so a concurrent
        // release cannot stop the service between "add owner" and "start".
        synchronized (owners) {
            owners.add(owner);
            try {
                Intent intent = new Intent(context, KeepAliveService.class);
                if (Build.VERSION.SDK_INT >= 26) {
                    context.startForegroundService(intent);
                } else {
                    context.startService(intent);
                }
            } catch (RuntimeException e) {
                // A background FGS start can be refused; the caller keeps running regardless.
                Log.w(TAG, "acquire(" + owner + "): " + e);
            }
        }
    }

    static void release(Context context, String owner) {
        if (context == null || owner == null) {
            return;
        }
        synchronized (owners) {
            owners.remove(owner);
            if (!owners.isEmpty()) {
                return;
            }
            try {
                context.stopService(new Intent(context, KeepAliveService.class));
            } catch (RuntimeException e) {
                Log.w(TAG, "release(" + owner + "): " + e);
            }
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager manager = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID, "Установка OpenStation", NotificationManager.IMPORTANCE_LOW);
            manager.createNotificationChannel(channel);
        }
        Notification notification;
        if (Build.VERSION.SDK_INT >= 26) {
            notification = new Notification.Builder(this, CHANNEL_ID)
                    .setContentTitle("OpenStation Installer")
                    .setContentText(describeOwners())
                    .setSmallIcon(R.drawable.ic_stat_openstation)
                    .setColor(0xFF5CE08B)
                    .setOngoing(true)
                    .build();
        } else {
            notification = new Notification.Builder(this)
                    .setContentTitle("OpenStation Installer")
                    .setContentText(describeOwners())
                    .setSmallIcon(R.drawable.ic_stat_openstation)
                    .setColor(0xFF5CE08B)
                    .setOngoing(true)
                    .build();
        }
        startForeground(NOTIFICATION_ID, notification);
        return START_NOT_STICKY;
    }

    /** Honest notification text: the FGS is only held while an operation needs it. */
    private static String describeOwners() {
        synchronized (owners) {
            if (hasOwner(OWNER_SETUP)) {
                return "Установка OpenStation выполняется…";
            }
            if (hasOwner(OWNER_OTA)) {
                return "Скачивание прошивки 5000000921…";
            }
            if (hasOwner(OWNER_IMPORT)) {
                return "Импорт и проверка прошивки…";
            }
            if (hasOwner(OWNER_MANUAL)) {
                return "Проверка станции…";
            }
        }
        return "OpenStation Installer";
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
