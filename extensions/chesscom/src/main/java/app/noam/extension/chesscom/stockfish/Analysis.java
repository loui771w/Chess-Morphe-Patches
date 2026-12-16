package app.noam.extension.chesscom.stockfish;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.View;

import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import app.noam.extension.chesscom.Features;
import app.noam.extension.chesscom.Utils;
import app.noam.extension.chesscom.arrows.Arrows;
import app.noam.extension.chesscom.gamereview.GameReview;

/**
 * Stockfish on the phone, offline: best-move arrows, and an eval bar where chess.com has none, on
 * the boards of the screens below. Live and daily games, puzzles and anything else played against
 * a person never get it.
 */
public final class Analysis {
    /**
     * Screens with no engine of chess.com's own, which get the arrows and the eval bar: the game
     * explorer and finished games. Not a bot or coach game being played, and not chess.com's
     * engine-free analysis board (selfengineless), which only the page of a daily game in
     * progress opens.
     */
    private static final Set<String> SCREENS = new HashSet<>(Arrays.asList(
        "com.chess.features.explorer.GameExplorerActivity",
        "com.chess.features.live.archive.ArchivedLiveGameActivity",
        "com.chess.features.versusbots.archive.ArchivedBotGameActivityV2"
    ));
    private static final String REVIEW_SCREEN = "com.chess.gamereview.v2.GameReviewActivity";
    /**
     * Live game screens (vs person or bot) - only clear shake arrows on position change.
     * No auto-analysis; shake-to-analyze handles that.
     * Update when chess.com changes activity class names.
     */
    private static final Set<String> LIVE_GAME_SCREENS = new HashSet<>(Arrays.asList(
        "com.chess.realchess.ui.game.RealGameActivity",      // Player vs player
        "com.chess.features.versusbots.game.BotGameActivityV2"  // Bot games
    ));
    /**
     * The analysis boards and Game Review draw chess.com's own eval bar, so they only get the arrows;
     * in a review by Lichess's servers, only on the moves Lichess did not mark.
     */
    private static final Set<String> ARROW_SCREENS = new HashSet<>(Arrays.asList(
        "com.chess.features.analysis.standalone.StandaloneAnalysisActivity",
        "com.chess.features.analysis.standalonev2.StandaloneAnalysisActivityV2",
        REVIEW_SCREEN
        // "com.chess.features.puzzles.rated.RatedPuzzlesGameActivity",     // Puzzles (Lichess, rated)
        // "com.chess.features.puzzles.battle.PuzzlesBattleGameActivity",   // Puzzles Battle
        // "com.chess.features.puzzles.daily.NewDailyPuzzleActivity"        // Daily Puzzle
    ));

    /** Puzzle screens (commented — uncomment in ARROW_SCREENS to enable auto-analysis). */
    // private static final Set<String> PUZZLE_SCREENS = new HashSet<>(Arrays.asList(
    //     "com.chess.features.puzzles.rated.RatedPuzzlesGameActivity",     // Puzzles (Lichess, rated)
    //     "com.chess.features.puzzles.battle.PuzzlesBattleGameActivity",   // Puzzles Battle
    //     "com.chess.features.puzzles.daily.NewDailyPuzzleActivity"        // Daily Puzzle
    // ));

