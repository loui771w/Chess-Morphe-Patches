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
 */
public final class ShakeDetector implements SensorEventListener, Application.ActivityLifecycleCallbacks {
    private static final float DEFAULT_SHAKE_THRESHOLD = 20.0f; // m/s^2 - higher default to avoid accidental triggers
    private static final long SHAKE_COOLDOWN_MS = 2000; // Minimum time between shakes
    private static final long ANALYSIS_TIMEOUT_MS = 10_000; // Max time to wait for analysis

    private static ShakeDetector instance;

    // Background analysis cache: FEN -> Engine.Result
    private static final java.util.Map<String, Engine.Result> analysisCache = new java.util.concurrent.ConcurrentHashMap<>();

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

    /** Called by Analysis to cache background analysis result. */
    public static void cacheResult(String fen, Engine.Result result) {
        if (fen != null && result != null && result.valid()) {
            analysisCache.put(fen, result);
        }
    }

    /** Retrieves cached result for a FEN, or null if not cached. */
    public static Engine.Result getCachedResult(String fen) {
        if (fen == null) return null;
        return analysisCache.get(fen);
    }

    private static float getShakeThreshold() {
        SharedPreferences prefs = Features.preferences();
        if (prefs == null) return DEFAULT_SHAKE_THRESHOLD;
        int stored = prefs.getInt(Features.SHAKE_THRESHOLD, -1);
        if (stored < 0) return DEFAULT_SHAKE_THRESHOLD;
        // Stored as int (threshold * 100), so 12.0f = 1200
        return stored / 100f;
    }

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
        float threshold = getShakeThreshold();

        if (gForce > threshold) {
            lastShakeTime = now;
            // Haptic feedback (if enabled)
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
        if (analyzing) return;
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
            debugInfo.append("Board class: ").append(board.getClass().getName()).append("\n");
            copyAndShowError(debugInfo, "No position available");
            return;
        }
        debugInfo.append("Position: ").append(position.getClass().getName()).append("\n");

        String fen = Analysis.fen(position);
        if (fen == null) {
            debugInfo.append("ERROR: Could not read FEN from position\n");
            debugInfo.append("Position class: ").append(position.getClass().getName()).append("\n");
            debugInfo.append("Position superclass: ").append(position.getClass().getSuperclass().getName()).append("\n");
            debugInfo.append("Position interfaces: ");
            for (Class<?> iface : position.getClass().getInterfaces()) {
                debugInfo.append(iface.getName()).append(", ");
            }
            debugInfo.append("\n");
            debugInfo.append("FEN method name (from patch): '").append(Analysis.fenMethod()).append("'\n");

            // Debug: show all methods on interfaces that return String
            debugInfo.append("\n--- Methods returning String on interfaces ---\n");
            for (Class<?> iface : position.getClass().getInterfaces()) {
                debugInfo.append("Interface: ").append(iface.getName()).append("\n");
                for (Method m : iface.getMethods()) {
                    if (m.getReturnType() == String.class) {
                        debugInfo.append("  ").append(m.getName()).append("()\n");
                    }
                }
            }

            // Debug: show all methods on the class itself that return String
            debugInfo.append("\n--- Methods returning String on class ---\n");
            for (Class<?> c = position.getClass(); c != null; c = c.getSuperclass()) {
                debugInfo.append("Class: ").append(c.getName()).append("\n");
                for (Method m : c.getDeclaredMethods()) {
                    if (m.getReturnType() == String.class) {
                        debugInfo.append("  ").append(m.getName()).append("()\n");
                    }
                }
            }

            copyAndShowError(debugInfo, "Could not read position");
            return;
        }
        debugInfo.append("FEN: ").append(fen).append("\n");

        // Clear any old shake results before showing new ones (handles turn switch without position callback)
        mainHandler.post(() -> Arrows.clearEngine(decor));

        // Check cache first for instant reveal
        Engine.Result cached = getCachedResult(fen);
        if (cached != null) {
            // Instant reveal from cache: show all lines + eval bar
            Analysis.publishShake(fen, cached, decor);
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

                Engine.Result result = engine.analyse(fen, Analysis.depth(), Analysis.lines(), null);
                // Cache for future shakes
                cacheResult(fen, result);
                mainHandler.post(() -> {
                    analyzing = false;
                    // Verify position hasn't changed during analysis (e.g., bot moved)
                    String currentFen = getCurrentFen(decor);
                    if (currentFen == null || !currentFen.equals(fen)) {
                        // Position changed, don't show stale analysis
                        return;
                    }
                    if (result.valid() && !result.moves.isEmpty()) {
                        // Clear again in case position changed during analysis
                        Arrows.clearEngine(decor);
                        // Show ALL lines (not just best move) + eval bar
                        Analysis.publishShake(fen, result, decor);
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
     * Gets the board object from a board view.
     * For old ChessBoardView: finds its PieceView child (which has custom getParent()).
     * For V2 board: the view itself is the board.
     */
    private Object getBoardFromView(View boardView, StringBuilder debugInfo) {
        String className = boardView.getClass().getName();

        // V2 board: the view itself is the board
        if (BoardViews.V2_BOARD.equals(className)) {
            debugInfo.append("Using V2 board directly\n");
            return boardView;
        }

        // Old ChessBoardView: find its PieceView child
        if (BoardViews.CHESS_BOARD_VIEW.equals(className) && boardView instanceof ViewGroup) {
            ViewGroup chessBoardView = (ViewGroup) boardView;
            debugInfo.append("Old ChessBoardView found, searching for PieceView child...\n");

            // Look for a child that has a custom getParent() method (not ViewParent)
            for (int i = 0; i < chessBoardView.getChildCount(); i++) {
                View child = chessBoardView.getChildAt(i);
                debugInfo.append("  Child ").append(i).append(": ").append(child.getClass().getName()).append("\n");

                // Check if this child has a getParent() method that returns non-ViewParent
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

            // Fallback: try BoardViews.host on the ChessBoardView itself (might work in some versions)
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

    /**
     * Gets the current FEN from the board on screen, or null if not available.
     */
    private String getCurrentFen(View decor) {
        View boardView = findBoardView(decor);
        if (boardView == null) return null;
        Object board = getBoardFromView(boardView, new StringBuilder());
        if (board == null) return null;
        Object position = BoardViews.position(board);
        if (position == null) return null;
        return Analysis.fen(position);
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