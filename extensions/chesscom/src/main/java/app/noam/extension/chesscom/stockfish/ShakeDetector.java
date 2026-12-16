package app.noam.extension.chesscom.stockfish;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.content.SharedPreferences;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.Handler;
import android.os.Looper;
import android.os.Vibrator;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;

import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import java.util.List;

import app.noam.extension.chesscom.Features;
import app.noam.extension.chesscom.Utils;
import app.noam.extension.chesscom.arrows.Arrows;
import app.noam.extension.chesscom.board.BoardViews;

/**
 * Detects shake gestures and triggers Stockfish analysis of the current board position.
 * Works on live games (vs bots and people), puzzles, analysis boards, and finished games.
 */
public final class ShakeDetector implements SensorEventListener, Application.ActivityLifecycleCallbacks {
    private static final float DEFAULT_SHAKE_THRESHOLD = 20.0f; // m/s^2
    private static final long SHAKE_COOLDOWN_MS = 2000;

    private static ShakeDetector instance;

    private final SensorManager sensorManager;
    private final Sensor accelerometer;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Engine engine = new Engine();
    private final Runnable idle = () -> WORKER.execute(engine::quit);
    private Runnable timeoutToast = null;

    private volatile long lastShakeTime = 0;
    private WeakReference<Activity> activityRef = new WeakReference<>(null);

