// SPDX-License-Identifier: MPL-2.0
package com.tyranor.next.qlie;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.graphics.Rect;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.view.inputmethod.BaseInputConnection;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputConnectionWrapper;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.crysirror.player.Native;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Non-exported game runtime host running in {@code :game}. Receives validated directory and engine
 * options from {@link QlieLaunchActivity} and exits cleanly back to Tyranor Next when done.
 */
public final class QliePlayerActivity extends Activity implements SurfaceHolder.Callback {
    private static final String TAG = "TYN-QLIE";
    private static final AtomicInteger LIVE_INSTANCES = new AtomicInteger();

    private final Handler main = new Handler(Looper.getMainLooper());
    private Context ui;
    private TextView status;
    private AlertDialog errorDialog;
    private MobileControllers controllers;
    private TouchGamepad touchPad;
    private PlayControls playControls;
    private EditText inputField;
    private boolean inputCommitted;
    private boolean inputShown;
    private int batchEditDepth;
    private String gameDir;
    private String stateDir;
    private String gameTitle;
    private String fontPath;
    private String systemDataPath;
    private String launchFingerprint;
    private final LinkedHashSet<QlieRunningGame.ExitTarget> exitTargets = new LinkedHashSet<>();
    private boolean recreatingForNewIntent;
    private QlieSettings settings = QlieSettings.defaults();
    private long session;
    private SurfaceHolder activeSurface;
    private SurfaceView activeView;
    private final IdentityHashMap<SurfaceHolder, SurfaceBinding> surfaces = new IdentityHashMap<>();
    private boolean resumed;
    private boolean playing;
    private boolean errorDialogShown;
    private long down;
    private float px, py;
    private long lastBackTap;
    private long lastReportedUnderrun;

    private static final class SurfaceBinding {
        long session;
        long generation;
    }

    private final Runnable poll = new Runnable() {
        @Override
        public void run() {
            if (session != 0 && playing) {
                JSONObject r = command(object("op", "status"));
                String phase = r.optString("phase");
                if ("failed".equals(phase)) {
                    showFatalError(r.optString("message", ui.getString(R.string.engine_error)));
                } else if ("running".equals(phase)) {
                    setStatus("");
                } else if ("waiting_surface".equals(phase)) {
                    setStatus(r.optString("message", ui.getString(R.string.waiting_surface)));
                } else if ("paused".equals(phase)) {
                    setStatus(ui.getString(R.string.paused));
                } else if ("stopped".equals(phase)) {
                    exitToHost();
                    return;
                }
                long underrun = r.optLong("output_underrun", -1);
                if (underrun >= 0 && underrun != lastReportedUnderrun) {
                    android.util.Log.i(
                        "CrySirrorPerf",
                        "output_underrun=" + underrun
                            + " (+" + (underrun - lastReportedUnderrun) + ")"
                            + " queued=" + r.optLong("output_queued", -1)
                            + " frames=" + r.optLong("frames", -1)
                    );
                    lastReportedUnderrun = underrun;
                }
                syncSoftKeyboard();
            }
            if (playing && !isFinishing() && !isDestroyed()) {
                main.postDelayed(this, 250);
            }
        }
    };

    private final Runnable syncKeyboard = this::syncSoftKeyboard;

    Context hostUi() {
        return ui != null ? ui : this;
    }

    static JSONObject object(Object... pairs) {
        JSONObject result = new JSONObject();
        try {
            for (int i = 0; i < pairs.length; i += 2) result.put((String) pairs[i], pairs[i + 1]);
        } catch (JSONException e) {
            throw new IllegalArgumentException(e);
        }
        return result;
    }

    static JSONObject parse(String value) {
        try {
            return new JSONObject(value);
        } catch (JSONException e) {
            return object("error", e.toString());
        }
    }

    Button button(LinearLayout root, String title, Runnable run) {
        Button b = new Button(this);
        b.setText(title);
        b.setOnClickListener(v -> run.run());
        root.addView(b);
        return b;
    }

    private void setStatus(String text) {
        if (status == null) return;
        status.setText(text == null ? "" : text);
        status.setVisibility(text == null || text.isEmpty() ? View.GONE : View.VISIBLE);
    }

    JSONObject mobileCommand(JSONObject request) {
        return parse(Native.command(session, request.toString()));
    }

    void inputError(String error) {
        if (status != null) setStatus(error);
    }

