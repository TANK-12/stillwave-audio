package stillwave;

import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.*;

/** Keeps a current picture of what other apps play and passes on button presses. All system calls stay on its own thread. */
final class Remote implements AutoCloseable {
    interface Factory { Media.Bridge open() throws IOException; }
    private record Order(Media.Session session, Media.Command command, int position) {}
    /** What the person just asked for, shown until the app reports it back. */
    private record Hope(String identity, Boolean playing, Integer position, long at, long until) {}

    private final Factory factory;
    /** Receives a track identity and its encoded cover, or null when it has none. */
    private final BiConsumer<String, byte[]> covers;
    private final BlockingQueue<Order> orders = new LinkedBlockingQueue<>(32);
    private final Map<String, Hope> hopes = new ConcurrentHashMap<>();
    private final Map<String, Float> ratios = new ConcurrentHashMap<>();
    private final Map<String, Media.Source> corrections = new ConcurrentHashMap<>();
    private final Map<String, Long> started = new ConcurrentHashMap<>();
    private volatile List<Media.Session> reported = List.of();
    private volatile String problem = "", refusal = "";
    private volatile long watched, refusedAt, generation;
    private volatile boolean enabled, closed, ready;
    private Thread worker;

    Remote(Factory factory, BiConsumer<String, byte[]> covers) {
        this.factory = factory;
        this.covers = covers;
    }

    static Media.Bridge system() throws IOException {
        String name = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        try {
            if (name.startsWith("windows")) return new Smtc();
            if (name.contains("linux")) {
                String blocked = Mpris.blocked(Path.of("/.flatpak-info"));
                if (!blocked.isEmpty()) throw new IOException(blocked);
                return new Mpris(System.getenv("DBUS_SESSION_BUS_ADDRESS"));
            }
        } catch (LinkageError | IllegalStateException | IllegalArgumentException missing) {
            throw new IOException("This system's media controls are unavailable", missing);
        }
        throw new IOException("Media controls work on Windows and Linux");
    }

    synchronized void enable(boolean on) {
        // Called every client tick. Only transitions should consume space in the command queue.
        if (closed || on == enabled) return;
        enabled = on;
        if (!on) {
            generation++;
            reported = List.of();
            problem = refusal = "";
            ready = false;
            orders.clear();
            hopes.clear();
            started.clear();
        }
        if (on && worker == null && !closed) worker = Thread.ofPlatform().name("Stillwave remote").daemon().start(this::run);
        if (worker != null) wake();
    }

    /** A visible player asks for quicker updates. */
    void watch() {
        if (!enabled) return;
        long now = Deck.now();
        if (now - watched > 1500) { watched = now; wake(); }
        watched = now;
    }

    private void wake() { orders.offer(new Order(null, null, 0)); }

    private void run() {
        Media.Bridge bridge = null;
        var pictures = new HashMap<String, long[]>();
        long retry = 0, connection = generation;
        try {
            while (!closed) {
                Order order = null;
                try {
                    long pause = !enabled ? 60_000 : bridge == null ? 4000 : Deck.now() - watched < 2500 ? 500 : reported.stream().anyMatch(Media.Session::playing) ? 1000 : 2500;
                    if (!hopes.isEmpty()) pause = Math.min(pause, 180);
                    order = orders.poll(pause, TimeUnit.MILLISECONDS);
                } catch (InterruptedException stop) {
                    if (closed) break;
                }
                if (connection != generation) {
                    connection = generation;
                    if (bridge != null) { bridge.close(); bridge = null; }
                    pictures.clear();
                    retry = 0;
                }
                if (!enabled || closed) continue;
                try {
                    if (bridge == null) {
                        if (Deck.now() < retry) continue;
                        bridge = factory.open();
                        problem = "";
                    }
                    if (order != null && order.command != null) {
                        try {
                            bridge.send(order.session, order.command, order.position);
                        } catch (Com.Failure | DBus.Refused | Media.Refused | java.net.SocketTimeoutException refused) {
                            refuse(order.session);
                        }
                    }
                    var list = bridge.sessions();
                    synchronized (this) {
                        if (!enabled || connection != generation) continue;
                        settle(list);
                        ready = true;
                    }
                    pictures(bridge, list, pictures);
                } catch (IOException | RuntimeException | LinkageError failure) {
                    if (!enabled || connection != generation) continue;
                    if (order != null && order.command != null && bridge != null) refuse(order.session);
                    problem = failure.getMessage() == null || !(failure instanceof IOException) ? "Media controls stopped" : failure.getMessage();
                    reported = List.of();
                    ready = false;
                    if (bridge != null) bridge.close();
                    bridge = null;
                    retry = Deck.now() + 8000;
                }
            }
        } finally {
            if (bridge != null) bridge.close();
        }
    }

    private void refuse(Media.Session session) {
        hopes.remove(session.key());
        refusal = session.name() + " did not accept that";
        refusedAt = Deck.now();
    }

