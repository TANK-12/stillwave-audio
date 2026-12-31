package stillwave;

import java.io.IOException;
import java.util.*;

/**
 * Turns sound that already plays on this PC into light levels. It is off until asked, holds ten milliseconds at a
 * time in memory, and has no way to save or send anything.
 */
final class Listener implements AutoCloseable {
    enum State { OFF, WAITING, LISTENING, PROBLEM }
    interface Factory { Tap open(Media.Session app) throws IOException; }
    private record Target(Media.Session app) {
        String key() { return app == null ? "" : app.key(); }
    }

    private final Factory factory;
    private volatile State state = State.OFF;
    private volatile String note = "";
    private volatile Tap.Scope scope = Tap.Scope.APP;
    private volatile String app = "";
    private volatile long heard;
    private volatile Target target;
    private volatile boolean on;
    private Thread worker;

    Listener(Factory factory) { this.factory = factory; }

    static Tap system(Media.Session app) throws IOException {
        String name = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        try {
            if (name.startsWith("windows")) {
                long root = app == null ? 0 : Wasapi.root(app.app());
                if (app != null && root == 0) throw new IOException("Cannot single out " + app.name());
                return Wasapi.open(root);
            }
            if (name.contains("linux")) {
                if (app != null && app.pid() <= 0) throw new IOException("Cannot single out " + app.name());
                return new Pulse(app == null ? 0 : app.pid());
            }
        } catch (LinkageError | IllegalStateException | IllegalArgumentException missing) {
            throw new IOException("This system cannot be heard", missing);
        }
        throw new IOException("Listening works on Windows and Linux");
    }

    /** Called every tick with the current wish. Passing no app with appOnly waits for one. */
    synchronized void update(boolean wanted, boolean appOnly, Media.Session current) {
        if (!wanted) {
            on = false;
            target = null;
            state = State.OFF;
            note = "";
            return;
        }
        on = true;
        var before = target;
        if (!appOnly) {
            if (before == null || before.app != null) target = new Target(null);
        } else if (current == null || !current.playing()) target = null;
        else if (before == null || before.app == null || !before.key().equals(current.key())
                || before.app.pid() != current.pid()) target = new Target(current);
        if (before != target) { state = State.WAITING; heard = 0; note = ""; }
        if (worker == null || !worker.isAlive()) worker = Thread.ofPlatform().name("Stillwave listener").daemon().priority(Thread.MAX_PRIORITY - 1).start(this::run);
    }

    private void run() {
        long retry = 0;
        Target failed = null;
        while (on) {
            var goal = target;
            if (goal == null) {
                state = State.WAITING;
                note = "";
                if (!pause(60)) return;
                continue;
            }
            if (goal == failed && Deck.now() < retry) {
                if (!pause(60)) return;
                continue;
            }
            try (Tap tap = factory.open(goal.app)) {
                if (!on || goal != target) continue;
                scope = tap.scope();
                if (scope != (goal.app == null ? Tap.Scope.OTHERS : Tap.Scope.APP))
                    throw new IOException("Cannot isolate the selected sound");
                app = goal.app == null ? "" : goal.app.name();
                listen(tap, goal);
            } catch (IOException | RuntimeException | LinkageError failure) {
                failed = goal;
                if (on && goal == target) {
                    state = State.PROBLEM;
                    note = failure instanceof IOException && failure.getMessage() != null ? failure.getMessage() : "Listening stopped";
                }
                retry = Deck.now() + 3000;
            }
        }
        state = State.OFF;
    }

    private static boolean pause(long ms) {
        try { Thread.sleep(ms); return true; } catch (InterruptedException stop) { return false; }
    }

    private void listen(Tap tap, Target goal) throws IOException {
        var levels = new Levels();
        var pcm = new byte[Tap.CHUNK];
        var part = new byte[Tap.CHUNK];
        int fill = 0;
        try {
            while (on && target == goal) {
                int size = tap.read(part);
                if (!on || target != goal) return;
                state = tap.active() ? State.LISTENING : State.WAITING;
                note = "";
                if (size == 0) {
                    if (!pause(3)) return;
                    continue;
                }
                int used = 0;
                while (used < size) {
                    int copy = Math.min(size - used, pcm.length - fill);
                    System.arraycopy(part, used, pcm, fill, copy);
                    used += copy;
                    fill += copy;
                    if (fill < pcm.length) break;
                    fill = 0;
                    if (loud(pcm)) heard = Deck.now();
                    // Muted players send exact silence. The meter then falls back to other voices by itself.
                    levels.measure(pcm, pcm.length / Tap.FRAME, 0, System.nanoTime());
                }
            }
        } finally {
            levels.close();
            Arrays.fill(pcm, (byte)0);
            Arrays.fill(part, (byte)0);
        }
    }

    private static boolean loud(byte[] pcm) {
        for (int i = 1; i + 2 < pcm.length; i += 8)
            if (pcm[i] > 0 || pcm[i] < -1 || pcm[i + 2] > 0 || pcm[i + 2] < -1) return true;
        return false;
    }

    /** Listening is only claimed while a capture is really open. */
    State state() { return state; }
    boolean hearing() { return state == State.LISTENING && Deck.now() - heard < 1200; }
    Tap.Scope scope() { return scope; }
    String app() { return app; }
    String note() { return note; }

    @Override public synchronized void close() {
        on = false;
        target = null;
        state = State.OFF;
        if (worker != null) worker.interrupt();
    }
}
