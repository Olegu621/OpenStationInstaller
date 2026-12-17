package dev.openstation.installer;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import java.security.SecureRandom;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;

import dev.openstation.installer.net.RootShell;
import dev.openstation.installer.net.shizuku.ShizukuNetwork;
import dev.openstation.installer.ota.OtaDownloader;
import dev.openstation.installer.ota.OtaRepository;
import rikka.shizuku.Shizuku;

/**
 * One screen for the fully automatic pipeline: hotspot credentials and the OTA package,
 * then a start button that hands the work to {@link SetupOrchestrator}.
 *
 * <p>The orchestrator and the OTA downloader live in static holders so a configuration
 * change (rotation) does not kill an 884 MB download or a 90-minute OTA wait; a new
 * Activity instance re-attaches itself as the current listener.</p>
 */
public final class AutoSetupActivity extends Activity {
    private static final int REQ_PERMISSIONS = 42;
    private static final int RC_OTA = 43;

    /**
     * The station joins this exact hotspot, so the SSID is a constant: letting the user
     * rename it only created a mismatch risk and had no effect on the pipeline.
     */
    private static final String HOTSPOT_SSID = "OpenStation";
    private static final String PREF_PENDING_WIFI_PASSWORD = "pending_wifi_password";

    private static final int BG = Ui.BG_TOP;
    private static final int CARD = Ui.SURFACE;
    private static final int TEXT = Ui.TEXT;
    private static final int MUTED = Ui.MUTED;
    private static final int ACCENT = Ui.ACCENT;
    private static final int DANGER = Ui.DANGER;

    /** Survives Activity recreation while a run is in progress. */
    private static SetupOrchestrator sharedOrchestrator;
    /** Survives Activity recreation while the OTA download is in progress. */
    private static volatile OtaDownloader sharedDownloader;
    /** Current sink for downloader callbacks; replaced when the Activity is recreated. */
    private static volatile OtaDownloader.Listener downloadListener;
    /**
     * Set when the single button started a run that needed the firmware first; the download
     * completion then continues into the setup without another tap.
     */
    private static volatile boolean pendingStart;
    /** Terminal setup result kept until a live Activity shows it after recreation. */
    private static volatile boolean pendingResult;
    private static volatile boolean pendingResultOk;
    private static volatile String pendingResultMessage;
    /** Set when the user leaves the screen so a cancelled run's result is not shown later. */
    private static volatile boolean discardPendingResult;

    /** Guards the shared downloader slot against cleanup races between runs. */
    private static final Object DOWNLOAD_LOCK = new Object();

    /**
     * Builds a downloader whose listener clears the static slot only if this exact
     * downloader is still the active one. OtaDownloader keeps running=true until its
     * terminal callback returns, so identity-clearing keeps a dying run from dropping a
     * newer downloader while preserving the single-writer .part invariant.
     */
    private static OtaDownloader newDownloader(OtaRepository repo, Context appContext) {
        AtomicReference<OtaDownloader> self = new AtomicReference<>();
        OtaDownloader.Listener forwarder = new OtaDownloader.Listener() {
            @Override
            public void onProgress(long read, long total) {
                OtaDownloader.Listener sink = downloadListener;
                if (sink != null) {
                    sink.onProgress(read, total);
                }
            }

            @Override
            public void onDone() {
                clearDownloaderSlot(self.get());
                OtaDownloader.Listener sink = downloadListener;
                if (sink != null) {
                    // Keep OWNER_OTA until the UI callback had a chance to take OWNER_SETUP:
                    // releasing here first would leave a backgrounded Activity with no
                    // foreground service when doStart() runs on Android 12+.
                    sink.onDone();
                } else {
                    KeepAliveService.release(appContext, KeepAliveService.OWNER_OTA);
                }
            }

            @Override
            public void onError(Exception e) {
                clearDownloaderSlot(self.get());
                KeepAliveService.release(appContext, KeepAliveService.OWNER_OTA);
                OtaDownloader.Listener sink = downloadListener;
                if (sink != null) {
                    sink.onError(e);
                }
            }
        };
        OtaDownloader downloader = new OtaDownloader(repo, forwarder);
        self.set(downloader);
        return downloader;
    }

    /** Compare-and-clear by identity; a dying run must never clear a newer downloader. */
    private static void clearDownloaderSlot(OtaDownloader downloader) {
        synchronized (DOWNLOAD_LOCK) {
            if (sharedDownloader == downloader) {
                sharedDownloader = null;
            }
        }
    }

    /** Result of the background root/Shizuku probe. */
    private static final class ModeState {
        final boolean root;
        final boolean shizukuPing;
        final boolean shizukuGranted;