    boolean isPlaying() {
        return playing;
    }

    boolean isTextEditing() {
        return inputShown;
    }

    void prepareInputSettings() {
        if (touchPad != null) touchPad.cancelTouches();
        down = 0;
        hideSoftKeyboard();
    }

    void finishInputSettings() {
        down = 0;
        if (touchPad != null) touchPad.mouse.sync();
        syncSoftKeyboard();
    }

    JSONObject command(JSONObject request) {
        if (controllers != null && "input".equals(request.optString("op"))) {
            return controllers.request(
                "pointer",
                "x", request.optDouble("x", px),
                "y", request.optDouble("y", py),
                "down", request.optLong("down")
            );
        }
        if (controllers != null && controllers.visible()
            && ("text".equals(request.optString("op")) || "backspace".equals(request.optString("op")))) {
            return new JSONObject();
        }
        return session == 0 ? new JSONObject() : parse(Native.command(session, request.toString()));
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        LIVE_INSTANCES.incrementAndGet();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            WindowManager.LayoutParams attributes = getWindow().getAttributes();
            attributes.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            getWindow().setAttributes(attributes);
        }
        Intent intent = getIntent();
        ui = QlieHostUi.localized(this, intent != null ? intent.getStringExtra(QlieContract.INTERNAL_HOST_LOCALE) : "");
        gameDir = intent != null ? intent.getStringExtra(QlieContract.INTERNAL_GAME_DIR) : null;
        stateDir = intent != null ? intent.getStringExtra(QlieContract.INTERNAL_STATE_DIR) : null;
        fontPath = intent != null ? intent.getStringExtra(QlieContract.INTERNAL_FONT_PATH) : "";
        if (fontPath == null) fontPath = "";
        systemDataPath = intent != null ? intent.getStringExtra(QlieContract.INTERNAL_SYSTEM_DATA_PATH) : "";
        if (systemDataPath == null) systemDataPath = "";
        launchFingerprint = intent != null ? intent.getStringExtra(QlieContract.INTERNAL_FINGERPRINT) : null;
        QlieRunningGame.ExitTarget initialTarget = extractExitTarget(intent);
        if (initialTarget != null) {
            exitTargets.add(initialTarget);
        }
        if (launchFingerprint != null && !launchFingerprint.isEmpty()) {
            // Re-establish running metadata for this live :game instance (including after recreate()).
            QlieExitAck.writeRunningFingerprintAtomically(this, launchFingerprint);
            QlieExitAck.writeRecordAtomically(
                this,
                new QlieRunningGame.ExitRecord(launchFingerprint, exitTargets)
            );
        }
        String rawSettings = intent != null ? intent.getStringExtra(QlieContract.INTERNAL_SETTINGS_JSON) : "{}";
        settings = QlieSettings.parse(rawSettings, msg -> android.util.Log.w(TAG, msg));
        String titleExtra = intent != null ? intent.getStringExtra(QlieContract.INTERNAL_GAME_NAME) : "";
        gameTitle = (titleExtra != null && !titleExtra.trim().isEmpty())
            ? titleExtra.trim()
            : (gameDir != null ? new File(gameDir).getName() : "QLIE");

        if (gameDir == null || gameDir.trim().isEmpty() || stateDir == null || stateDir.trim().isEmpty()) {
            showFatalError(ui.getString(R.string.missing_directory));
            return;
        }