    private static final java.util.concurrent.ExecutorService WORKER = java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "MorpheShakeAnalysis");
        t.setDaemon(true);
        t.setPriority(Thread.MIN_PRIORITY);
        return t;
    });

    private ShakeDetector(Context context) {
        sensorManager = (SensorManager) context.getSystemService(Context.SENSOR_SERVICE);
        accelerometer = sensorManager != null ? sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) : null;
    }

    public static void init(Application app) {
        if (instance != null) return;
        instance = new ShakeDetector(app);
        app.registerActivityLifecycleCallbacks(instance);
    }

    public void start(Activity activity) {
        if (accelerometer == null || sensorManager == null) return;
        activityRef = new WeakReference<>(activity);
        sensorManager.registerListener(this, accelerometer, SensorManager.SENSOR_DELAY_UI);
    }

    public void stop() {
        if (sensorManager != null) {
            sensorManager.unregisterListener(this);
        }
        mainHandler.removeCallbacks(idle);
        WORKER.execute(engine::quit);
    }

    @Override
    public void onSensorChanged(SensorEvent event) {
        if (event.sensor.getType() != Sensor.TYPE_ACCELEROMETER) return;
        if (!Features.shakeToAnalyzePatched() || !Features.isEnabled(Features.SHAKE_TO_ANALYZE)) return;
        if (!Features.stockfishPatched() || !Features.isEnabled(Features.STOCKFISH)) return;

        long now = System.currentTimeMillis();
        if (now - lastShakeTime < SHAKE_COOLDOWN_MS) return;

        float x = event.values[0];
        float y = event.values[1];
        float z = event.values[2];
        float gForce = (float) Math.sqrt(x * x + y * y + z * z);
        float threshold = getShakeThreshold();

        if (gForce > threshold) {
            lastShakeTime = now;
            if (Features.isEnabled(Features.SHAKE_HAPTIC)) {
                try {
                    Vibrator v = (Vibrator) activityRef.get().getSystemService(Context.VIBRATOR_SERVICE);
                    if (v != null && v.hasVibrator()) v.vibrate(50);
                } catch (Throwable ignored) {}
            }
            analyzeCurrentPosition();
        }
    }

    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) {}

    private void analyzeCurrentPosition() {
        Activity activity = activityRef.get();
        if (activity == null || activity.isFinishing()) return;

        StringBuilder debugInfo = new StringBuilder();
        debugInfo.append("=== Shake Analysis Debug ===\n");
        debugInfo.append("Activity: ").append(activity.getClass().getName()).append("\n");

        View decor = activity.getWindow().getDecorView();
        View boardView = findBoardView(decor);
        if (boardView == null) {
            debugInfo.append("ERROR: No board view found\n");
            copyAndShowError(debugInfo, "No board found");
            return;
        }
        debugInfo.append("Board view: ").append(boardView.getClass().getName()).append("\n");

        Object board = getBoardFromView(boardView, debugInfo);
        if (board == null) {
            copyAndShowError(debugInfo, "Could not access board");
            return;
        }
        debugInfo.append("Board: ").append(board.getClass().getName()).append("\n");

        Object position = BoardViews.position(board);
        if (position == null) {
            debugInfo.append("ERROR: Board position is null\n");
            copyAndShowError(debugInfo, "No position available");
            return;
        }
        debugInfo.append("Position: ").append(position.getClass().getName()).append("\n");

        String fen = Analysis.fen(position);
        if (fen == null) {
            debugInfo.append("ERROR: Could not read FEN from position\n");
            copyAndShowError(debugInfo, "Could not read position");
            return;
        }
        debugInfo.append("FEN: ").append(fen).append("\n");

        // Clear old arrows immediately
        mainHandler.post(Arrows::clearAllEngine);

        Utils.toast("Analyzing...");

        // Track FEN for race condition guard (position may change while analysing)
        Analysis.setShakeWanted(fen);

        // Timeout fallback - store runnable so we can cancel it
        final long timeoutMs = 15000;
        timeoutToast = () -> {
            Utils.toast("Analysis timed out");
            Analysis.shakeWanted = null;
        };
        mainHandler.postDelayed(timeoutToast, timeoutMs);

        WORKER.execute(() -> {
            try {
                if (!engine.ready()) {
                    Context context = Utils.context();
                    if (context == null || !engine.start(context)) {
                        mainHandler.post(() -> {
                            Utils.toast("Stockfish could not start");
                            Analysis.shakeWanted = null;
                        });
                        return;
                    }
                }

                Engine.Result result = engine.analyse(fen, Analysis.depth(), Analysis.lines(), null);
                mainHandler.post(() -> {
                    // Cancel timeout toast
                    if (timeoutToast != null) mainHandler.removeCallbacks(timeoutToast);
                    if (result.valid() && !result.moves.isEmpty()) {
                        int[][] moves = Analysis.squares(result.moves);
                        Analysis.publishShake(fen, result, decor);
                    } else if (result.over) {
                        Utils.toast("Game over");
                        Analysis.shakeWanted = null;
                    } else {
                        Utils.toast("No moves found");
                        Analysis.shakeWanted = null;
                    }
                });
            } catch (Throwable t) {
                // Cancel timeout toast on error too
                mainHandler.post(() -> {
                    if (timeoutToast != null) mainHandler.removeCallbacks(timeoutToast);
                    Utils.toast("Analysis failed: " + t.getMessage());
                    Analysis.shakeWanted = null;
                });
                Utils.logError("Shake analysis failed", t);
            }
        });
    }

    private Object getBoardFromView(View boardView, StringBuilder debugInfo) {
        String className = boardView.getClass().getName();

        if (BoardViews.V2_BOARD.equals(className)) {
            debugInfo.append("Using V2 board directly\n");
            return boardView;
        }

        if (BoardViews.CHESS_BOARD_VIEW.equals(className) && boardView instanceof ViewGroup) {
            ViewGroup chessBoardView = (ViewGroup) boardView;
            debugInfo.append("Old ChessBoardView found, searching for PieceView child...\n");

            for (int i = 0; i < chessBoardView.getChildCount(); i++) {
                View child = chessBoardView.getChildAt(i);
                debugInfo.append("  Child ").append(i).append(": ").append(child.getClass().getName()).append("\n");

                try {
                    for (Method method : child.getClass().getMethods()) {
                        if ("getParent".equals(method.getName())
                                && method.getParameterTypes().length == 0
                                && method.getReturnType() != ViewParent.class) {
                            debugInfo.append("    Found PieceView with custom getParent()\n");
                            Object board = method.invoke(child);
                            if (board != null) {
                                debugInfo.append("    Board retrieved: ").append(board.getClass().getName()).append("\n");
                                return board;
                            }
                        }
                    }
                } catch (Throwable t) {
                    debugInfo.append("    Error checking child: ").append(t.getMessage()).append("\n");
                }
            }

            debugInfo.append("  Trying BoardViews.host on ChessBoardView directly...\n");
            Object board = BoardViews.host(chessBoardView);
            if (board != null) {
                debugInfo.append("    Success via BoardViews.host\n");
                return board;
            }
        }

        debugInfo.append("ERROR: Could not find board from view: ").append(className).append("\n");
        return null;
    }

    private void copyAndShowError(StringBuilder debugInfo, String errorMsg) {
        debugInfo.append("\n=== End Debug ===");
        String fullInfo = debugInfo.toString();
        Utils.logError("Shake analysis: " + errorMsg, new Exception(fullInfo));
        Utils.toast(errorMsg);
    }

    private static float getShakeThreshold() {
        SharedPreferences prefs = Features.preferences();
        if (prefs == null) return DEFAULT_SHAKE_THRESHOLD;
        int stored = prefs.getInt(Features.SHAKE_THRESHOLD, -1);
        if (stored < 0) return DEFAULT_SHAKE_THRESHOLD;
        return stored / 100f;
    }

    private View findBoardView(View root) {
        if (root == null) return null;
        String className = root.getClass().getName();
        if (BoardViews.CHESS_BOARD_VIEW.equals(className) || BoardViews.V2_BOARD.equals(className)) {
            return root;
        }
        if (root instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) root;
            for (int i = 0; i < group.getChildCount(); i++) {
                View found = findBoardView(group.getChildAt(i));
                if (found != null) return found;
            }
        }
        return null;
    }

    @Override
    public void onActivityCreated(Activity activity, android.os.Bundle savedInstanceState) {}

    @Override
    public void onActivityStarted(Activity activity) {}

    @Override
    public void onActivityResumed(Activity activity) {
        if (accelerometer != null && sensorManager != null) {
            activityRef = new WeakReference<>(activity);
            sensorManager.registerListener(this, accelerometer, SensorManager.SENSOR_DELAY_UI);
        }
    }

    @Override
    public void onActivityPaused(Activity activity) {
        if (sensorManager != null) {
            sensorManager.unregisterListener(this);
        }
        mainHandler.removeCallbacks(idle);
        WORKER.execute(engine::quit);
    }

    @Override
    public void onActivityStopped(Activity activity) {}

    @Override
    public void onActivitySaveInstanceState(Activity activity, android.os.Bundle outState) {}

    @Override
    public void onActivityDestroyed(Activity activity) {}
}