        ModeState(boolean root, boolean shizukuPing, boolean shizukuGranted) {
            this.root = root;
            this.shizukuPing = shizukuPing;
            this.shizukuGranted = shizukuGranted;
        }
    }

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final StringBuilder logBuffer = new StringBuilder();
    private final LogExport logExport = new LogExport();
    /** Daemon thread: a recreated Activity must not leave a probe thread behind. */
    private final ExecutorService modeProbe = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "openstation-mode-probe");
        thread.setDaemon(true);
        return thread;
    });

    /** Survives rotation: the import must finish even if the Activity is recreated. */
    private static volatile ExecutorService ioExecutor;
    /** Import state is process-wide, so a recreated Activity cannot start a second one. */
    private static volatile boolean importing;
    /** Currently visible instance, so a background import reports to the new Activity. */
    private static volatile AutoSetupActivity currentInstance;

    private volatile SetupOrchestrator orchestrator;
    private volatile OtaRepository otaRepo;
    private volatile ModeState modeState = new ModeState(false, false, false);
    private volatile boolean modeProbeRunning;
    private volatile boolean setupFinished;
    private PowerManager.WakeLock wakeLock;

    /** Set once the runtime dialog was used; tells a plain denial from "don't ask again". */
    private volatile boolean permissionsRequested;
    /** Keeps the blocked-permission dialog from stacking on repeated presses. */
    private boolean permissionDialogShown;

    /** Permission result from the Shizuku manager; refreshes the Start gate. */
    private final Shizuku.OnRequestPermissionResultListener permissionListener =
            (requestCode, grantResult) -> {
                if (requestCode != ShizukuNetwork.REQUEST_PERMISSION_CODE) {
                    return;
                }
                ui.post(() -> {
                    if (dead()) {
                        return;
                    }
                    log(grantResult == PackageManager.PERMISSION_GRANTED
                            ? "Доступ Shizuku выдан."
                            : "Доступ Shizuku отклонён.");
                    refreshModeState();
                });
            };

    private Button startButton;
    private Button cancelButton;
    private Button importButton;
    private Button shizukuButton;
    private TextView modeView;
    private TextView otaStatusView;
    private ProgressBar otaProgress;
    private Ui.StepperView stepper;
    private TextView stageView;
    private TextView logView;
    private ScrollView logScroll;

    /** Stepper state survives Activity recreation so a reattach does not reset the rail. */
    private static volatile int stepDone;
    private static volatile boolean stepFailed;

    private final SetupOrchestrator.Listener setupListener = new SetupOrchestrator.Listener() {
        @Override
        public void onStage(SetupOrchestrator.Stage stage, String detail) {
            ui.post(() -> {
                if (dead()) {
                    return;
                }
                String label = stageLabel(stage);
                stageView.setText(detail == null || detail.isEmpty()
                        ? label : label + " — " + detail);
                stageView.setTextColor(stage == SetupOrchestrator.Stage.FAILED ? DANGER : ACCENT);
                showStep(stage);
            });
        }

        @Override
        public void onLog(String line) {
            log(line);
        }

        @Override
        public void onFinished(boolean ok, String message) {
            if (ok) {
                getApplicationContext()
                        .getSharedPreferences(SetupOrchestrator.PREFS, MODE_PRIVATE)
                        .edit()
                        .remove(PREF_PENDING_WIFI_PASSWORD)
                        .apply();
            }
            if (!dead()) {
                log(ok ? "=== ЗАВЕРШЕНО: " + message + " ===" : "=== ОШИБКА: " + message + " ===");
            }
            pendingResultOk = ok;
            pendingResultMessage = message;
            pendingResult = true;
            SetupOrchestrator finishedOrchestrator = orchestrator;
            ui.post(() -> {
                boolean mine = finishedOrchestrator != null
                        && sharedOrchestrator == finishedOrchestrator
                        && !finishedOrchestrator.isRunning();
                if (mine) {
                    sharedOrchestrator = null;
                }
                if (discardPendingResult) {
                    discardPendingResult = false;
                    pendingResult = false;
                    return;
                }
                AutoSetupActivity target = !dead() ? AutoSetupActivity.this : currentInstance;
                if (target != null && !target.dead()) {
                    target.consumeFinishedResult();
                }
            });
        }
    };

    private final OtaDownloader.Listener downloadCallbacks = new OtaDownloader.Listener() {
        @Override
        public void onProgress(long read, long total) {
            ui.post(() -> {
                if (dead()) {
                    return;
                }
                int percent = total > 0 ? (int) (read * 100 / total) : 0;
                otaProgress.setProgress(percent);
                otaStatusView.setText("Скачивание: " + percent + "% ("
                        + mb(read) + " из " + mb(total) + ")");
                otaStatusView.setTextColor(ACCENT);
            });
        }

        @Override
        public void onDone() {
            ui.post(() -> {
                releaseWakeLock();
                AutoSetupActivity target = !dead() ? AutoSetupActivity.this : currentInstance;
                if (target != null && !target.dead()) {
                    if (target == AutoSetupActivity.this) {
                        log("Прошивка 5000000921 скачана и проверена (SHA-256).");
                    } else {
                        target.releaseWakeLock();
                    }
                    target.refreshOtaState();
                    if (pendingStart) {
                        target.maybeResumePendingStart();
                    }
                }
                // Deferred from the forwarder: doStart() above (if it ran) already took
                // OWNER_SETUP while this owner kept the foreground service alive.
                KeepAliveService.release(getApplicationContext(), KeepAliveService.OWNER_OTA);
            });
        }

        @Override
        public void onError(Exception e) {
            ui.post(() -> {
                releaseWakeLock();
                pendingStart = false;
                if (dead()) {
                    return;
                }
                log("Ошибка загрузки прошивки: " + InstallerEngine.brief(e));
                refreshOtaState();
            });
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        logExport.restore(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        otaRepo = new OtaRepository(getApplicationContext());
        downloadListener = downloadCallbacks;
        currentInstance = this;
        buildUi();
        consumeFinishedResult();
        requestSetupPermissions();
        try {
            Shizuku.addRequestPermissionResultListener(permissionListener);
        } catch (Exception t) {
            log("Shizuku: слушатель результата не зарегистрирован: "
                    + InstallerEngine.brief(t));
        }
        refreshModeState();

        SetupOrchestrator existing = sharedOrchestrator;
        if (existing != null && existing.isRunning()) {
            orchestrator = existing;
            existing.setListener(setupListener);
            stageView.setText("Выполняется…");
            log("Подключился к выполняющейся автонастройке.");
        } else if (existing != null) {
            sharedOrchestrator = null;
        }

        OtaDownloader downloader = sharedDownloader;
        if (downloader != null && downloader.isRunning() && !downloader.isCancelled()) {
            otaStatusView.setText("Скачивание прошивки продолжается…");
            otaStatusView.setTextColor(ACCENT);
            log("Скачивание прошивки 5000000921 продолжается в фоне.");
        } else if (downloader != null && downloader.isRunning()) {
            otaStatusView.setText("Останавливаю загрузку прошивки…");
            otaStatusView.setTextColor(MUTED);
        } else if (downloader != null) {
            clearDownloaderSlot(downloader);
        }
        if (importing) {
            otaStatusView.setText("Импорт прошивки выполняется…");
            otaStatusView.setTextColor(ACCENT);
            log("Импорт прошивки 5000000921 продолжается в фоне.");
        }
        refreshOtaState();
        syncWakeLock();
        maybeResumePendingStart();
        log("OpenStation Installer — автонастройка:"
                + " hotspot → DNS/Quasar → BLE → OTA 0921 → ADB → OpenStation 2.0.3");
    }

    @Override
    protected void onResume() {
        super.onResume();
        // Picks up an import/download that finished while this Activity was recreated or
        // behind the file picker.
        OtaDownloader stale = sharedDownloader;
        if (stale != null && !stale.isRunning()) {
            clearDownloaderSlot(stale);
        }
        refreshOtaState();
        refreshModeState();
        syncWakeLock();
    }

    @Override
    protected void onDestroy() {
        if (currentInstance == this) {
            currentInstance = null;
        }
        try {
            Shizuku.removeRequestPermissionResultListener(permissionListener);
        } catch (Throwable ignored) {
            // Shizuku may not be installed or running.
        }
        releaseWakeLock();
        // A rotation (not finishing) must not leave this instance's probe thread alive.
        modeProbe.shutdown();
        if (isFinishing()) {
            SetupOrchestrator current = orchestrator;
            if (current != null) {
                if (current.isRunning()) {
                    current.cancel();
                }
                // Keep the shared holder while the run is still tearing down: a new start
                // would otherwise overlap resources the old cleanup has not released yet.
                if (!current.isRunning() && sharedOrchestrator == current) {
                    sharedOrchestrator = null;
                }
            }
            OtaDownloader downloader = sharedDownloader;
            if (downloader != null && downloader.isRunning()) {
                downloader.cancel();
                // cancel() fires no terminal callback, so this run's owner would leak.
                KeepAliveService.release(getApplicationContext(), KeepAliveService.OWNER_OTA);
                // Wait for the cancelled worker outside any Activity: once it stops the
                // static slot must be cleared and a reopened Activity refreshed.
                final OtaDownloader cancelled = downloader;
                ui.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        if (cancelled.isRunning()) {
                            ui.postDelayed(this, 500L);
                            return;
                        }
                        clearDownloaderSlot(cancelled);
                        AutoSetupActivity target = currentInstance;
                        if (target != null && !target.dead()) {
                            target.refreshOtaState();
                            target.syncWakeLock();
                        }
                    }
                }, 500L);
            } else if (downloader != null) {
                clearDownloaderSlot(downloader);
            }
            // Leaving the screen abandons the one-button run: a later download completion
            // must not start the pipeline behind the user's back.
            pendingStart = false;
            discardPendingResult = true;
            pendingResult = false;
            if (downloadListener == downloadCallbacks) {
                downloadListener = null;
            }
            shutdownIoIfIdle();
        }
        super.onDestroy();
    }

    // ------------------------------------------------------------------
    // UI
    // ------------------------------------------------------------------

    private void buildUi() {
        // The pipeline has a lot of fixed chrome; a page scroll keeps every screen usable on
        // short phones. The log keeps its own bounded scroll area below.
        ScrollView page = new ScrollView(this);
        page.setFillViewport(true);
        page.setBackground(Ui.background(this));
        page.setOverScrollMode(View.OVER_SCROLL_NEVER);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(18);
        root.setPadding(pad, dp(22), pad, pad);
        page.addView(root, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        root.addView(buildHeader());

        // Station card: the cockpit is one button, so this card only explains what happens.
        LinearLayout card = Ui.card(this);
        card.addView(Ui.section(this, "СТАНЦИЯ"));
        TextView networkHint = Ui.body(this, "Сеть настраивается автоматически: «"
                + HOTSPOT_SSID + "», пароль создаётся на каждый запуск. Станция подключается"
                + " к этой точке доступа сама.", 12, MUTED);
        card.addView(networkHint, Ui.margins(Ui.lp(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
                this, 0, 8, 0, 0));

        modeView = Ui.body(this, "Режим: проверка root/Shizuku…", 12, MUTED);
        card.addView(modeView, Ui.margins(Ui.lp(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
                this, 0, 10, 0, 0));

        shizukuButton = Ui.secondaryButton(this, "Разрешить Shizuku");
        shizukuButton.setVisibility(View.GONE);
        shizukuButton.setOnClickListener(v -> doRequestShizuku());
        card.addView(shizukuButton, Ui.margins(Ui.lp(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
                this, 0, 10, 0, 0));

        root.addView(card, Ui.margins(Ui.lp(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
                this, 0, 16, 0, 0));

        // Firmware card.
        LinearLayout otaCard = Ui.card(this);
        LinearLayout otaHead = new LinearLayout(this);
        otaHead.setOrientation(LinearLayout.HORIZONTAL);
        otaHead.setGravity(Gravity.CENTER_VERTICAL);
        TextView otaTitle = Ui.body(this, "Прошивка 5000000921", 15, TEXT);
        otaTitle.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        otaHead.addView(otaTitle, Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView otaSize = Ui.body(this, "884 МБ", 11, Ui.DIM);
        otaHead.addView(otaSize);
        otaCard.addView(otaHead);

        otaStatusView = Ui.body(this, "Проверка файла прошивки…", 12, MUTED);
        otaCard.addView(otaStatusView, Ui.margins(Ui.lp(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
                this, 0, 6, 0, 0));

        otaProgress = Ui.progress(this);
        otaProgress.setVisibility(View.GONE);
        otaCard.addView(otaProgress, Ui.margins(
                Ui.lp(ViewGroup.LayoutParams.MATCH_PARENT, dp(8)), this, 0, 10, 0, 0));

        // Optional offline path only: the single button downloads by itself when needed.
        importButton = Ui.ghostButton(this, "Или импортировать файл прошивки", MUTED);
        importButton.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        importButton.setOnClickListener(v -> doImport());
        otaCard.addView(importButton, Ui.margins(
                Ui.lp(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT),
                this, 0, 6, 0, 0));

        root.addView(otaCard, Ui.margins(Ui.lp(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
                this, 0, 12, 0, 0));

        // Pipeline stepper: where the run is, at a glance.
        LinearLayout stepCard = Ui.card(this);
        stepCard.addView(Ui.section(this, "ЭТАПЫ УСТАНОВКИ"));
        stepper = new Ui.StepperView(this);
        stepper.setProgress(stepDone, stepFailed);
        stepCard.addView(stepper, Ui.margins(
                Ui.lp(ViewGroup.LayoutParams.MATCH_PARENT, dp(64)), this, 0, 10, 0, 0));
        root.addView(stepCard, Ui.margins(Ui.lp(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
                this, 0, 12, 0, 0));

        LinearLayout buttons = new LinearLayout(this);
        buttons.setOrientation(LinearLayout.HORIZONTAL);
        startButton = Ui.primaryButton(this, "Настроить станцию");
        cancelButton = Ui.secondaryButton(this, "Отмена");
        addButton(buttons, startButton, 1.5f);
        addButton(buttons, cancelButton, 1f);
        startButton.setOnClickListener(v -> onPrimaryAction());
        cancelButton.setOnClickListener(v -> doCancel());
        root.addView(buttons, Ui.margins(Ui.lp(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
                this, -4, 14, -4, 0));

        stageView = Ui.body(this, "Проверка режима…", 13, ACCENT);
        stageView.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        root.addView(stageView, Ui.margins(Ui.lp(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
                this, 0, 10, 0, 0));

        LinearLayout logCard = Ui.card(this);
        LinearLayout logHeader = new LinearLayout(this);
        logHeader.setOrientation(LinearLayout.HORIZONTAL);
        logHeader.setGravity(Gravity.CENTER_VERTICAL);
        logHeader.addView(Ui.section(this, "ЛОГ"), Ui.lp(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Button downloadLog = Ui.ghostButton(this, "Скачать", ACCENT);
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
        logCard.addView(logScroll, Ui.lp(ViewGroup.LayoutParams.MATCH_PARENT, dp(220)));

        root.addView(logCard, Ui.margins(
                Ui.lp(ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT), this, 0, 12, 0, 0));

        setContentView(page);
        // Focus settling (selectable log / buttons) can leave the page mid-scroll right after
        // the first layout; pin it to the header for the first moments so the run button and
        // the pipeline are what the operator sees first.
        page.post(() -> page.scrollTo(0, 0));
        page.postDelayed(() -> page.scrollTo(0, 0), 600);
    }

    private LinearLayout buildHeader() {
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);

        Ui.MarkView mark = new Ui.MarkView(this);
        header.addView(mark, Ui.lp(dp(46), dp(46)));

        LinearLayout titles = new LinearLayout(this);
        titles.setOrientation(LinearLayout.VERTICAL);
        titles.addView(Ui.title(this, "Автонастройка"));
        LinearLayout.LayoutParams subLp = Ui.lp(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        subLp.topMargin = dp(2);
        titles.addView(Ui.subtitle(this, "Hotspot → DNS/Quasar → BLE → OTA → ADB → OpenStation"),
                subLp);
        LinearLayout.LayoutParams titlesLp = Ui.lp(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        titlesLp.leftMargin = dp(14);
        header.addView(titles, titlesLp);
        return header;
    }

    private void addButton(LinearLayout parent, Button button, float weight) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, weight);
        lp.setMargins(dp(4), 0, dp(4), 0);
        parent.addView(button, lp);
    }

    /** Maps a pipeline stage to the stepper rail: the node currently being executed. */
    private static int stepOf(SetupOrchestrator.Stage stage) {
        switch (stage) {
            case HOTSPOT:
                return 0;
            case SERVERS:
                return 1;
            case BLE:
                return 2;
            case WAITING_OTA:
                return 3;
            case ADB:
                return 4;
            case INSTALL:
                return 5;
            case DONE:
                return 6;
            default:
                return -1;
        }
    }

    /** Consumes a terminal setup result kept while no live Activity could show it. */
    private void consumeFinishedResult() {
        if (!pendingResult || dead() || stageView == null) {
            return;
        }
        boolean ok = pendingResultOk;
        String message = pendingResultMessage;
        pendingResult = false;
        orchestrator = null;
        setupFinished = true;
        updateControls();
        showStep(ok ? SetupOrchestrator.Stage.DONE : SetupOrchestrator.Stage.FAILED);
        stageView.setText(SetupResultText.format(ok, message == null ? "" : message));
        stageView.setTextColor(ok ? ACCENT : DANGER);
    }

    private void showStep(SetupOrchestrator.Stage stage) {
        if (stage == SetupOrchestrator.Stage.FAILED) {
            stepFailed = true;
        } else {
            int index = stepOf(stage);
            if (index >= 0) {
                stepDone = index;
                stepFailed = false;
            }
        }
        if (stepper != null) {
            stepper.setProgress(stepDone, stepFailed);
        }
    }

    private static String randomPassword(int length) {
        // Ambiguous glyphs (0/O, 1/l/I) are left out so the password can be read off the screen.
        final String alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789";
        SecureRandom random = new SecureRandom();
        StringBuilder builder = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            builder.append(alphabet.charAt(random.nextInt(alphabet.length())));
        }
        return builder.toString();
    }

    // ------------------------------------------------------------------
    // Control state
    // ------------------------------------------------------------------

    private boolean isDownloading() {
        OtaDownloader downloader = sharedDownloader;
        return downloader != null && downloader.isRunning();
    }

    private boolean setupRunning() {
        SetupOrchestrator current = orchestrator;
        return current != null && current.isRunning();
    }

    /** Refreshes the OTA line (unless a download/import owns it) and every button. */
    private void refreshOtaState() {
        OtaRepository repo = otaRepo;
        boolean ready = repo != null && repo.isReady();
        if (!isDownloading() && !importing && otaStatusView != null) {
            otaStatusView.setText(ready
                    ? "готова: 5000000921.zip (884 МБ, SHA-256 проверен)"
                    : "нет: скачайте 5000000921.zip или импортируйте файл");
            otaStatusView.setTextColor(ready ? ACCENT : MUTED);
        }
        updateControls();
    }

    private void updateControls() {
        if (startButton == null) {
            return;
        }
        boolean setup = setupRunning();
        boolean downloading = isDownloading();
        boolean importRunning = importing;
        boolean busy = setup || downloading || importRunning;

        // One button runs the whole pipeline: it downloads the firmware first when needed.
        startButton.setEnabled(!busy && modeReady());
        startButton.setText(downloading ? "Скачивание прошивки…"
                : (setup ? "Настройка…" : "Настроить станцию"));
        cancelButton.setEnabled(setup || downloading);
        importButton.setEnabled(!busy);
        importButton.setVisibility(busy ? View.GONE : View.VISIBLE);
        otaProgress.setVisibility(downloading ? View.VISIBLE : View.GONE);
    }

    // ------------------------------------------------------------------
    // Root / Shizuku mode
    // ------------------------------------------------------------------

    /** True when a run can start: root present, or Shizuku granted on Android 13+. */
    private boolean modeReady() {
        ModeState state = modeState;
        if (state.root) {
            return true;
        }
        return Build.VERSION.SDK_INT >= 33
                && state.shizukuPing && state.shizukuGranted;
    }

    /** Probes root and Shizuku in the background, then explains the result on the card. */
    private void refreshModeState() {
        if (modeView == null || modeProbeRunning) {
            return;
        }
        modeProbeRunning = true;
        modeProbe.execute(() -> {
            boolean root = RootShell.available();
            boolean ping = false;
            boolean granted = false;
            if (!root && Build.VERSION.SDK_INT >= 33) {
                try {
                    ping = Shizuku.pingBinder();
                    if (ping) {
                        granted = Shizuku.checkSelfPermission()
                                == PackageManager.PERMISSION_GRANTED;
                    }
                } catch (Exception t) {
                    log("Shizuku: проверка доступа не удалась: "
                            + InstallerEngine.brief(t));
                }
            }
            ModeState state = new ModeState(root, ping, granted);
            ui.post(() -> {
                modeProbeRunning = false;
                modeState = state;
                applyModeState();
            });
        });
    }

    private void applyModeState() {
        if (modeView == null || dead()) {
            return;
        }
        ModeState state = modeState;
        if (state.root) {
            modeView.setText("Режим: root (su)");
            modeView.setTextColor(ACCENT);
            shizukuButton.setVisibility(View.GONE);
        } else if (Build.VERSION.SDK_INT < 33) {
            modeView.setText("Режим: Shizuku требует Android 13+ (arm64); root не найден");
            modeView.setTextColor(DANGER);
            shizukuButton.setVisibility(View.GONE);
        } else if (state.shizukuPing && state.shizukuGranted) {
            modeView.setText("Режим: Shizuku (доступ выдан)");
            modeView.setTextColor(ACCENT);
            shizukuButton.setVisibility(View.GONE);
        } else if (state.shizukuPing) {
            modeView.setText("Режим: Shizuku — доступ не выдан");
            modeView.setTextColor(DANGER);
            shizukuButton.setVisibility(View.VISIBLE);
        } else {
            modeView.setText("Режим: нет root и Shizuku не запущен — нужен root "
                    + "или Shizuku (Android 13+)");
            modeView.setTextColor(DANGER);
            shizukuButton.setVisibility(View.GONE);
        }
        updateControls();
        maybeResumePendingStart();
        // Keep the status line honest while idle: a disabled Start must say why, including
        // missing runtime permissions (the mode can be ready while Bluetooth is not granted).
        if (!setupRunning() && !setupFinished) {
            boolean ready = modeReady();
            if (ready && !blePermissionsGranted()) {
                stageView.setText(blePermissionsBlocked()
                        ? "Старт недоступен: разрешения Bluetooth/геолокации запрещены —"
                        + " откройте настройки приложения"
                        : "Старт недоступен: разрешите Bluetooth/геолокацию");
                stageView.setTextColor(DANGER);
            } else {
                stageView.setText(ready ? "Готов к автонастройке" : modeStatusText());
                stageView.setTextColor(ready ? ACCENT : DANGER);
            }
        }
    }

    /** Reason the Start button is disabled, shown under the buttons. */
    private String modeStatusText() {
        ModeState state = modeState;
        if (Build.VERSION.SDK_INT < 33) {
            return "Старт недоступен: нужен root или Android 13+ с Shizuku";
        }
        if (state.shizukuPing) {
            return "Старт недоступен: разрешите доступ к Shizuku";
        }
        return "Старт недоступен: нет root и Shizuku не запущен";
    }

    private void doRequestShizuku() {
        try {
            if (!Shizuku.pingBinder()) {
                log("Shizuku не запущен — запустите Shizuku (или Shevery) и повторите.");
                refreshModeState();
                return;
            }
            if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
                log("Доступ Shizuku уже выдан.");
                refreshModeState();
                return;
            }
            log("Запрашиваю доступ Shizuku…");
            Shizuku.requestPermission(ShizukuNetwork.REQUEST_PERMISSION_CODE);
        } catch (Exception t) {
            log("Запрос доступа Shizuku не удался: " + InstallerEngine.brief(t));
        }
    }

    // ------------------------------------------------------------------
    // Background work plumbing
    // ------------------------------------------------------------------

    /** Shared single-thread executor; recreated after a shutdown, never killed mid-import. */
    private static synchronized ExecutorService io() {
        ExecutorService current = ioExecutor;
        if (current == null || current.isShutdown()) {
            current = Executors.newSingleThreadExecutor();
            ioExecutor = current;
        }
        return current;
    }

    /** Shuts the shared executor down once no import is running, so it cannot leak. */
    private static synchronized void shutdownIoIfIdle() {
        ExecutorService current = ioExecutor;
        if (current != null && !importing) {
            current.shutdown();
            ioExecutor = null;
        }
    }

    /** Keeps the CPU awake while an 884 MB download/import is in flight. */
    private void acquireWakeLock() {
        if (wakeLock != null) {
            return;
        }
        try {
            PowerManager manager = (PowerManager) getSystemService(POWER_SERVICE);
            if (manager == null) {
                log("PowerManager недоступен — загрузка идёт без WakeLock");
                return;
            }
            PowerManager.WakeLock lock = manager.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK, "OpenStation:ota");
            lock.setReferenceCounted(false);
            lock.acquire(3 * 60 * 60 * 1000L);
            wakeLock = lock;
            log("Удерживаю PARTIAL_WAKE_LOCK на время загрузки/импорта (до 3 часов)");
        } catch (RuntimeException e) {
            log("WakeLock: " + InstallerEngine.brief(e));
        }
    }

    private void releaseWakeLock() {
        PowerManager.WakeLock lock = wakeLock;
        wakeLock = null;
        if (lock == null) {
            return;
        }
        try {
            if (lock.isHeld()) {
                lock.release();
            }
        } catch (RuntimeException e) {
            log("WakeLock release: " + InstallerEngine.brief(e));
        }
    }

    /** Re-acquires after rotation and drops the lock when nothing is running. */
    private void syncWakeLock() {
        OtaDownloader downloader = sharedDownloader;
        boolean activeDownload = downloader != null && downloader.isRunning()
                && !downloader.isCancelled();
        if (activeDownload || importing) {
            acquireWakeLock();
        } else {
            releaseWakeLock();
        }
    }

    // ------------------------------------------------------------------
    // OTA download / import
    // ------------------------------------------------------------------

    /**
     * The single button: starts the firmware download when it is missing (and continues
     * into the setup automatically), otherwise starts the setup directly.
     */
    private void onPrimaryAction() {
        if (setupRunning() || isDownloading() || importing) {
            return;
        }
        if (!modeReady()) {
            log("Запуск невозможен: нет root и нет выданного доступа Shizuku"
                    + " (нужен Android 13+).");
            refreshModeState();
            return;
        }
        if (!blePermissionsGranted()) {
            log("Разрешения Bluetooth/геолокации не выданы.");
            if (blePermissionsBlocked()) {
                showPermissionBlockedDialog();
            } else {
                stageView.setText("Старт недоступен: разрешите Bluetooth/геолокацию");
                stageView.setTextColor(DANGER);
                requestSetupPermissions();
            }
            return;
        }
        OtaRepository repo = otaRepo;
        if (repo == null) {
            return;
        }
        if (!repo.isReady()) {
            beginDownload(true);
            return;
        }
        doStart();
    }

    /** Downloads the OTA package; with {@code thenStart} the setup follows on success. */
    private void beginDownload(boolean thenStart) {
        if (importing) {
            log("Импорт прошивки уже выполняется — дождитесь его окончания.");
            return;
        }
        OtaDownloader running;
        synchronized (DOWNLOAD_LOCK) {
            OtaDownloader current = sharedDownloader;
            running = (current != null && current.isRunning()) ? current : null;
        }
        if (running != null) {
            return;
        }
        OtaRepository repo = otaRepo;
        if (repo == null) {
            return;
        }
        if (repo.isReady()) {
            log("Прошивка уже скачана и проверена.");
            refreshOtaState();
            if (thenStart) {
                doStart();
            }
            return;
        }
        pendingStart = thenStart;
        downloadListener = downloadCallbacks;
        KeepAliveService.acquire(getApplicationContext(), KeepAliveService.OWNER_OTA);
        acquireWakeLock();
        OtaDownloader downloader = newDownloader(repo, getApplicationContext());
        synchronized (DOWNLOAD_LOCK) {
            sharedDownloader = downloader;
        }
        downloader.start();
        otaProgress.setProgress(0);
        otaStatusView.setText("Скачивание прошивки 5000000921 (884 МБ)…");
        otaStatusView.setTextColor(ACCENT);
        log("Скачивание прошивки 5000000921 (884 МБ)… по окончании настройка продолжится сама.");
        updateControls();
    }

    private void doImport() {
        if (setupRunning() || isDownloading() || importing) {
            return;
        }
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        try {
            startActivityForResult(intent, RC_OTA);
        } catch (Exception e) {
            log("Не удалось открыть выбор файла: " + InstallerEngine.brief(e));
        }
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        logExport.save(outState);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (logExport.handleResult(this, requestCode, resultCode, data)) return;
        if (requestCode == RC_OTA) {
            if (resultCode == RESULT_OK && data != null && data.getData() != null) {
                Uri uri = data.getData();
                // The 884 MB copy can outlive the picker screen; hold the read grant until
                // the import finishes (released in importOta).
                try {
                    getContentResolver().takePersistableUriPermission(uri,
                            Intent.FLAG_GRANT_READ_URI_PERMISSION);
                } catch (Exception e) {
                    log("Persistable-разрешение на файл не взято: "
                            + InstallerEngine.brief(e));
                }
                importOta(uri);
            } else {
                log("Импорт прошивки отменён.");
            }
            return;
        }
        super.onActivityResult(requestCode, resultCode, data);
    }

    private void importOta(Uri uri) {
        OtaRepository repo = otaRepo;
        if (repo == null) {
            return;
        }
        importing = true;
        KeepAliveService.acquire(getApplicationContext(), KeepAliveService.OWNER_IMPORT);
        acquireWakeLock();
        otaStatusView.setText("Импорт и проверка файла (884 МБ, SHA-256)…");
        otaStatusView.setTextColor(ACCENT);
        updateControls();
        log("Импорт прошивки из " + uri + "…");
        io().execute(() -> {
            String failure = null;
            try {
                repo.importFrom(uri);
            } catch (Exception e) {
                failure = InstallerEngine.brief(e);
            } catch (Throwable t) {
                // An Error must still clear importing/owner state below.
                failure = InstallerEngine.brief(t);
            }
            final String result = failure;
            importing = false;
            ui.post(() -> {
                try {
                    getContentResolver().releasePersistableUriPermission(uri,
                            Intent.FLAG_GRANT_READ_URI_PERMISSION);
                } catch (Exception e) {
                    log("Persistable-разрешение не снято: " + InstallerEngine.brief(e));
                }
                KeepAliveService.release(getApplicationContext(), KeepAliveService.OWNER_IMPORT);
                AutoSetupActivity target = currentInstance;
                if (target != null) {
                    target.releaseWakeLock();
                    target.finishImport(result);
                } else {
                    releaseWakeLock();
                }
                shutdownIoIfIdle();
            });
        });
    }

    /** Reports an import outcome on whichever Activity is currently visible. */
    private void finishImport(String failure) {
        if (dead()) {
            return;
        }
        if (failure == null) {
            log("Прошивка импортирована и проверена (SHA-256).");
        } else {
            log("Импорт не удался: " + failure);
        }
        refreshOtaState();
        maybeResumePendingStart();
    }

    // ------------------------------------------------------------------
    // Setup actions
    // ------------------------------------------------------------------

    /**
     * Resumes a one-button run whose OTA finished while the Activity was being recreated
     * (rotation or a backgrounded destroy/attach gap): the completion callback was posted
     * to the old instance and dropped, but pendingStart stayed set. The mode probe may
     * still be running on onCreate, so applyModeState() calls this again when it lands.
     */
    private void maybeResumePendingStart() {
        if (!pendingStart || setupRunning() || isDownloading() || importing || !modeReady()
                || !blePermissionsGranted()) {
            return;
        }
        OtaRepository repo = otaRepo;
        if (repo == null || !repo.isReady()) {
            return;
        }
        pendingStart = false;
        log("Прошивка готова — продолжаю автонастройку.");
        doStart();
    }

    private void doStart() {
        if (setupRunning()) {
            log("Автонастройка уже выполняется.");
            return;
        }
        if (importing) {
            log("Импорт прошивки ещё выполняется — дождитесь его окончания.");
            return;
        }
        if (!modeReady()) {
            log("Запуск невозможен: нет root и нет выданного доступа Shizuku"
                    + " (нужен Android 13+).");
            refreshModeState();
            return;
        }
        if (!blePermissionsGranted()) {
            log("Разрешения Bluetooth/геолокации не выданы.");
            if (blePermissionsBlocked()) {
                showPermissionBlockedDialog();
            } else {
                stageView.setText("Старт недоступен: разрешите Bluetooth/геолокацию");
                stageView.setTextColor(DANGER);
                requestSetupPermissions();
            }
            return;
        }
        OtaRepository repo = otaRepo;
        if (repo == null || !repo.isReady()) {
            log("Прошивка 5000000921 не готова: сначала скачайте или импортируйте файл.");
            refreshOtaState();
            return;
        }

        SetupOrchestrator.Config config = new SetupOrchestrator.Config();
        config.wifiSsid = HOTSPOT_SSID;
        android.content.SharedPreferences prefs =
                getSharedPreferences(SetupOrchestrator.PREFS, MODE_PRIVATE);
        String savedPass = prefs.getString(PREF_PENDING_WIFI_PASSWORD, null);
        boolean reusedPassword = savedPass != null && savedPass.length() >= 8;
        if (!reusedPassword) {
            savedPass = randomPassword(12);
            prefs.edit().putString(PREF_PENDING_WIFI_PASSWORD, savedPass).apply();
        }
        config.wifiPassword = savedPass;
        // The station joins our hotspot: one credential pair for both sides.
        config.stationSsid = config.wifiSsid;
        config.stationPassword = config.wifiPassword;

        log("Старт: точка доступа «" + config.wifiSsid + "», "
                + (reusedPassword
                ? "используется пароль прошлой незавершённой сессии (станция сможет переподключиться)"
                : "пароль сгенерирован (станция подключится к ней)"));
        // Android 12+ refuses a foreground-service start from a background thread, so take
        // the owner here, on the UI thread, while the Activity is visible. The worker's own
        // acquire is idempotent (owner set); cleanup releases the owner when the run ends.
        discardPendingResult = false;
        pendingResult = false;
        KeepAliveService.acquire(getApplicationContext(), KeepAliveService.OWNER_SETUP);
        try {
            SetupOrchestrator fresh = new SetupOrchestrator(getApplicationContext(), setupListener);
            fresh.start(config);
            orchestrator = fresh;
            sharedOrchestrator = fresh;
            setupFinished = false;
            stepDone = 0;
            stepFailed = false;
            if (stepper != null) {
                stepper.setProgress(0, false);
            }
            stageView.setText("Запуск…");
            stageView.setTextColor(ACCENT);
            updateControls();
        } catch (IllegalArgumentException | IllegalStateException e) {
            // The run never started: give the FGS owner back.
            KeepAliveService.release(getApplicationContext(), KeepAliveService.OWNER_SETUP);
            String message = e.getMessage() == null ? e.toString() : e.getMessage();
            // Keep applyModeState() from replacing this reason with its idle text.
            setupFinished = true;
            log("Не запущено: " + message);
            stageView.setText("Не запущено: " + message);
            stageView.setTextColor(DANGER);
        }
    }

    private void doCancel() {
        // Clear the continuation first: a completed download may already have left the
        // slot while its onDone UI callback is still queued.
        pendingStart = false;
        SetupOrchestrator current = orchestrator;
        if (current != null && current.isRunning()) {
            cancelButton.setEnabled(false);
            stageView.setText("Отмена…");
            log("Отмена: останавливаю BLE, серверы, iptables и точку доступа…");
            current.cancel();
            return;
        }
        OtaDownloader downloader = sharedDownloader;
        if (downloader != null && downloader.isRunning()) {
            pendingStart = false;
            downloader.cancel();
            KeepAliveService.release(getApplicationContext(), KeepAliveService.OWNER_OTA);
            releaseWakeLock();
            log("Загрузка прошивки остановлена; следующий запуск продолжит с места остановки.");
            refreshOtaState();
            // cancel() is asynchronous: a blocked socket read can outlive 1.5 s, so keep
            // refreshing until the worker actually clears running.
            ui.postDelayed(new Runnable() {
                @Override
                public void run() {
                    if (dead()) {
                        return;
                    }
                    refreshOtaState();
                    OtaDownloader current = sharedDownloader;
                    if (current != null && current.isRunning()) {
                        ui.postDelayed(this, 500L);
                    } else if (current != null) {
                        clearDownloaderSlot(current);
                        syncWakeLock();
                        updateControls();
                    }
                }
            }, 500L);
            return;
        }
        OtaDownloader stale = sharedDownloader;
        if (stale != null && !stale.isRunning()) {
            clearDownloaderSlot(stale);
        }
        log("Нет активной автонастройки.");
        refreshOtaState();
    }

    // ------------------------------------------------------------------
    // Permissions
    // ------------------------------------------------------------------

    private void requestSetupPermissions() {
        List<String> missing = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= 31) {
            addMissing(missing, Manifest.permission.BLUETOOTH_SCAN);
            addMissing(missing, Manifest.permission.BLUETOOTH_CONNECT);
        } else {
            addMissing(missing, Manifest.permission.ACCESS_FINE_LOCATION);
        }
        if (Build.VERSION.SDK_INT >= 33) {
            addMissing(missing, Manifest.permission.POST_NOTIFICATIONS);
        }
        if (!missing.isEmpty()) {
            permissionsRequested = true;
            requestPermissions(missing.toArray(new String[0]), REQ_PERMISSIONS);
        }
    }

    private void addMissing(List<String> missing, String permission) {
        if (checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) {
            missing.add(permission);
        }
    }

    private boolean blePermissionsGranted() {
        if (Build.VERSION.SDK_INT >= 31) {
            return granted(Manifest.permission.BLUETOOTH_SCAN)
                    && granted(Manifest.permission.BLUETOOTH_CONNECT);
        }
        return granted(Manifest.permission.ACCESS_FINE_LOCATION);
    }

    private boolean granted(String permission) {
        return checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED;
    }

    /**
     * True when Android will no longer show the permission dialog: a needed permission is
     * denied and the rationale flag is off after we already asked. Requesting again is a
     * no-op then, so the UI must send the user to the system settings instead.
     */
    private boolean blePermissionsBlocked() {
        if (!permissionsRequested) {
            return false; // the system dialog has not been used yet
        }
        if (Build.VERSION.SDK_INT >= 31) {
            return blocked(Manifest.permission.BLUETOOTH_SCAN)
                    || blocked(Manifest.permission.BLUETOOTH_CONNECT);
        }
        return blocked(Manifest.permission.ACCESS_FINE_LOCATION);
    }

    private boolean blocked(String permission) {
        return !granted(permission) && !shouldShowRequestPermissionRationale(permission);
    }

    /** Permanent denial: explain and point at the app settings instead of re-requesting. */
    private void showPermissionBlockedDialog() {
        stageView.setText("Старт недоступен: разрешения Bluetooth/геолокации запрещены —"
                + " откройте настройки приложения");
        stageView.setTextColor(DANGER);
        if (dead() || permissionDialogShown) {
            return;
        }
        permissionDialogShown = true;
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("Нужны разрешения")
                .setMessage("Bluetooth и геолокация запрещены для приложения — без них станция"
                        + " не будет найдена. Откройте настройки приложения и включите"
                        + " «Устройства поблизости» (Bluetooth) и «Местоположение».")
                .setPositiveButton("Открыть настройки", (d, w) -> openAppSettings())
                .setNegativeButton("Отмена", null)
                .create();
        dialog.setOnDismissListener(d -> permissionDialogShown = false);
        dialog.show();
    }

    private void openAppSettings() {
        try {
            startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", getPackageName(), null)));
        } catch (Exception e) {
            log("Не удалось открыть настройки: " + InstallerEngine.brief(e));
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions,
                                           int[] grantResults) {
        if (requestCode != REQ_PERMISSIONS) {
            super.onRequestPermissionsResult(requestCode, permissions, grantResults);
            return;
        }
        StringBuilder result = new StringBuilder("Разрешения:");
        for (int i = 0; i < permissions.length; i++) {
            boolean isGranted = i < grantResults.length
                    && grantResults[i] == PackageManager.PERMISSION_GRANTED;
            String name = permissions[i];
            int dot = name.lastIndexOf('.');
            result.append('\n').append(dot >= 0 ? name.substring(dot + 1) : name)
                    .append(isGranted ? " — выдано" : " — отклонено");
        }
        log(result.toString());
        if (!blePermissionsGranted() && blePermissionsBlocked()) {
            showPermissionBlockedDialog();
        }
        applyModeState();
    }

    // ------------------------------------------------------------------
    // Log / status plumbing
    // ------------------------------------------------------------------

    private String stageLabel(SetupOrchestrator.Stage stage) {
        switch (stage) {
            case IDLE:
                return "Ожидание";
            case HOTSPOT:
                return "Точка доступа";
            case SERVERS:
                return "DNS/Quasar";
            case BLE:
                return "BLE";
            case WAITING_OTA:
                return "Ожидание прошивки";
            case ADB:
                return "ADB";
            case INSTALL:
                return "Установка";
            case DONE:
                return "Готово";
            case FAILED:
                return "Ошибка";
            default:
                return stage.name();
        }
    }

    private static String mb(long bytes) {
        return String.format(Locale.ROOT, "%.0f МБ", bytes / 1048576.0);
    }

    private boolean dead() {
        return isFinishing() || isDestroyed();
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
            if (dead()) {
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
        return Math.round(getResources().getDisplayMetrics().density * value);
    }
}
