package dev.openstation.installer;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Single-screen installer: find the station, check it, install OpenStation.
 */
public final class MainActivity extends Activity {
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean cancelRequested = new AtomicBoolean(false);
    private volatile String runOwner;
    private final StringBuilder logBuffer = new StringBuilder();
    private final LogExport logExport = new LogExport();

    private EditText ipInput;
    private View statusDot;
    private TextView statusView;
    private TextView logView;
    private ScrollView logScroll;
    private ProgressBar progressBar;
    private Button findButton;
    private Button checkButton;
    private Button installButton;
    private Button autoButton;
    private Button stopButton;

    private volatile InstallerEngine engine;
    private volatile InstallerEngine.Station foundStation;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Ui.scrimBars(this);
        logExport.restore(savedInstanceState);
        buildUi();
        SharedPreferences prefs = getSharedPreferences("openstation-installer", MODE_PRIVATE);
        String last = prefs.getString("last_ip", "");
        if (!last.isEmpty()) {
            ipInput.setText(last);
        }
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1);
        }
        log("OpenStation Installer 1.0.0");
        log("Телефон и станция должны быть в одной Wi-Fi сети.");
        log("Первый запуск может показать на ТВ запрос «Разрешить отладку» — подтвердите его пультом.");

        String selfTestIp = getIntent().getStringExtra("selftest");
        if (selfTestIp != null && !selfTestIp.isEmpty()) {
            ipInput.setText(selfTestIp);
            doSelfTest(selfTestIp);
        }
    }

    private void doSelfTest(String ip) {
        String owner = begin();
        if (owner == null) {
            return;
        }
        status("Self-test…", Ui.ACCENT);
        io.execute(() -> {
            try {
                InstallerEngine eng = engine();
                checkCancelled();
                eng.selfTest(ip);
                status("Self-test пройден", Ui.ACCENT);
            } catch (Exception e) {
                statusError("Self-test: " + InstallerEngine.brief(e));
                log("ОШИБКА SELF-TEST: " + InstallerEngine.brief(e));
            } finally {
                end(owner);
            }
        });
    }

    // ------------------------------------------------------------------
    // UI
    // ------------------------------------------------------------------

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackground(Ui.background(this));
        int pad = dp(18);
        root.setPadding(pad, dp(22), pad, pad);

        root.addView(header());

        LinearLayout stationCard = Ui.card(this);
        stationCard.addView(Ui.section(this, "СТАНЦИЯ В СЕТИ"));

        ipInput = Ui.field(this, "IP станции (пусто — автопоиск)");
        ipInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        ipInput.setImeOptions(EditorInfo.IME_ACTION_DONE);
        stationCard.addView(ipInput, Ui.margins(
                Ui.lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
                this, 0, 10, 0, 0));

        LinearLayout findRow = new LinearLayout(this);
        findRow.setOrientation(LinearLayout.HORIZONTAL);
        findButton = Ui.secondaryButton(this, "Найти станцию");
        checkButton = Ui.secondaryButton(this, "Проверить");
        addButton(findRow, findButton, 1f);
        addButton(findRow, checkButton, 1f);
        stationCard.addView(findRow, Ui.margins(
                Ui.lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
                this, -4, 10, -4, 0));
        findButton.setOnClickListener(v -> doFind());
        checkButton.setOnClickListener(v -> doCheck());
        root.addView(stationCard, Ui.margins(
                Ui.lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
                this, 0, 16, 0, 0));

        LinearLayout runCard = Ui.card(this);
        LinearLayout statusRow = new LinearLayout(this);
        statusRow.setOrientation(LinearLayout.HORIZONTAL);
        statusRow.setGravity(Gravity.CENTER_VERTICAL);
        statusDot = Ui.dot(this, Ui.ACCENT, 8);
        statusRow.addView(statusDot, Ui.lp(dp(8), dp(8)));
        statusView = Ui.body(this, "Готов к работе", 13, Ui.ACCENT);
        statusView.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        LinearLayout.LayoutParams statusLp = Ui.lp(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        statusLp.leftMargin = dp(10);
        statusRow.addView(statusView, statusLp);
        runCard.addView(statusRow);

        progressBar = Ui.progress(this);
        runCard.addView(progressBar, Ui.margins(
                Ui.lp(ViewGroup.LayoutParams.MATCH_PARENT, dp(8)), this, 0, 14, 0, 0));

        installButton = Ui.primaryButton(this, "Установить OpenStation");
        runCard.addView(installButton, Ui.margins(
                Ui.lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
                this, 0, 14, 0, 0));
        installButton.setOnClickListener(v -> doInstall());

        autoButton = Ui.secondaryButton(this,
                "Автонастройка: сброс → 0921 → OpenStation");
        runCard.addView(autoButton, Ui.margins(
                Ui.lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
                this, 0, 8, 0, 0));
        autoButton.setOnClickListener(v ->
                startActivity(new Intent(this, AutoSetupActivity.class)));

        stopButton = Ui.dangerButton(this, "Отменить установку");
        stopButton.setVisibility(View.GONE);
        runCard.addView(stopButton, Ui.margins(
                Ui.lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
                this, 0, 8, 0, 0));
        stopButton.setOnClickListener(v -> doCancel());

        root.addView(runCard, Ui.margins(
                Ui.lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
                this, 0, 12, 0, 0));

        LinearLayout logCard = Ui.card(this);
        LinearLayout logHeader = new LinearLayout(this);
        logHeader.setOrientation(LinearLayout.HORIZONTAL);
        logHeader.setGravity(Gravity.CENTER_VERTICAL);
        logHeader.addView(Ui.section(this, "ЛОГ"), Ui.lp(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Button downloadLog = Ui.ghostButton(this, "Скачать", Ui.ACCENT);
        downloadLog.setOnClickListener(v -> logExport.start(this, logView.getText()));
        logHeader.addView(downloadLog);
        logCard.addView(logHeader);

        logScroll = new ScrollView(this);
        logScroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        logView = new TextView(this);
        logView.setTextColor(Ui.MUTED);
        logView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        logView.setTypeface(Typeface.MONOSPACE);
        logView.setLineSpacing(dp(3), 1f);
        logView.setPadding(0, dp(10), 0, 0);
        logView.setTextIsSelectable(true);
        logScroll.addView(logView);
        logCard.addView(logScroll, Ui.lp(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        root.addView(logCard, Ui.margins(
                Ui.lp(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f), this, 0, 12, 0, 0));

        setContentView(root);
    }

    private LinearLayout header() {
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);

        Ui.MarkView mark = new Ui.MarkView(this);
        header.addView(mark, Ui.lp(dp(46), dp(46)));

        LinearLayout titles = new LinearLayout(this);
        titles.setOrientation(LinearLayout.VERTICAL);
        titles.addView(Ui.title(this, "OpenStation"));
        LinearLayout.LayoutParams subLp = Ui.lp(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        subLp.topMargin = dp(2);
        titles.addView(Ui.subtitle(this, "Установщик для Station Max · v1.0.0"), subLp);
        LinearLayout.LayoutParams titlesLp = Ui.lp(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        titlesLp.leftMargin = dp(14);
        header.addView(titles, titlesLp);
        return header;
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        logExport.save(outState);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (logExport.handleResult(this, requestCode, resultCode, data)) return;
        super.onActivityResult(requestCode, resultCode, data);
    }

    private void addButton(LinearLayout parent, Button button, float weight) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, weight);
        lp.setMargins(dp(4), 0, dp(4), 0);
        parent.addView(button, lp);
    }

    // ------------------------------------------------------------------
    // Actions
    // ------------------------------------------------------------------

    private void doFind() {
        String owner = begin();
        if (owner == null) {
            return;
        }
        String ip = ipInput.getText().toString().trim();
        status("Поиск станции…", Ui.WARN);
        io.execute(() -> {
            try {
                InstallerEngine eng = engine();
                checkCancelled();
                InstallerEngine.Station station = eng.discover(ip);
                checkCancelled();
                foundStation = station;
                ipInput.post(() -> ipInput.setText(station.ip));
                status("Станция найдена: " + station.ip, Ui.ACCENT);
                log("Найдена станция: " + station.describe());
                log("ADB: " + station.adbIdentity);
                if (station.adbRoot) {
                    log("ADB на станции уже имеет root.");
                } else if (station.exploitBuild()) {
                    log("Станция совместима с эксплойтом (0921 / Android 9 / 4.9.113).");
                } else {
                    log("ADB не root, и сборка не совпадает с поддерживаемой (0921). "
                            + "Установка будет невозможна.");
                }
            } catch (Exception e) {
                statusError("Не найдена: " + InstallerEngine.brief(e));
                log("ОШИБКА: " + InstallerEngine.brief(e));
            } finally {
                end(owner);
            }
        });
    }

    private void doCheck() {
        String owner = begin();
        if (owner == null) {
            return;
        }
        String ip = ipInput.getText().toString().trim();
        status("Проверка станции…", Ui.WARN);
        io.execute(() -> {
            try {
                InstallerEngine eng = engine();
                checkCancelled();
                InstallerEngine.Station station;
                if (foundStation != null && (ip.isEmpty() || foundStation.ip.equals(ip))) {
                    station = foundStation;
                } else if (!ip.isEmpty()) {
                    station = eng.connectAndProbe(ip, 240_000);
                    foundStation = station;
                } else {
                    station = eng.discover("");
                    foundStation = station;
                }
                log("Станция: " + station.describe());
                log("SELinux/ADB: " + station.adbIdentity);
                log("Android SDK: " + station.prop("AB_SDK")
                        + ", ADB UID: " + station.prop("AB_UID"));
                log(station.adbRoot
                        ? "ADB уже root — эксплойт не нужен."
                        : station.exploitBuild()
                        ? "Нужен эксплойт: сборка поддерживается."
                        : "ADB не root, сборка не поддерживается эксплойтом.");
                status("Проверка завершена", Ui.ACCENT);
            } catch (Exception e) {
                statusError("Не отвечает: " + InstallerEngine.brief(e));
                log("ОШИБКА: " + InstallerEngine.brief(e));
            } finally {
                end(owner);
            }
        });
    }

    private void doInstall() {
        String owner = begin();
        if (owner == null) {
            return;
        }
        String ip = ipInput.getText().toString().trim();
        progressBar.setProgress(0);
        status("Установка…", Ui.WARN);
        io.execute(() -> {
            try {
                InstallerEngine eng = engine();
                checkCancelled();
                InstallerEngine.Station station = foundStation;
                if (station == null || (!ip.isEmpty() && !station.ip.equals(ip))) {
                    station = eng.discover(ip);
                    foundStation = station;
                }
                if (eng.isCancelled() || cancelRequested.get()) {
                    throw new Exception("Отменено");
                }
                final String stationIp = station.ip;
                ipInput.post(() -> ipInput.setText(stationIp));
                log("=== Установка OpenStation на " + stationIp + " ===");
                eng.install(station, (percent, stage) -> ui.post(() -> {
                    progressBar.setProgress(percent);
                    status(stage + " · " + percent + "%", Ui.WARN);
                }));
                status("Готово: OpenStation 2.0.3 установлен", Ui.ACCENT);
                log("=== УСТАНОВКА ЗАВЕРШЕНА ===");
            } catch (Exception e) {
                statusError("Ошибка: " + InstallerEngine.brief(e));
                log("ОШИБКА: " + InstallerEngine.brief(e));
            } finally {
                end(owner);
            }
        });
    }

    private void doCancel() {
        // Set before touching the engine: a worker that has not yet created its engine
        // would otherwise create a fresh, uncancelled instance after Stop was pressed.
        cancelRequested.set(true);
        InstallerEngine eng = engine;
        if (eng != null) {
            eng.cancel();
            // A cancelled engine is sticky; the next operation needs a fresh instance.
            engine = null;
        }
        log("Запрошена отмена…");
    }

    private void checkCancelled() throws Exception {
        if (cancelRequested.get()) {
            throw new Exception("Отменено");
        }
    }

    @Override
    protected void onDestroy() {
        cancelRequested.set(true);
        InstallerEngine eng = engine;
        if (eng != null) {
            eng.cancel();
            engine = null;
        }
        io.shutdownNow();
        String owner = runOwner;
        runOwner = null;
        if (running.getAndSet(false) && owner != null) {
            KeepAliveService.release(getApplicationContext(), owner);
        }
        super.onDestroy();
    }

    /** Starts an operation and returns its unique FGS owner token, or null if busy. */
    private String begin() {
        if (!running.compareAndSet(false, true)) {
            log("Дождитесь завершения текущей операции.");
            return null;
        }
        // Foreground service only while a manual operation is actually running. A unique
        // token per operation means a late end() from an old worker cannot release the
        // owner of a newer run (onDestroy already released the old token).
        String owner = KeepAliveService.uniqueOwner(KeepAliveService.OWNER_MANUAL);
        cancelRequested.set(false);
        runOwner = owner;
        KeepAliveService.acquire(getApplicationContext(), owner);
        ui.post(() -> {
            findButton.setEnabled(false);
            checkButton.setEnabled(false);
            installButton.setEnabled(false);
            autoButton.setEnabled(false);
            stopButton.setVisibility(View.VISIBLE);
        });
        return owner;
    }

    private void end(String owner) {
        running.set(false);
        if (owner != null && owner.equals(runOwner)) {
            runOwner = null;
        }
        if (owner != null) {
            KeepAliveService.release(getApplicationContext(), owner);
        }
        ui.post(() -> {
            findButton.setEnabled(true);
            checkButton.setEnabled(true);
            installButton.setEnabled(true);
            autoButton.setEnabled(true);
            stopButton.setVisibility(View.GONE);
        });
    }

    private InstallerEngine engine() throws Exception {
        InstallerEngine e = engine;
        if (e == null) {
            e = new InstallerEngine(this, this::log);
            engine = e;
        }
        return e;
    }

    // ------------------------------------------------------------------
    // Log / status
    // ------------------------------------------------------------------

    private void status(String text, int color) {
        ui.post(() -> {
            if (isFinishing() || isDestroyed()) {
                return;
            }
            statusView.setText(text);
            statusView.setTextColor(color);
            if (statusDot != null) {
                Ui.recolor(statusDot, color);
            }
        });
    }

    private void statusError(String text) {
        status(text, Ui.DANGER);
    }

    private void log(String line) {
        String time = new SimpleDateFormat("HH:mm:ss", Locale.ROOT).format(new Date());
        String formatted = time + "  " + InstallerEngine.sanitize(line) + "\n";
        synchronized (logBuffer) {
            logBuffer.append(formatted);
            if (logBuffer.length() > 160_000) {
                logBuffer.delete(0, logBuffer.length() - 120_000);
            }
        }
        ui.post(() -> {
            if (isFinishing() || isDestroyed()) {
                return;
            }
            String snapshot;
            synchronized (logBuffer) {
                snapshot = logBuffer.toString();
            }
            logView.setText(snapshot);
            logScroll.post(() -> logScroll.fullScroll(View.FOCUS_DOWN));
        });
    }

    private int dp(int value) {
        return Ui.dp(this, value);
    }
}
