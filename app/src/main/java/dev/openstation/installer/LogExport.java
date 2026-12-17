package dev.openstation.installer;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.regex.Pattern;

final class LogExport {
    private static final int REQUEST = 44;
    private static final String PENDING = "logExport.pending";
    private static final Pattern SECRET = Pattern.compile(
            "(?iu)(?:\\b(?:\\w*(?:password|passwd|passphrase|psk|token|access_token|refresh_token)\\w*|"
                    + "authorization|cookie|пароль|токен)\\b[\"']?\\s*[:=]|\\b(?:Bearer|OAuth)\\s+).*"
    );
    private String pending;

    void start(Activity activity, CharSequence visibleLog) {
        if (pending != null) return;
        if (visibleLog.length() == 0) {
            notice(activity, "Журнал пуст");
            return;
        }
        pending = redact(visibleLog.toString());
        String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(new Date());
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType("text/plain")
                .putExtra(Intent.EXTRA_TITLE, "OpenStation-" + stamp + ".txt");
        try {
            activity.startActivityForResult(intent, REQUEST);
        } catch (RuntimeException e) {
            pending = null;
            notice(activity, "Не удалось открыть выбор файла");
        }
    }

    static String redact(String log) {
        return SECRET.matcher(log).replaceAll("[скрыто]");
    }

    void save(Bundle state) {
        if (pending != null) state.putString(PENDING, pending);
    }

    void restore(Bundle state) {
        if (state != null) pending = state.getString(PENDING);
    }

    boolean handleResult(Activity activity, int request, int result, Intent data) {
        if (request != REQUEST) return false;
        String snapshot = pending;
        pending = null;
        if (result != Activity.RESULT_OK) return true;
        Uri uri = data == null ? null : data.getData();
        if (snapshot == null || uri == null || !"content".equals(uri.getScheme())) {
            notice(activity, "Не удалось сохранить журнал. Повторите экспорт.");
            return true;
        }
        Context app = activity.getApplicationContext();
        new Thread(() -> {
            try (OutputStream out = app.getContentResolver().openOutputStream(uri, "wt")) {
                if (out == null) throw new IOException("No output stream");
                out.write(snapshot.getBytes(StandardCharsets.UTF_8));
            } catch (IOException | RuntimeException e) {
                notice(app, "Ошибка записи журнала. Проверьте доступ и свободное место.");
                return;
            }
            notice(app, "Журнал сохранён");
        }, "log-export").start();
        return true;
    }

    private static void notice(Context context, String message) {
        new Handler(Looper.getMainLooper()).post(() ->
                Toast.makeText(context, message, Toast.LENGTH_LONG).show());
    }
}