    private void settle(List<Media.Session> list) {
        long now = Deck.now();
        // The new list goes first, or a met hope would show the old state for a moment.
        reported = List.copyOf(list);
        for (var session : list) {
            if (session.playing()) started.putIfAbsent(session.key(), now); else started.remove(session.key());
            var hope = hopes.get(session.key());
            if (hope == null) continue;
            boolean met = (hope.playing == null || hope.playing == session.playing())
                && (hope.position == null || Math.abs(session.elapsed(now) - expected(hope, now, session.playing())) < 2500);
            if (met || now > hope.until || !hope.identity.equals(session.identity())) hopes.remove(session.key());
        }
        started.keySet().removeIf(key -> list.stream().noneMatch(session -> session.key().equals(key)));
        hopes.entrySet().removeIf(entry -> now > entry.getValue().until || list.stream().noneMatch(session -> session.key().equals(entry.getKey())));
    }

    private static long expected(Hope hope, long now, boolean playing) { return hope.position + (playing ? now - hope.at : 0); }

    /** Covers often arrive after the title, so look again shortly after each change. */
    private void pictures(Media.Bridge bridge, List<Media.Session> list, Map<String, long[]> seen) throws IOException {
        long now = Deck.now();
        seen.keySet().removeIf(identity -> now - seen.get(identity)[0] > 600_000);
        for (var session : list) {
            String identity = session.identity();
            var state = seen.computeIfAbsent(identity, key -> new long[]{now, 0, 0});
            long age = now - state[0];
            int due = session.art().startsWith("https://") && state[2] == 0
                ? 1 + (int)Math.min(14, age / 500) : age > 6000 ? 3 : age > 1500 ? 2 : 1;
            if (state[1] >= due) continue;
            state[1] = due;
            byte[] image;
            try { image = session.art().isEmpty() ? null : bridge.art(session); }
            catch (IOException | RuntimeException moved) { image = null; }
            long hash = image == null ? 0 : Arrays.hashCode(image) | 1L << 40;
            if (hash == state[2] && due > 1) continue;
            state[2] = hash;
            covers.accept(identity, image);
        }
    }

    /** Width divided by height, known once a cover is decoded. */
    void shape(String identity, float ratio) {
        if (ratios.size() > 200) ratios.clear();
        ratios.put(identity, ratio);
    }

    /** Sessions with pending presses already applied, so buttons answer at once. */
    List<Media.Session> sessions() {
        long now = Deck.now();
        // Hopes before the list, the other way round from settle(), so no press is lost in between.
        var hopes = Map.copyOf(this.hopes);
        var list = reported;
        if (hopes.isEmpty()) return list;
        return list.stream().map(session -> {
            var hope = hopes.get(session.key());
            if (hope == null || now > hope.until || !hope.identity.equals(session.identity())) return session;
            boolean playing = hope.playing == null ? session.playing() : hope.playing;
            long position = hope.position == null ? session.elapsed(now) : expected(hope, now, playing);
            return new Media.Session(session.key(), session.app(), session.name(), session.title(), session.artist(), session.album(), session.url(),
                session.length(), Math.clamp(position, 0, session.length() > 0 ? session.length() : Integer.MAX_VALUE), now, playing, session.can(), session.pid(), session.art());
        }).toList();
    }

    Media.Source source(Media.Session session) {
        var fixed = corrections.get(session.app());
        return fixed != null && Media.guessed(session) ? fixed : Media.source(session, ratios.getOrDefault(session.identity(), 1f));
    }

    /** The badge is a guess for plain browser tabs. People can set it right. */
    void correct(String app, Media.Source source) { corrections.put(app, source); }

    Media.Session find(Media.Source source) {
        return sessions().stream().filter(session -> source(session) == source).max(order()).orElse(null);
    }

    /** The app that is heard now. The one that started last wins. */
    Media.Session current() { return sessions().stream().filter(Media.Session::playing).max(order()).orElse(null); }

    private Comparator<Media.Session> order() {
        return Comparator.<Media.Session, Boolean>comparing(Media.Session::playing).thenComparing(session -> started.getOrDefault(session.key(), 0L));
    }

    void send(Media.Session session, Media.Command command, int position) {
        if (!enabled || closed) return;
        long now = Deck.now();
        boolean playing = command == Media.Command.PLAY || command == Media.Command.TOGGLE && !session.playing();
        switch (command) {
            case SEEK -> hopes.put(session.key(), new Hope(session.identity(), null, position, now, now + 7000));
            case PLAY, PAUSE, TOGGLE -> hopes.put(session.key(), new Hope(session.identity(), playing, session.elapsed(now), now, now + 2500));
            default -> hopes.remove(session.key());
        }
        // A plain play or pause is clearer than a toggle when both sides may be out of step.
        if (command == Media.Command.TOGGLE && session.allows(playing ? Media.PLAY : Media.PAUSE)) command = playing ? Media.Command.PLAY : Media.Command.PAUSE;
        if (!orders.offer(new Order(session, command, position))) hopes.remove(session.key());
    }

    /** Empty while all is well. */
    String problem() { return problem; }
    boolean ready() { return ready; }
    boolean enabled() { return enabled; }
    String refusal() { return Deck.now() - refusedAt < 4000 ? refusal : ""; }

    @Override public synchronized void close() {
        closed = true;
        enabled = false;
        if (worker != null) worker.interrupt();
    }
}
