// SPDX-License-Identifier: MPL-2.0
package com.tyranor.next.qlie;

import android.Manifest;
import android.app.Activity;
import android.app.ActivityManager;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Sole exported entry point for Tyranor Next. Validates the launch contract, ensures shared-storage
 * access, prepares per-game private state, and starts or resumes {@link QliePlayerActivity} in
 * {@code :game}. Registers no launcher icon and finishes immediately after handoff.
 */
public final class QlieLaunchActivity extends Activity {
    private static final String TAG = "TYN-QLIE";
    private static final int REQUEST_STORAGE = 1001;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private AlertDialog activeDialog;
    private boolean awaitingSettingsReturn;
    private boolean askedLegacyRuntimePermission;
    private boolean launching;
    private boolean inForeground;
    private int launchGeneration;
    private Runnable pendingForegroundDispatch;
    private QlieRunningGame.ExitTarget pendingLaunchTarget;
    private boolean handedOffToPlayer;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        launchGeneration++;
        launch();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        sendPendingLaunchFailureAck();
        setIntent(intent);
        launchGeneration++;
        main.removeCallbacksAndMessages(null);
        dismissActiveDialog();
        awaitingSettingsReturn = false;
        launching = false;
        handedOffToPlayer = false;
        pendingForegroundDispatch = null;
        launch();
    }

    @Override
    protected void onResume() {
        super.onResume();
        inForeground = true;
        if (pendingForegroundDispatch != null) {
            Runnable action = pendingForegroundDispatch;
            pendingForegroundDispatch = null;
            action.run();
            return;
        }
        if (awaitingSettingsReturn) {
            awaitingSettingsReturn = false;
            launch();
        }
    }

    @Override
    protected void onPause() {
        inForeground = false;
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        launchGeneration++;
        pendingForegroundDispatch = null;
        main.removeCallbacksAndMessages(null);
        dismissActiveDialog();
        if (isFinishing() && !handedOffToPlayer) {
            sendPendingLaunchFailureAck();
        }
        io.shutdownNow();
        super.onDestroy();
    }

    private void sendPendingLaunchFailureAck() {
        QlieRunningGame.ExitTarget target = pendingLaunchTarget;
        pendingLaunchTarget = null;
        if (target != null && !handedOffToPlayer) {
            QlieExitAck.send(this, target);
        }
    }

    private static QlieRunningGame.ExitTarget extractTargetFromExtras(Bundle extras) {
        if (extras == null) return null;
        Object pkg = extras.get(QlieContract.EXTRA_EXIT_CALLBACK_PACKAGE);
        Object gameId = extras.get(QlieContract.EXTRA_GAME_ID);
        Object token = extras.get(QlieContract.EXTRA_EXIT_TOKEN);
        if (!(pkg instanceof String) || !(gameId instanceof String) || !(token instanceof String)) {
            return null;
        }
        return QlieRunningGame.ExitTarget.of((String) pkg, (String) gameId, (String) token);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQUEST_STORAGE) {
            launch();
        }
    }

    private void dismissActiveDialog() {
        if (activeDialog != null) {
            if (activeDialog.isShowing()) {
                activeDialog.dismiss();
            }
            activeDialog = null;
        }
    }

    private void launch() {
        if (launching || isFinishing() || isDestroyed()) return;
        dismissActiveDialog();
        Context ui = this;
        String gameName = "";
        try {
            Intent incoming = getIntent();
            Bundle extras = incoming != null && incoming.getExtras() != null
                ? incoming.getExtras()
                : new Bundle();
            if (pendingLaunchTarget == null) {
                pendingLaunchTarget = extractTargetFromExtras(extras);
            }
            Object locale = extras.get(QlieContract.EXTRA_LOCALE);
            ui = QlieHostUi.localized(this, locale instanceof String ? (String) locale : "");
            if (incoming == null || !QlieContract.ACTION_RUN.equals(incoming.getAction())) {
                throw new IllegalArgumentException(ui.getString(R.string.launch_from_tyn));
            }
            QlieLaunchRequest request = QlieLaunchRequest.parse(
                extras::get,
                message -> android.util.Log.w(TAG, message)
            );
            gameName = request.gameName;
            if (!request.gameId.isEmpty()) {
                android.util.Log.d(TAG, "TYN game ID hash=" + Integer.toHexString(request.gameId.hashCode()));
            }

            File root = new File(request.gameDir).getCanonicalFile();
            String canonicalPath = root.getPath();
            if (!QlieLaunchRequest.isAllowedSharedStoragePath(canonicalPath)) {
                throw new IllegalArgumentException(ui.getString(R.string.shared_storage_required));
            }

            if (!hasStorageAccess()) {
                promptStoragePermission(ui, gameName);
                return;
            }

            if (!root.isDirectory() || !root.canRead()) {
                throw new IllegalArgumentException(ui.getString(R.string.unreadable_directory));
            }

            File stateDir = stateDirectoryFor(canonicalPath);
            if (!stateDir.isDirectory() && !stateDir.mkdirs()) {
                throw new IllegalStateException(ui.getString(R.string.state_dir_failed));
            }

            launching = true;
            final int gen = launchGeneration;
            final Context dialogUi = ui;
            final String displayTitle = gameName;
            final String fontSource = request.settings.fontFile;
            final String systemDataSource = request.settings.effectivePcSystemDataFile();
            if (fontSource.isEmpty() && systemDataSource.isEmpty()) {
                dispatchToPlayer(request, canonicalPath, stateDir, "", "", gen);
            } else {
                final Context appContext = getApplicationContext();
                io.execute(() -> {
                    String importedFont = fontSource.isEmpty()
                        ? ""
                        : QlieFontStore.importFont(appContext, fontSource);
                    String importedSystemData = systemDataSource.isEmpty()
                        ? ""
                        : QlieOverlayStore.importSystemData(appContext, systemDataSource);
                    main.post(() -> {
                        if (gen != launchGeneration || isFinishing() || isDestroyed()) return;
                        Runnable handoff = () -> {
                            if (gen != launchGeneration || isFinishing() || isDestroyed()) return;
                            try {
                                dispatchToPlayer(
                                    request,
                                    canonicalPath,
                                    stateDir,
                                    importedFont,
                                    importedSystemData,
                                    gen
                                );
                            } catch (Exception | LinkageError error) {
                                launching = false;
                                showError(dialogUi, displayTitle, error);
                            }
                        };
                        if (inForeground) {
                            handoff.run();
                        } else {
                            pendingForegroundDispatch = handoff;
                        }
                    });
                });
            }
        } catch (Exception | LinkageError error) {
            launching = false;
            showError(ui, gameName, error);
        }
    }

    private void dispatchToPlayer(
        QlieLaunchRequest request,
        String canonicalPath,
        File stateDir,
        String resolvedFontPath,
        String resolvedSystemDataPath,
        int gen
    ) {
        String canonicalSettings = request.settings.canonicalJson();
        String fingerprint = QlieRunningGame.fingerprint(
            canonicalPath,
            resolvedFontPath,
            resolvedSystemDataPath,
            canonicalSettings
        );
        Intent game = new Intent(this, QliePlayerActivity.class);
        game.putExtra(QlieContract.INTERNAL_GAME_DIR, canonicalPath);
        game.putExtra(QlieContract.INTERNAL_STATE_DIR, stateDir.getAbsolutePath());
        game.putExtra(QlieContract.INTERNAL_GAME_ID, request.gameId);
        game.putExtra(QlieContract.INTERNAL_GAME_NAME, request.gameName);
        game.putExtra(QlieContract.INTERNAL_SETTINGS_JSON, canonicalSettings);
        game.putExtra(QlieContract.INTERNAL_HOST_LOCALE, request.locale);
        game.putExtra(QlieContract.INTERNAL_FONT_PATH, resolvedFontPath);
        game.putExtra(QlieContract.INTERNAL_SYSTEM_DATA_PATH, resolvedSystemDataPath);
        game.putExtra(QlieContract.INTERNAL_FINGERPRINT, fingerprint);
        QlieRunningGame.ExitTarget target = QlieRunningGame.ExitTarget.of(
            request.exitCallbackPackage,
            request.gameId,
            request.exitToken
        );
        if (target != null) {
            game.putExtra(QlieContract.INTERNAL_EXIT_TOKEN, target.exitToken);
            game.putExtra(QlieContract.INTERNAL_EXIT_CALLBACK_PACKAGE, target.callbackPackage);
        }
        startGame(game, fingerprint, target, gen);
    }

    private boolean hasStorageAccess() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            return Environment.isExternalStorageManager();
        }
        return checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
            && (Build.VERSION.SDK_INT > Build.VERSION_CODES.Q
                || checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED);
    }

    private boolean shouldOpenAppSettingsForLegacyStorage() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R || !askedLegacyRuntimePermission) {
            return false;
        }
        return !shouldShowRequestPermissionRationale(Manifest.permission.READ_EXTERNAL_STORAGE)
            && !shouldShowRequestPermissionRationale(Manifest.permission.WRITE_EXTERNAL_STORAGE);
    }

    private void openSettingsSafely(Context ui, String gameName, Intent... candidates) {
        for (Intent candidate : candidates) {
            try {
                awaitingSettingsReturn = true;
                startActivity(candidate);
                return;
            } catch (Exception ignored) {
                awaitingSettingsReturn = false;
            }
        }
        showError(ui, gameName, new IllegalStateException(ui.getString(R.string.storage_permission)));
    }

    private void promptStoragePermission(Context ui, String gameName) {
        dismissActiveDialog();
        AlertDialog.Builder dialog = new AlertDialog.Builder(ui)
            .setMessage(R.string.storage_permission)
            .setCancelable(false)
            .setPositiveButton(R.string.open_settings, (d, w) -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    openSettingsSafely(
                        ui,
                        gameName,
                        new Intent(
                            Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                            Uri.parse("package:" + getPackageName())
                        ),
                        new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION),
                        new Intent(
                            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.parse("package:" + getPackageName())
                        )
                    );
                } else if (shouldOpenAppSettingsForLegacyStorage()) {
                    openSettingsSafely(
                        ui,
                        gameName,
                        new Intent(
                            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.parse("package:" + getPackageName())
                        ),
                        new Intent(Settings.ACTION_SETTINGS)
                    );
                } else {
                    askedLegacyRuntimePermission = true;
                    requestPermissions(
                        new String[] {
                            Manifest.permission.READ_EXTERNAL_STORAGE,
                            Manifest.permission.WRITE_EXTERNAL_STORAGE
                        },
                        REQUEST_STORAGE
                    );
                }
            })
            .setNegativeButton(android.R.string.cancel, (d, w) -> {
                sendPendingLaunchFailureAck();
                finish();
            });
        if (!gameName.isEmpty()) {
            dialog.setTitle(gameName);
        }
        activeDialog = dialog.show();
    }

    private void showError(Context ui, String gameName, Throwable error) {
        android.util.Log.e(TAG, "Launch request failed", error);
        sendPendingLaunchFailureAck();
        if (isFinishing() || isDestroyed()) return;
        dismissActiveDialog();
        String message = error instanceof QlieLaunchRequest.InvalidRequest
            ? ui.getString(QlieHostUi.message(((QlieLaunchRequest.InvalidRequest) error).reason))
            : error.getMessage();
        if (message == null || message.trim().isEmpty()) {
            message = error.getClass().getSimpleName();
        }
        if (gameName != null && !gameName.isEmpty()) {
            message = gameName + "\n\n" + message;
        }
        activeDialog = new AlertDialog.Builder(ui)
            .setTitle(R.string.launch_failed)
            .setMessage(message)
            .setPositiveButton(R.string.return_to_tyn, (d, w) -> finish())
            .setOnCancelListener(d -> finish())
            .show();
    }

    private File stateDirectoryFor(String canonicalPath) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256")
            .digest(canonicalPath.getBytes(StandardCharsets.UTF_8));
        StringBuilder key = new StringBuilder(24);
        for (int i = 0; i < 12; i++) {
            key.append(String.format(Locale.ROOT, "%02x", digest[i] & 0xff));
        }
        return new File(getFilesDir(), "games/" + key);
    }

    private void startGame(
        Intent game,
        String fingerprint,
        QlieRunningGame.ExitTarget target,
        int gen
    ) {
        File record = QlieExitAck.runningFile(this);
        int pid = gamePid();
        QlieRunningGame.Action action = QlieRunningGame.decide(pid > 0, read(record), fingerprint);
        android.util.Log.i(TAG, "launch action=" + action);
        if (action == QlieRunningGame.Action.RESUME) {
            // Do not write the resumed target into running-launch-meta before handoff: if the
            // existing :game instance is concurrently tearing down, only QliePlayerActivity may
            // accept and persist targets that it actually owns.
            startActivity(game.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            handedOffToPlayer = true;
            pendingLaunchTarget = null;
            finish();
            return;
        }
        QlieRunningGame.ExitRecord previous = QlieExitAck.readRecord(this);
        List<QlieRunningGame.ExitTarget> staleTargets = new ArrayList<>();
        if (previous != null) {
            for (QlieRunningGame.ExitTarget oldTarget : previous.targets) {
                if (oldTarget != null && !oldTarget.equals(target)) {
                    staleTargets.add(oldTarget);
                }
            }
        }
        game.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
        if (action == QlieRunningGame.Action.RESTART) {
            android.os.Process.killProcess(pid);
        }
        startWhenGone(game, fingerprint, target, staleTargets, pid, 100, gen);
    }

    private void startWhenGone(
        Intent game,
        String fingerprint,
        QlieRunningGame.ExitTarget target,
        List<QlieRunningGame.ExitTarget> staleTargets,
        int oldPid,
        int attempts,
        int gen
    ) {
        if (gen != launchGeneration || isFinishing() || isDestroyed()) return;
        int currentPid = gamePid();
        if (oldPid > 0 && attempts > 0 && (currentPid == oldPid || currentPid < 0)) {
            main.postDelayed(
                () -> startWhenGone(game, fingerprint, target, staleTargets, oldPid, attempts - 1, gen),
                30
            );
            return;
        }
        // Only emit stale exit ACKs when the process probe positively proved :game is absent (0).
        if (!staleTargets.isEmpty() && currentPid == 0) {
            QlieExitAck.send(this, staleTargets);
        }
        QlieExitAck.writeRunningFingerprintAtomically(this, fingerprint);
        QlieExitAck.writeRecordAtomically(
            this,
            new QlieRunningGame.ExitRecord(
                fingerprint,
                target == null ? Collections.emptyList() : Collections.singletonList(target)
            )
        );
        startActivity(game);
        handedOffToPlayer = true;
        pendingLaunchTarget = null;
        finish();
    }

    /**
     * Returns the {@code :game} PID if running, {@code 0} when the process table positively proves
     * {@code :game} is not running, or {@code -1} when process-table probing is unavailable.
     */
    private int gamePid() {
        ActivityManager am = (ActivityManager) getSystemService(ACTIVITY_SERVICE);
        List<ActivityManager.RunningAppProcessInfo> processes = am != null ? am.getRunningAppProcesses() : null;
        if (processes == null || processes.isEmpty()) {
            return -1;
        }
        int myPid = android.os.Process.myPid();
        boolean sawSelf = false;
        String target = getPackageName() + ":game";
        for (ActivityManager.RunningAppProcessInfo process : processes) {
            if (process.pid == myPid) sawSelf = true;
            if (target.equals(process.processName)) return process.pid;
        }
        return sawSelf ? 0 : -1;
    }

    private static String read(File file) {
        try {
            return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
        } catch (IOException error) {
            return null;
        }
    }
}