        controllers = new MobileControllers(this);
        JSONObject init = parse(Native.initialize(getApplicationContext()));
        if (init.has("error")) {
            showFatalError(init.optString("error"));
            return;
        }
        showPlayer();
        main.post(poll);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (isFinishing() || isDestroyed()) return;
        String nextFp = intent != null ? intent.getStringExtra(QlieContract.INTERNAL_FINGERPRINT) : null;
        boolean changed = nextFp != null && !nextFp.equals(launchFingerprint);
        if (errorDialogShown || changed) {
            recreatingForNewIntent = true;
            setIntent(intent);
            recreate();
        } else {
            QlieRunningGame.ExitTarget resumedTarget = extractExitTarget(intent);
            if (resumedTarget != null && exitTargets.add(resumedTarget)
                && launchFingerprint != null && !launchFingerprint.isEmpty()) {
                QlieExitAck.writeRecordAtomically(
                    this,
                    new QlieRunningGame.ExitRecord(launchFingerprint, exitTargets)
                );
            }
        }
    }

    private static QlieRunningGame.ExitTarget extractExitTarget(Intent intent) {
        if (intent == null) return null;
        return QlieRunningGame.ExitTarget.of(
            intent.getStringExtra(QlieContract.INTERNAL_EXIT_CALLBACK_PACKAGE),
            intent.getStringExtra(QlieContract.INTERNAL_GAME_ID),
            intent.getStringExtra(QlieContract.INTERNAL_EXIT_TOKEN)
        );
    }

    private void showPlayer() {
        playing = true;
        surfaces.clear();
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        applySystemBars();

        FrameLayout stage = new FrameLayout(this);
        stage.setBackgroundColor(0xff000000);

        status = new TextView(this);
        status.setTextColor(0xffffffff);
        status.setShadowLayer(5, 0, 1, 0xff000000);
        status.setGravity(Gravity.CENTER);
        setStatus(ui.getString(R.string.loading));

        SurfaceView view = new SurfaceView(this);
        activeView = view;
        stage.addView(view);
        activeSurface = view.getHolder();
        activeSurface.addCallback(this);

        inputField = new InputBridge(this);
        inputField.setSingleLine(true);
        inputField.setBackground(null);
        inputField.setTextColor(0x00000000);
        inputField.setTextSize(1f);
        inputField.setCursorVisible(false);
        inputField.setImeOptions(
            EditorInfo.IME_ACTION_DONE
                | EditorInfo.IME_FLAG_NO_EXTRACT_UI
                | EditorInfo.IME_FLAG_NO_FULLSCREEN
        );
        inputField.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        inputField.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}

            @Override
            public void afterTextChanged(Editable s) {
                if (inputCommitted || batchEditDepth > 0) return;
                EditText editor = inputField;
                editor.post(() -> {
                    if (inputField == editor) flushCommittedInput();
                });
            }
        });
        inputField.setOnEditorActionListener((v, action, event) -> {
            if (action == EditorInfo.IME_ACTION_DONE
                || action == EditorInfo.IME_ACTION_GO
                || action == EditorInfo.IME_ACTION_SEND
                || action == EditorInfo.IME_ACTION_NEXT
                || (event != null && event.getKeyCode() == KeyEvent.KEYCODE_ENTER)) {
                if (event != null && event.getAction() != KeyEvent.ACTION_DOWN) return true;
                flushAllInput();
                command(object("op", "input", "x", px, "y", py, "down", 1L << 0));
                command(object("op", "input", "x", px, "y", py, "down", 0));
                return true;
            }
            return false;
        });
        stage.addView(inputField, new FrameLayout.LayoutParams(1, 1));

        TouchGamepad pad = new TouchGamepad(this, controllers, (x, y, pressed) -> {
            if (!playing || view.getHolder() != activeSurface) return;
            Rect frame = view.getHolder().getSurfaceFrame();
            if (view.getWidth() <= 0 || view.getHeight() <= 0 || frame.isEmpty()) return;
            px = x * frame.width() / view.getWidth();
            py = y * frame.height() / view.getHeight();
            if (!Float.isFinite(px) || !Float.isFinite(py)) return;
            if (pressed && down == 0 && inputShown) flushAllInput();
            down = pressed ? 1L << 16 : 0;
            command(object("op", "input", "x", px, "y", py, "down", down));
            if (!pressed && inputShown) {
                main.removeCallbacks(syncKeyboard);
                main.postDelayed(syncKeyboard, 40);
            }
        });
        touchPad = pad;
        stage.addView(pad);
        view.setOnTouchListener((v, event) -> playing && view.getHolder() == activeSurface && pad.route(event));
        stage.addView(status, new FrameLayout.LayoutParams(-1, -2, Gravity.TOP));

        String modeKey = "touch.mouse:" + gameDir;
        if (settings.floatingControls) {
            pad.setMouse(getPreferences(0).getBoolean(modeKey, false));
            pad.setShown(getPreferences(0).getBoolean("touch.gamepad", false));
            playControls = new PlayControls(this, gameTitle, pad, new PlayControls.Actions() {
                @Override
                public void mouse(boolean value) {
                    pad.setMouse(value);
                    getPreferences(0).edit().putBoolean(modeKey, value).apply();
                }

                @Override
                public void gamepad(boolean value) {
                    boolean shown = pad.setShown(value);
                    getPreferences(0).edit().putBoolean("touch.gamepad", shown).apply();
                }

                @Override
                public void menu() {
                    command(object("op", "input", "x", px, "y", py, "down", 1L << 17));
                    command(object("op", "input", "x", px, "y", py, "down", 0));
                }

                @Override
                public void inputSettings() {
                    controllers.show();
                }

                @Override
                public void exitToHost() {
                    QliePlayerActivity.this.exitToHost();
                }
            });
            playControls.install(stage);
        } else {
            pad.setMouse(false);
            pad.setShown(false);
            controllers.request("trackpad", "phase", "disable");
            controllers.request("touch_disconnect");
            playControls = null;
        }
        setContentView(stage);
    }

    private void showFatalError(String message) {
        if (errorDialogShown || isFinishing() || isDestroyed()) return;
        errorDialogShown = true;
        stop();
        clearOwnRunningLaunch();
        sendExitAcks();
        setStatus(message);
        errorDialog = new AlertDialog.Builder(ui)
            .setTitle(R.string.engine_error)
            .setMessage(message)
            .setCancelable(false)
            .setPositiveButton(R.string.return_to_tyn, (d, w) -> exitToHost())
            .show();
    }

    private void clearOwnRunningLaunch() {
        QlieExitAck.clearMetaIfMatches(this, launchFingerprint);
        QlieExitAck.clearRunningIfMatches(this, launchFingerprint);
    }

    private void sendExitAcks() {
        if (exitTargets.isEmpty()) return;
        ArrayList<QlieRunningGame.ExitTarget> batch = new ArrayList<>(exitTargets);
        exitTargets.clear();
        QlieExitAck.send(this, batch);
    }

    private void exitToHost() {
        stop();
        clearOwnRunningLaunch();
        sendExitAcks();
        finish();
    }

    private void applySystemBars() {
        View decor = getWindow().getDecorView();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            getWindow().setDecorFitsSystemWindows(false);
            WindowInsetsController controller = getWindow().getInsetsController();
            if (controller != null) {
                controller.hide(WindowInsets.Type.systemBars());
                controller.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            }
        } else {
            int flags = View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY;
            decor.setSystemUiVisibility(flags);
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (!hasFocus && touchPad != null) touchPad.cancelTouches();
        if (hasFocus) {
            applySystemBars();
            if (playing) main.post(syncKeyboard);
        }
    }

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        if (holder == activeSurface) surfaces.put(holder, new SurfaceBinding());
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        if (!playing || holder != activeSurface || width <= 0 || height <= 0) return;
        SurfaceBinding binding = surfaces.get(holder);
        if (binding == null) {
            binding = new SurfaceBinding();
            surfaces.put(holder, binding);
        }
        if (session == 0) {
            JSONObject startReq = buildStartRequest();
            JSONObject r = parse(Native.start(startReq.toString(), holder.getSurface(), width, height));
            session = r.optLong("session", 0);
            binding.session = session;
            binding.generation = r.optLong("surface_generation", 0);
            if (r.has("error")) {
                showFatalError(r.optString("error"));
                return;
            }
            command(object("op", "pause", "paused", !resumed));
        } else if (binding.generation == 0) {
            JSONObject r = parse(Native.attach(session, holder.getSurface(), width, height));
            binding.session = session;
            binding.generation = r.optLong("surface_generation", 0);
            if (r.has("error")) showFatalError(r.optString("error"));
        } else {
            command(object("op", "resize", "width", width, "height", height));
        }
        if (touchPad != null) touchPad.mouse.surface(width, height);
    }

    private JSONObject buildStartRequest() {
        JSONObject startReq = object("game", gameDir, "state_dir", stateDir);
        try {
            if (settings.externalSaveRedirect) {
                File extSave = externalSaveDirFor(gameDir);
                if (extSave != null) {
                    int migrated = migrateInternalSavesOnce(gameDir, extSave);
                    startReq.put("save_dir", extSave.getAbsolutePath());
                    android.util.Log.i(TAG, "External SaveData enabled: " + extSave.getAbsolutePath() + " (migrated=" + migrated + ")");
                } else {
                    android.util.Log.w(TAG, "External SaveData unavailable/not writable for " + gameDir + "; falling back to private state dir");
                }
            }
            if (!settings.audio) {
                startReq.put("muted", true);
            }
            if (settings.unlockGalleryLogs) {
                startReq.put("unlock_gallery_logs", true);
                if (systemDataPath != null && !systemDataPath.isEmpty() && new File(systemDataPath).isFile()) {
                    startReq.put("pc_system_data", systemDataPath);
                }
            }
            if (fontPath != null && !fontPath.isEmpty() && new File(fontPath).isFile()) {
                startReq.put("font", fontPath);
            }
        } catch (JSONException ignored) {}
        return startReq;
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        SurfaceBinding binding = surfaces.remove(holder);
        if (holder == activeSurface) {
            if (touchPad != null) touchPad.cancelTouches();
            down = 0;
        }
        if (binding != null && binding.session != 0 && binding.session == session && binding.generation != 0) {
            JSONObject r = parse(Native.detach(binding.session, binding.generation));
            if (r.has("error") && holder == activeSurface) setStatus(r.optString("error"));
        }
    }

    private void stop() {
        playing = false;
        main.removeCallbacks(poll);
        main.removeCallbacks(syncKeyboard);
        if (playControls != null) {
            playControls.dismiss();
            playControls = null;
        }
        if (touchPad != null) {
            touchPad.setMouse(false);
            touchPad.setShown(false);
            touchPad = null;
        }
        if (controllers != null) controllers.request("reset");
        long old = session;
        session = 0;
        activeSurface = null;
        activeView = null;
        down = 0;
        lastReportedUnderrun = 0;
        hideSoftKeyboard();
        inputField = null;
        inputShown = false;
        inputCommitted = false;
        batchEditDepth = 0;
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        surfaces.clear();
        if (old != 0) Native.destroy(old);
    }

    @Override
    protected void onPause() {
        if (touchPad != null) touchPad.cancelTouches();
        resumed = false;
        down = 0;
        if (controllers != null) controllers.pause();
        command(object("op", "pause", "paused", true));
        super.onPause();
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        command(object("op", "pause", "paused", false));
        applySystemBars();
        if (controllers != null) controllers.resume();
        if (touchPad != null) touchPad.mouse.sync();
    }

    @Override
    protected void onDestroy() {
        if (errorDialog != null) {
            if (errorDialog.isShowing()) errorDialog.dismiss();
            errorDialog = null;
        }
        if (playControls != null) playControls.dismiss();
        if (controllers != null) controllers.destroy();
        main.removeCallbacks(poll);
        main.removeCallbacks(syncKeyboard);
        for (SurfaceBinding binding : new ArrayList<>(surfaces.values())) {
            if (binding.session == session && binding.generation != 0) {
                Native.detach(binding.session, binding.generation);
            }
        }
        surfaces.clear();
        activeSurface = null;
        activeView = null;
        stop();
        if (isFinishing() || recreatingForNewIntent) {
            if (isFinishing()) {
                clearOwnRunningLaunch();
            }
            sendExitAcks();
        }
        int remaining = LIVE_INSTANCES.decrementAndGet();
        super.onDestroy();
        if (isFinishing() && remaining <= 0) {
            android.os.Process.killProcess(android.os.Process.myPid());
        }
    }

    @Override
    public void onBackPressed() {
        if (!playing) {
            super.onBackPressed();
            return;
        }
        long now = SystemClock.uptimeMillis();
        if (lastBackTap != 0 && now - lastBackTap < 650) {
            lastBackTap = 0;
            exitToHost();
            return;
        }
        lastBackTap = now;
        command(object("op", "input", "x", px, "y", py, "down", 1L << 17));
        command(object("op", "input", "x", px, "y", py, "down", 0));
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        return (controllers != null && controllers.key(event)) || super.dispatchKeyEvent(event);
    }

    @Override
    public boolean dispatchGenericMotionEvent(MotionEvent event) {
        return (controllers != null && controllers.motion(event)) || super.dispatchGenericMotionEvent(event);
    }

    private void showSoftKeyboard() {
        if (inputField == null || !playing || !resumed) return;
        inputField.setFocusable(true);
        inputField.setFocusableInTouchMode(true);
        inputField.requestFocus();
        inputField.post(() -> {
            if (inputField == null || !playing || !resumed || !inputShown) return;
            if (!inputField.hasFocus()) inputField.requestFocus();
            InputMethodManager ime = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
            boolean shown = false;
            if (ime != null) {
                shown = ime.showSoftInput(inputField, 0);
                if (!shown) {
                    ime.restartInput(inputField);
                    shown = ime.showSoftInput(inputField, 0);
                }
            }
            if (!shown && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                WindowInsetsController controller = inputField.getWindowInsetsController();
                if (controller != null) controller.show(WindowInsets.Type.ime());
            }
        });
    }

    private void clearInputBuffer() {
        batchEditDepth = 0;
        if (inputField == null) return;
        inputCommitted = true;
        try {
            Editable s = inputField.getText();
            if (s != null) {
                BaseInputConnection.removeComposingSpans(s);
                s.clear();
            }
        } finally {
            inputCommitted = false;
        }
    }

    private void flushCommittedInput() {
        if (inputField == null || inputCommitted || batchEditDepth > 0) return;
        Editable s = inputField.getText();
        if (s == null || s.length() == 0) return;
        int composingStart = BaseInputConnection.getComposingSpanStart(s);
        int composingEnd = BaseInputConnection.getComposingSpanEnd(s);
        if (composingStart > composingEnd) {
            int tmp = composingStart;
            composingStart = composingEnd;
            composingEnd = tmp;
        }
        int commitEnd = (composingStart >= 0 && composingEnd > composingStart) ? composingStart : s.length();
        if (commitEnd <= 0) return;
        String text = s.subSequence(0, commitEnd).toString();
        inputCommitted = true;
        try {
            s.delete(0, commitEnd);
        } finally {
            inputCommitted = false;
        }
        if (!text.isEmpty()) command(object("op", "text", "text", text));
    }

    private void flushAllInput() {
        if (inputField == null) return;
        Editable s = inputField.getText();
        if (s == null || s.length() == 0) return;
        batchEditDepth = 0;
        BaseInputConnection.removeComposingSpans(s);
        flushCommittedInput();
    }

    private void sendBackspace(int count) {
        if (count <= 0 || session == 0) return;
        command(object("op", "backspace", "count", count));
    }

    private void hideSoftKeyboard() {
        if (inputField == null) return;
        InputMethodManager ime = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
        if (ime != null) ime.hideSoftInputFromWindow(inputField.getWindowToken(), 0);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            WindowInsetsController controller = inputField.getWindowInsetsController();
            if (controller != null) controller.hide(WindowInsets.Type.ime());
        }
        clearInputBuffer();
        inputField.clearFocus();
    }

    private void syncSoftKeyboard() {
        if (inputField == null || session == 0 || !resumed || !hasWindowFocus()
            || (controllers != null && controllers.visible())) {
            return;
        }
        JSONObject r = command(object("op", "text_input_state"));
        boolean wanted = r.optBoolean("wanted", false) || r.optLong("wanted", 0) > 0;
        boolean focused = r.optBoolean("focused", false);
        if (focused && (wanted || !inputShown)) {
            inputShown = true;
            showSoftKeyboard();
        } else if (!focused && inputShown) {
            inputShown = false;
            hideSoftKeyboard();
        }
    }

    private final class InputBridge extends EditText {
        InputBridge(Context context) {
            super(context);
        }

        @Override
        public InputConnection onCreateInputConnection(EditorInfo outAttrs) {
            batchEditDepth = 0;
            InputConnection base = super.onCreateInputConnection(outAttrs);
            if (base == null) return null;
            return new InputConnectionWrapper(base, true) {
                @Override
                public boolean beginBatchEdit() {
                    batchEditDepth++;
                    return super.beginBatchEdit();
                }

                @Override
                public boolean endBatchEdit() {
                    boolean result = super.endBatchEdit();
                    if (batchEditDepth > 0) batchEditDepth--;
                    if (batchEditDepth == 0) flushCommittedInput();
                    return result;
                }

                @Override
                public boolean commitText(CharSequence text, int newCursorPosition) {
                    boolean result = super.commitText(text, newCursorPosition);
                    if (batchEditDepth == 0) flushCommittedInput();
                    return result;
                }

                @Override
                public boolean finishComposingText() {
                    boolean result = super.finishComposingText();
                    if (batchEditDepth == 0) flushCommittedInput();
                    return result;
                }

                @Override
                public boolean deleteSurroundingText(int beforeLength, int afterLength) {
                    Editable s = getText();
                    int selStart = Math.max(0, getSelectionStart());
                    int selEnd = Math.max(0, getSelectionEnd());
                    int available = (s == null || s.length() == 0) ? 0 : Math.min(selStart, selEnd);
                    int extra = (selStart == selEnd && beforeLength > available) ? (beforeLength - available) : 0;
                    boolean result = super.deleteSurroundingText(beforeLength, afterLength);
                    if (extra > 0) sendBackspace(extra);
                    return result;
                }

                @Override
                public boolean deleteSurroundingTextInCodePoints(int beforeLength, int afterLength) {
                    Editable s = getText();
                    int selStart = Math.max(0, getSelectionStart());
                    int selEnd = Math.max(0, getSelectionEnd());
                    int end = Math.min(selStart, selEnd);
                    int available = (s == null || end <= 0) ? 0 : Character.codePointCount(s, 0, Math.min(end, s.length()));
                    int extra = (selStart == selEnd && beforeLength > available) ? (beforeLength - available) : 0;
                    boolean result = super.deleteSurroundingTextInCodePoints(beforeLength, afterLength);
                    if (extra > 0) sendBackspace(extra);
                    return result;
                }

                @Override
                public boolean sendKeyEvent(KeyEvent event) {
                    if (event != null && event.getKeyCode() == KeyEvent.KEYCODE_DEL) {
                        Editable s = getText();
                        if (s == null || s.length() == 0) {
                            if (event.getAction() == KeyEvent.ACTION_DOWN) sendBackspace(1);
                            return true;
                        }
                    }
                    return super.sendKeyEvent(event);
                }
            };
        }

        @Override
        public boolean onKeyDown(int keyCode, KeyEvent event) {
            if (keyCode == KeyEvent.KEYCODE_DEL) {
                Editable s = getText();
                if (s == null || s.length() == 0) {
                    sendBackspace(1);
                    return true;
                }
            }
            return super.onKeyDown(keyCode, event);
        }

        @Override
        public boolean onKeyUp(int keyCode, KeyEvent event) {
            if (keyCode == KeyEvent.KEYCODE_DEL) {
                Editable s = getText();
                if (s == null || s.length() == 0) return true;
            }
            return super.onKeyUp(keyCode, event);
        }
    }

    private File findChildCaseInsensitive(File dir, String targetName) {
        File[] children = dir.listFiles();
        if (children == null || children.length == 0) return null;
        Arrays.sort(children, Comparator.comparing(File::getName));
        File fallback = null;
        for (File child : children) {
            String name = child.getName();
            if (name.equals(targetName)) return child;
            if (fallback == null && name.equalsIgnoreCase(targetName)) {
                fallback = child;
            }
        }
        return fallback;
    }

    private boolean probeWritableDir(File dir) {
        if (!dir.isDirectory() && !dir.mkdirs()) return false;
        File probe = new File(dir, ".tyn-qlie-write-probe-" + UUID.randomUUID());
        try (FileOutputStream out = new FileOutputStream(probe)) {
            out.write(0);
            out.flush();
            return true;
        } catch (Exception e) {
            return false;
        } finally {
            if (probe.exists()) probe.delete();
        }
    }

    private File externalSaveDirFor(String path) {
        if (path == null) return null;
        File dir = new File(path);
        if (!dir.isDirectory()) return null;
        File existing = findChildCaseInsensitive(dir, "SaveData");
        File candidate = (existing != null) ? existing : new File(dir, "SaveData");
        if (existing != null && !existing.isDirectory()) return null;
        return probeWritableDir(candidate) ? candidate : null;
    }

    private boolean existsCaseInsensitive(File target) {
        if (target.exists()) return true;
        File parent = target.getParentFile();
        if (parent == null || !parent.isDirectory()) return false;
        return findChildCaseInsensitive(parent, target.getName()) != null;
    }

    private boolean copyFileAtomic(File src, File dst) {
        File parent = dst.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) return false;
        File tmp = new File(parent, "." + dst.getName() + ".tmp-" + UUID.randomUUID());
        try (InputStream in = new FileInputStream(src);
             FileOutputStream out = new FileOutputStream(tmp)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
            out.flush();
            out.close();
            if (dst.exists()) return true;
            return tmp.renameTo(dst);
        } catch (Exception e) {
            return false;
        } finally {
            if (tmp.exists()) tmp.delete();
        }
    }

    private int migrateDirEntries(File srcDir, String relPrefix, File dstRoot, boolean skipLowerSystemData, boolean[] hadError) {
        int count = 0;
        File[] children = srcDir.listFiles();
        if (children == null) {
            hadError[0] = true;
            return 0;
        }
        for (File child : children) {
            String name = child.getName();
            if (name.startsWith(".")) continue;
            if (child.isDirectory()) {
                String nextPrefix = relPrefix.isEmpty() ? name : (relPrefix + "/" + name);
                count += migrateDirEntries(child, nextPrefix, dstRoot, false, hadError);
            } else if (child.isFile()) {
                if (skipLowerSystemData && name.equals("systemdata.dat")) continue;
                String rel = relPrefix.isEmpty() ? name : (relPrefix + "/" + name);
                File target = new File(dstRoot, rel);
                if (existsCaseInsensitive(target)) continue;
                if (copyFileAtomic(child, target)) count++;
                else hadError[0] = true;
            }
        }
        return count;
    }

    private int migrateInternalSavesOnce(String gamePath, File extSaveDir) {
        String key = "migrated_save_v1:" + gamePath;
        if (getPreferences(0).getBoolean(key, false)) return 0;
        File internalRoot = new File(stateDir);
        if (!internalRoot.isDirectory()) return 0;
        int copied = 0;
        boolean foundInternalSave = false;
        boolean[] hadError = new boolean[] {false};
        File[] engines = internalRoot.listFiles();
        if (engines == null) {
            hadError[0] = true;
        } else {
            for (File engDir : engines) {
                if (!engDir.isDirectory()) continue;
                File[] profiles = engDir.listFiles();
                if (profiles == null) {
                    hadError[0] = true;
                    continue;
                }
                for (File profDir : profiles) {
                    if (!profDir.isDirectory()) continue;
                    File saveDir = new File(profDir, "save");
                    if (!saveDir.isDirectory()) continue;
                    foundInternalSave = true;
                    boolean hasProperSystemData = new File(saveDir, "SystemData.dat").isFile();
                    copied += migrateDirEntries(saveDir, "", extSaveDir, hasProperSystemData, hadError);
                }
            }
        }
        if (foundInternalSave && !hadError[0]) {
            getPreferences(0).edit().putBoolean(key, true).apply();
        }
        return copied;
    }

    long keyMask(int key) {
        switch (key) {
            case 66: case 160: return 1L << 0;
            case 62: return 1L << 1;
            case 21: return 1L << 2;
            case 22: return 1L << 3;
            case 19: return 1L << 4;
            case 20: return 1L << 5;
            case 61: return 1L << 6;
            case 51: return 1L << 7;
            case 29: return 1L << 8;
            case 47: return 1L << 9;
            case 32: return 1L << 10;
            case 59: case 60: return 1L << 11;
            case 113: case 114: return 1L << 12;
            case 33: return 1L << 13;
            case 45: return 1L << 14;
            case 34: return 1L << 15;
            case 46: return 1L << 18;
            case 111: return 1L << 19;
            case 67: return 1L << 20;
            case 122: return 1L << 21;
            case 123: return 1L << 22;
            case 92: return 1L << 23;
            case 93: return 1L << 24;
            case 31: return 1L << 49;
            case 40: return 1L << 50;
            case 54: return 1L << 52;
            case 124: return 1L << 53;
            case 57: case 58: return 1L << 54;
            case 112: return 1L << 55;
            case 36: return 1L << 56;
            case 37: return 1L << 57;
            case 38: return 1L << 58;
            case 41: return 1L << 59;
            case 50: return 1L << 60;
            case 48: return 1L << 61;
            case 30: return 1L << 62;
            case 42: return 1L << 63;
            case 7: case 144: return 1L << 25;
            case 8: case 145: return 1L << 26;
            case 9: case 146: return 1L << 27;
            case 10: case 147: return 1L << 28;
            case 11: case 148: return 1L << 29;
            case 12: case 149: return 1L << 30;
            case 13: case 150: return 1L << 31;
            case 14: case 151: return 1L << 32;
            case 15: case 152: return 1L << 33;
            case 16: case 153: return 1L << 34;
            case 131: return 1L << 35;
            case 132: return 1L << 36;
            case 133: return 1L << 37;
            case 134: return 1L << 38;
            case 135: return 1L << 39;
            case 136: return 1L << 40;
            case 137: return 1L << 41;
            case 138: return 1L << 42;
            case 139: return 1L << 43;
            case 140: return 1L << 44;
            case 141: return 1L << 45;
            case 142: return 1L << 46;
            default: return 0;
        }
    }
}