    public static final int[] DEPTHS = {14, 18, 22};
    public static final String[] DEPTH_NAMES = {"Quick", "Normal", "Deep"};
    private static final String DEPTH = "stockfish_depth";
    private static final String LINES = "stockfish_lines";
    private static final String ARROWS = "stockfish_arrows";
    private static final String BAR = "stockfish_bar";
    /** The engine holds its network in memory, so it stops when nothing has asked for a while. */
    private static final long IDLE_MS = 120_000;

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "MorpheStockfish");
        thread.setDaemon(true);
        thread.setPriority(Thread.MIN_PRIORITY);
        return thread;
    });
    private static final Engine ENGINE = new Engine();
    private static final Runnable IDLE = () -> WORKER.execute(ENGINE::quit);

    /** The position the board shows now; older searches stop and their results are dropped. */
    private static volatile String wanted;
    private static WeakReference<View> wantedScreen = new WeakReference<>(null);
    /** FEN for in-progress shake analysis; cleared when done. */
    static volatile String shakeWanted;
    private static volatile boolean searching;
    private static boolean failed;
    private static Method fenGetter;

    private Analysis() {}

    /** The position's FEN getter (an obfuscated interface method); set by the patch. */
    static String fenMethod() {
        return "";
    }

    public static boolean enabled() {
        return Features.stockfishPatched() && Features.isEnabled(Features.STOCKFISH);
    }

    /** The board's view state got a new position. */
    public static void onPosition(Object position) {
        if (position == null || !enabled()) return;
        // The first position is set while the screen is still being created.
        Activity activity = Utils.topActivity();
        if (activity == null) {
            Log.d("MorpheAnalysis", "onPosition: no top activity");
            return;
        }
        String name = activity.getClass().getName();
        boolean withBar = SCREENS.contains(name);
        boolean isArrowScreen = ARROW_SCREENS.contains(name);
        boolean isLiveGame = LIVE_GAME_SCREENS.contains(name);
        Log.d("MorpheAnalysis", "onPosition: screen=" + name + " withBar=" + withBar + " isArrowScreen=" + isArrowScreen + " isLiveGame=" + isLiveGame);
        if (!withBar && !isArrowScreen && !isLiveGame) {
            Log.d("MorpheAnalysis", "onPosition: screen not handled, returning");
            return;
        }
        String fen = fen(position);
        if (fen == null) {
            Log.d("MorpheAnalysis", "onPosition: fen is null");
            return;
        }
        Log.d("MorpheAnalysis", "onPosition: fen=" + fen + " wanted=" + wanted + " sameScreen=" + (wantedScreen.get() == activity.getWindow().getDecorView()));
        View decor = activity.getWindow().getDecorView();

        // Always clear old engine arrows on any position change (use clearAllEngine
        // in case the board view was recreated and marksNear can't find the old one)
        MAIN.post(Arrows::clearAllEngine);
        Log.d("MorpheAnalysis", "onPosition: posted clearAllEngine");

        // In a review by Lichess's servers chess.com shows Lichess's better move on each move Lichess
        // marked; Stockfish looks at the other positions live.
        if (name.equals(REVIEW_SCREEN) && GameReview.lichessReview() && GameReview.lichessArrow(fen)) {
            wanted = null;
            if (searching) ENGINE.stopSearch();
            Log.d("MorpheAnalysis", "onPosition: Lichess review with arrow, returning early");
            return;
        }
        if (fen.equals(wanted) && wantedScreen.get() == decor) {
            Log.d("MorpheAnalysis", "onPosition: same fen and screen, returning early (no clear)");
            return;
        }
        WeakReference<View> screen = new WeakReference<>(decor);
        wanted = fen;
        wantedScreen = screen;
        if (searching) ENGINE.stopSearch();
        MAIN.removeCallbacks(IDLE);
        Log.d("MorpheAnalysis", "onPosition: set wanted=" + fen + " isLiveGame=" + isLiveGame);
        // Live games: only clear shake arrows, don't start analysis
        if (!isLiveGame) {
            WORKER.execute(() -> analyse(fen, screen, withBar));
            Log.d("MorpheAnalysis", "onPosition: started analysis for non-live game");
        }
    }

    private static void analyse(String fen, WeakReference<View> screen, boolean withBar) {
        if (!fen.equals(wanted)) return;
        Context context = Utils.context();
        if (context == null) return;
        if (!ENGINE.ready()) {
            if (failed || !ENGINE.start(context)) {
                if (!failed) MAIN.post(() -> Utils.toast("Stockfish could not start on this phone"));
                failed = true;
                return;
            }
        }
        searching = true;
        Engine.Result result;
        try {
            result = ENGINE.analyse(fen, depth(), lines(), partial -> publish(fen, partial, screen, withBar));
        } finally {
            searching = false;
        }
        publish(fen, result, screen, withBar);
        MAIN.removeCallbacks(IDLE);
        MAIN.postDelayed(IDLE, IDLE_MS);
    }

    /** Called by Analysis for live arrows (no eval bar unless shake). */
    private static void publish(String fen, Engine.Result result, WeakReference<View> screen, boolean withBar) {
        if (!fen.equals(wanted) || !result.valid()) return;
        int[][] moves = arrows() ? squares(result.moves) : new int[0][];
        // Never show eval bar in live analysis; only on shake
        MAIN.post(() -> {
            View view = screen.get();
            if (view != null && fen.equals(wanted)) Arrows.showEngine(view, moves, Float.NaN, result.mate, result.over);
        });
    }

    /** Called by ShakeDetector to show arrows + eval bar for shake reveal. */
    static void publishShake(String fen, Engine.Result result, View decor) {
        if (!result.valid()) return;
        // Race condition guard: position changed while analysing
        if (!fen.equals(shakeWanted)) return;
        int[][] moves = arrows() ? squares(result.moves) : new int[0][];
        MAIN.post(() -> Arrows.showEngine(decor, moves, result.score, result.mate, result.over));
        shakeWanted = null;
    }

    /** Called by ShakeDetector before starting analysis. */
    static void setShakeWanted(String fen) {
        shakeWanted = fen;
    }

    /** UCI moves ("e2e4", "e7e8q") as from and to squares (a1 = 0). */
    static int[][] squares(List<String> moves) {
        int[][] squares = new int[moves.size()][];
        for (int i = 0; i < squares.length; i++) {
            String move = moves.get(i);
            squares[i] = new int[]{
                move.charAt(0) - 'a' + 8 * (move.charAt(1) - '1'),
                move.charAt(2) - 'a' + 8 * (move.charAt(3) - '1'),
            };
        }
        return squares;
    }

    /** The position as a FEN with all six fields, or null. */
    public static String fen(Object position) {
        if (position == null) return null;
        Class<?> type = position.getClass();

        // 1. Patch's method name (for V2 board)
        Method getter = findFenGetterByName(type, fenMethod());
        if (getter != null) {
            String fen = invokeAndValidate(position, getter);
            if (fen != null) return fen;
        }

        // 2. Scan all no-arg String methods (finds BoardState.toString() on old board)
        return scanForFenGetter(position, type);
    }

    private static String invokeAndValidate(Object position, Method getter) {
        try {
            Object value = getter.invoke(position);
            if (!(value instanceof String)) return null;
            return normalizeFen(((String) value).trim());
        } catch (Throwable t) {
            return null;
        }
    }

    /** Accepts full 6-field FEN or 4-field partial (no halfmove/fullmove), returns 6-field FEN or null. */
    private static String normalizeFen(String raw) {
        String[] fields = raw.split(" +");
        // Full FEN: 6 fields, 8 ranks
        if (fields.length == 6 && fields[0].split("/", -1).length == 8) {
            StringBuilder fen = new StringBuilder(fields[0]);
            for (int i = 1; i < 6; i++) fen.append(' ').append(fields[i]);
            return fen.toString();
        }
        // Partial FEN from BoardState.toString(): 4 fields (piece placement, side, castling, ep)
        if (fields.length == 4 && fields[0].split("/", -1).length == 8) {
            StringBuilder fen = new StringBuilder(fields[0]);
            for (int i = 1; i < 4; i++) fen.append(' ').append(fields[i]);
            fen.append(" 0 1"); // halfmove=0, fullmove=1
            return fen.toString();
        }
        return null;
    }

    private static Method findFenGetterByName(Class<?> type, String name) {
        if (name == null || name.isEmpty()) return null;
        // Check interfaces (public + package-private)
        for (Class<?> c = type; c != null; c = c.getSuperclass()) {
            for (Class<?> implemented : c.getInterfaces()) {
                try {
                    Method m = implemented.getMethod(name);
                    if (m.getReturnType() == String.class) return m;
                } catch (NoSuchMethodException ignored) {}
                try {
                    Method m = implemented.getDeclaredMethod(name);
                    if (m.getReturnType() == String.class) { m.setAccessible(true); return m; }
                } catch (NoSuchMethodException ignored) {}
            }
        }
        // Check class & superclasses
        for (Class<?> c = type; c != null; c = c.getSuperclass()) {
            try {
                Method m = c.getDeclaredMethod(name);
                if (m.getReturnType() == String.class) { m.setAccessible(true); return m; }
            } catch (NoSuchMethodException ignored) {}
        }
        return null;
    }

    private static String scanForFenGetter(Object position, Class<?> type) {
        List<Method> candidates = new ArrayList<>();

        // All public methods (incl. inherited like toString())
        for (Method m : type.getMethods()) {
            if (m.getParameterCount() == 0 && m.getReturnType() == String.class) {
                candidates.add(m);
            }
        }

        // Declared methods on hierarchy (package-private/protected)
        for (Class<?> c = type; c != null; c = c.getSuperclass()) {
            for (Method m : c.getDeclaredMethods()) {
                if (m.getParameterCount() == 0 && m.getReturnType() == String.class) {
                    boolean exists = false;
                    for (Method existing : candidates) {
                        if (existing.getName().equals(m.getName()) && existing.getDeclaringClass().equals(m.getDeclaringClass())) {
                            exists = true; break;
                        }
                    }
                    if (!exists) candidates.add(m);
                }
            }
            for (Class<?> iface : c.getInterfaces()) {
                for (Method m : iface.getDeclaredMethods()) {
                    if (m.getParameterCount() == 0 && m.getReturnType() == String.class) {
                        boolean exists = false;
                        for (Method existing : candidates) {
                            if (existing.getName().equals(m.getName()) && existing.getDeclaringClass().equals(m.getDeclaringClass())) {
                                exists = true; break;
                            }
                        }
                        if (!exists) candidates.add(m);
                    }
                }
            }
        }
        for (Method m : candidates) {
            try {
                m.setAccessible(true);
                Object value = m.invoke(position);
                if (!(value instanceof String)) continue;
                String fen = normalizeFen(((String) value).trim());
                if (fen != null) return fen;
            } catch (Throwable ignored) {}
        }
        return null;
    }

    public static int depthIndex() {
        SharedPreferences preferences = Features.preferences();
        int index = preferences == null ? 1 : preferences.getInt(DEPTH, 1);
        return Math.max(0, Math.min(DEPTHS.length - 1, index));
    }

    public static void setDepthIndex(int index) {
        SharedPreferences preferences = Features.preferences();
        if (preferences != null) preferences.edit().putInt(DEPTH, index).apply();
        wanted = null;
    }

    public static int depth() {
        return DEPTHS[depthIndex()];
    }

    public static int lines() {
        SharedPreferences preferences = Features.preferences();
        int lines = preferences == null ? 2 : preferences.getInt(LINES, 2);
        return Math.max(1, Math.min(3, lines));
    }

    public static void setLines(int lines) {
        SharedPreferences preferences = Features.preferences();
        if (preferences != null) preferences.edit().putInt(LINES, lines).apply();
        wanted = null;
    }

    public static boolean arrows() {
        SharedPreferences preferences = Features.preferences();
        return preferences == null || preferences.getBoolean(ARROWS, true);
    }

    public static void setArrows(boolean on) {
        SharedPreferences preferences = Features.preferences();
        if (preferences != null) preferences.edit().putBoolean(ARROWS, on).apply();
        wanted = null;
    }

    public static boolean bar() {
        SharedPreferences preferences = Features.preferences();
        return preferences == null || preferences.getBoolean(BAR, true);
    }

    public static void setBar(boolean on) {
        SharedPreferences preferences = Features.preferences();
        if (preferences != null) preferences.edit().putBoolean(BAR, on).apply();
        wanted = null;
    }
}
