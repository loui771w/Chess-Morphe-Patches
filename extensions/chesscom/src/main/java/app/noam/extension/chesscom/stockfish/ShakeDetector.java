package app.noam.extension.chesscom.stockfish;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;

import java.lang.ref.WeakReference;
import java.util.List;

import app.noam.extension.chesscom.Features;
import app.noam.extension.chesscom.Utils;
import app.noam.extension.chesscom.arrows.Arrows;
import app.noam.extension.chesscom.board.BoardViews;

/**
 * Detects shake gestures and triggers Stockfish analysis of the current board position.
 */
public final class ShakeDetector implements SensorEventListener, Application.ActivityLifecycleCallbacks {
    private static final float SHAKE_THRESHOLD = 12.0f; // m/s^2
    private static final long SHAKE_COOLDOWN_MS = 2000; // Minimum time between shakes
    private static final long ANALYSIS_TIMEOUT_MS = 10_000; // Max time to wait for analysis

    private static ShakeDetector instance;

    private final SensorManager sensorManager;
    private final Sensor accelerometer;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Engine engine = new Engine();
    private final Runnable idle = () -> WORKER.execute(engine::quit);

    private volatile long lastShakeTime = 0;
    private volatile boolean analyzing = false;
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

    /**
     * Initializes the shake detector and registers it as an activity lifecycle callback.
     * Called from MainApplication.onCreate via the patch.
     */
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

        if (gForce > SHAKE_THRESHOLD) {
            lastShakeTime = now;
            analyzeCurrentPosition();
        }
    }

    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) {}

    private void analyzeCurrentPosition() {
        if (analyzing) return;
        Activity activity = activityRef.get();
        if (activity == null || activity.isFinishing()) return;

        View decor = activity.getWindow().getDecorView();
        View boardView = findBoardView(decor);
        if (boardView == null) {
            Utils.toast("No board found");
            return;
        }

        Object board = BoardViews.host((ViewGroup) boardView);
        if (board == null) {
            // Try the view itself for v2 board
            if (BoardViews.V2_BOARD.equals(boardView.getClass().getName())) {
                board = boardView;
            }
        }
        if (board == null) {
            Utils.toast("Could not access board");
            return;
        }

        Object position = BoardViews.position(board);
        if (position == null) {
            Utils.toast("No position available");
            return;
        }

        String fen = Analysis.fen(position);
        if (fen == null) {
            Utils.toast("Could not read position");
            return;
        }

        analyzing = true;
        WORKER.execute(() -> {
            try {
                if (!engine.ready()) {
                    Context context = Utils.context();
                    if (context == null || !engine.start(context)) {
                        mainHandler.post(() -> {
                            analyzing = false;
                            Utils.toast("Stockfish could not start");
                        });
                        return;
                    }
                }

                Engine.Result result = engine.analyse(fen, Analysis.depth(), 1, null);
                mainHandler.post(() -> {
                    analyzing = false;
                    if (result.valid() && !result.moves.isEmpty()) {
                        String bestMove = result.moves.get(0);
                        // Convert UCI (e.g., "e2e4") to from/to squares (a1=0)
                        int[][] moves = uciToSquares(bestMove);
                        // Show arrow on board using existing Arrows infrastructure
                        Arrows.showEngine(decor, moves, result.score, result.mate, result.over);
                        // Auto-clear after 5 seconds
                        mainHandler.postDelayed(() -> Arrows.clearEngine(decor), 5000);
                    } else if (result.over) {
                        Utils.toast("Game over");
                    } else {
                        Utils.toast("No moves found");
                    }
                });
            } catch (Throwable t) {
                analyzing = false;
                mainHandler.post(() -> Utils.toast("Analysis failed"));
                Utils.logError("Shake analysis failed", t);
            }
        });

        // Timeout fallback
        mainHandler.postDelayed(() -> {
            if (analyzing) {
                analyzing = false;
                engine.stopSearch();
                Utils.toast("Analysis timed out");
            }
        }, ANALYSIS_TIMEOUT_MS);
    }

    /**
     * Converts a UCI move (e.g., "e2e4") to from/to squares array where a1=0.
     */
    private static int[][] uciToSquares(String uci) {
        if (uci == null || uci.length() < 4) return new int[0][];
        int fromFile = uci.charAt(0) - 'a';
        int fromRank = uci.charAt(1) - '1';
        int toFile = uci.charAt(2) - 'a';
        int toRank = uci.charAt(3) - '1';
        int from = fromFile + 8 * fromRank;
        int to = toFile + 8 * toRank;
        return new int[][]{{from, to}};
    }

    /**
     * Finds a ChessBoardView in the view hierarchy.
     */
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

    // ActivityLifecycleCallbacks implementation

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