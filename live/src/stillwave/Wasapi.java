package stillwave;

import java.io.IOException;
import java.lang.foreign.*;
import java.lang.invoke.*;
import java.util.*;
import java.util.concurrent.*;

import static java.lang.foreign.ValueLayout.*;

/** Windows loopback capture. One app and its children, or every app except this game. */
final class Wasapi implements Tap {
    private static final MemorySegment CLIENT = Com.guid("1cb9ad4c-dbfa-4c32-b178-c2f568a703b2");
    private static final MemorySegment CAPTURE = Com.guid("c8adbd64-e71e-48a0-a4de-185c395cd317");
    private static final int LOOPBACK = 0x20000;
    private static final int SILENT = 2;
    private static final Handler HANDLER = new Handler();

    private final Tap.Scope scope;
    private final Arena arena = Arena.ofConfined();
    private final MemorySegment data = arena.allocate(8), count = arena.allocate(4), flags = arena.allocate(4);
    private MemorySegment client, capture;
    private byte[] rest = new byte[0];
    private int offset;
    private final long pid;
    private long nextCheck;

    /**
     * @param pid root process of the music app, or zero for every app except Minecraft
     */
    static Wasapi open(long pid) throws IOException {
        Com.enter();
        boolean ready = false;
        try {
            // A device-wide fallback would include the game even when it was excluded.
            var tap = new Wasapi(pid);
            ready = true;
            return tap;
        } finally {
            if (!ready) Com.leave();
        }
    }

    private Wasapi(long pid) throws IOException {
        scope = pid > 0 ? Tap.Scope.APP : Tap.Scope.OTHERS;
        this.pid = pid;
        try {
            var parameters = arena.allocate(12, 4);
            parameters.set(JAVA_INT, 0, 1);
            parameters.set(JAVA_INT, 4, (int)(pid > 0 ? pid : ProcessHandle.current().pid()));
            parameters.set(JAVA_INT, 8, pid > 0 ? 0 : 1);
            var variant = arena.allocate(24, 8);
            variant.set(JAVA_SHORT, 0, (short)65);
            variant.set(JAVA_INT, 8, 12);
            variant.set(ADDRESS, 16, parameters);
            client = HANDLER.activate(arena, variant);
            start(LOOPBACK);
        } catch (IOException | RuntimeException failure) {
            drop();
            throw failure;
        }
    }

    private void start(int streamFlags) throws IOException {
        var format = arena.allocate(18, 4);
        format.set(JAVA_SHORT, 0, (short)1);
        format.set(JAVA_SHORT, 2, (short)2);
        format.set(JAVA_INT, 4, Pcm.RATE);
        format.set(JAVA_INT, 8, Pcm.RATE * FRAME);
        format.set(JAVA_SHORT, 12, (short)FRAME);
        format.set(JAVA_SHORT, 14, (short)16);
        Com.call("Listen", client, 3, 0, streamFlags, 2_000_000L, 0L, format, MemorySegment.NULL);
        Com.call("Capture", client, 14, CAPTURE, data);
        capture = data.get(ADDRESS, 0);
        Com.call("Start", client, 10);
    }

    @Override public int read(byte[] pcm) throws IOException {
        if (pid > 0 && Deck.now() > nextCheck) {
            nextCheck = Deck.now() + 2000;
            if (!ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false)) throw new IOException("The music app closed");
        }
        if (offset == rest.length) {
            int result = Com.raw(capture, 3, data, count, flags, MemorySegment.NULL, MemorySegment.NULL);
            if (result < 0) throw new Com.Failure("Sound output changed", result);
            int frames = count.get(JAVA_INT, 0);
            if (result == Com.S_OK && frames > 0) {
                int size = frames * FRAME;
                if (rest.length != size) rest = new byte[size];
                if ((flags.get(JAVA_INT, 0) & SILENT) != 0 || data.get(ADDRESS, 0).address() == 0) Arrays.fill(rest, (byte)0);
                else MemorySegment.copy(data.get(ADDRESS, 0).reinterpret(size), JAVA_BYTE, 0, rest, 0, size);
                offset = 0;
            } else offset = rest.length;
            Com.call("Release", capture, 4, frames);
            if (offset == rest.length) return 0;
        }
        int size = Math.min(pcm.length, rest.length - offset);
        System.arraycopy(rest, offset, pcm, 0, size);
        offset += size;
        return size;
    }

    @Override public Tap.Scope scope() { return scope; }

    private void drop() {
        Arrays.fill(rest, (byte)0);
        if (capture != null) {
            Com.raw(client, 11);
            Com.release(capture);
        }
        Com.release(client);
        client = capture = null;
        arena.close();
    }

    @Override public void close() {
        drop();
        Com.leave();
    }

    /** Per-call COM callbacks from a fixed forever-lived ring so a timed-out activation can never trip a newer call. */
    private static final class Handler {
        private static final Set<String> KNOWN = Set.of("00000000-0000-0000-c000-000000000046",
            "94ea2b94-e9cc-49e0-c0ff-ee64ca8f5b90", "41d949ab-9862-444a-80f6-c261334da5eb");
        private static final int SLOTS = 16;
        private static final ConcurrentHashMap<Long, CountDownLatch> PENDING = new ConcurrentHashMap<>();
        private final MemorySegment[] objects = new MemorySegment[SLOTS];
        private final MethodHandle activate = Com.api("mmdevapi.dll", "ActivateAudioInterfaceAsync", "PPPPP");
        private final MemorySegment path = Com.FOREVER.allocateFrom("VAD\\Process_Loopback", java.nio.charset.StandardCharsets.UTF_16LE);
        private long sequence;

        Handler() {
            var table = Com.FOREVER.allocate(32, 8);
            try {
                var here = MethodHandles.lookup();
                var one = MethodType.methodType(int.class, MemorySegment.class);
                table.set(ADDRESS, 0, Com.stub(here.findStatic(Handler.class, "query",
                    MethodType.methodType(int.class, MemorySegment.class, MemorySegment.class, MemorySegment.class)), "PPP"));
                table.set(ADDRESS, 8, Com.stub(here.findStatic(Handler.class, "count", one), "P"));
                table.set(ADDRESS, 16, Com.stub(here.findStatic(Handler.class, "count", one), "P"));
                table.set(ADDRESS, 24, Com.stub(here.findStatic(Handler.class, "completed",
                    MethodType.methodType(int.class, MemorySegment.class, MemorySegment.class)), "PP"));
            } catch (ReflectiveOperationException impossible) {
                throw new AssertionError(impossible);
            }
            for (int i = 0; i < SLOTS; i++) {
                objects[i] = Com.FOREVER.allocate(16, 8);
                objects[i].set(ADDRESS, 0, table);
            }
        }

        static int query(MemorySegment self, MemorySegment id, MemorySegment out) {
            var bytes = id.reinterpret(16);
            String name = String.format("%08x-%04x-%04x-", bytes.get(JAVA_INT, 0), bytes.get(JAVA_SHORT, 4), bytes.get(JAVA_SHORT, 6))
                + HexFormat.of().formatHex(bytes.asSlice(8, 2).toArray(JAVA_BYTE)) + "-"
                + HexFormat.of().formatHex(bytes.asSlice(10, 6).toArray(JAVA_BYTE));
            boolean known = KNOWN.contains(name);
            out.reinterpret(8).set(ADDRESS, 0, known ? self : MemorySegment.NULL);
            return known ? Com.S_OK : Com.NO_INTERFACE;
        }

        static int count(MemorySegment self) { return 1; }

        static int completed(MemorySegment self, MemorySegment operation) {
            long id = self.reinterpret(16).get(JAVA_LONG, 8);
            var latch = PENDING.remove(id);
            if (latch != null) latch.countDown();
            return Com.S_OK;
        }

        synchronized MemorySegment activate(Arena arena, MemorySegment variant) throws IOException {
            var out = arena.allocate(8);
            long id = ++sequence;
            var slot = objects[(int)(id % SLOTS)];
            slot.set(JAVA_LONG, 8, id);
            var latch = new CountDownLatch(1);
            PENDING.put(id, latch);
            int result = Com.invoke(activate, path, CLIENT, variant, slot, out);
            if (result < 0) {
                PENDING.remove(id);
                throw new Com.Failure("App sound", result);
            }
            var operation = out.get(ADDRESS, 0);
            if (operation.address() == 0) {
                PENDING.remove(id);
                throw new IOException("App sound did not start");
            }
            try {
                if (!latch.await(3, TimeUnit.SECONDS)) throw new IOException("App sound did not start");
                var status = arena.allocate(4);
                Com.call("App sound", operation, 3, status, out);
                if (status.get(JAVA_INT, 0) < 0) throw new Com.Failure("App sound", status.get(JAVA_INT, 0));
                var audioClient = out.get(ADDRESS, 0);
                if (audioClient.address() == 0) throw new IOException("App sound did not start");
                return audioClient;
            } catch (InterruptedException stop) {
                Thread.currentThread().interrupt();
                throw new IOException("Stopped", stop);
            } finally {
                PENDING.remove(id);
                Com.release(operation);
            }
        }
    }

    private static final Map<String, String> PROGRAMS = Map.of("308046b0af4a39cb", "firefox.exe", "firefox", "firefox.exe",
        "msedge", "msedge.exe", "microsoftedge", "msedge.exe", "chrome", "chrome.exe", "brave", "brave.exe",
        "opera", "opera.exe", "vivaldi", "vivaldi.exe", "spotify", "spotify.exe");

    /** The oldest running process of the app, so its audio helper processes are included. */
    static long root(String app) {
        String name = app.toLowerCase(Locale.ROOT);
        if (name.contains("_") && name.contains("!")) {
            // A Store app lives in a folder named after its package.
            String folder = "\\windowsapps\\" + name.substring(0, name.indexOf('_')) + "_";
            long store = top(path -> path.contains(folder));
            if (store != 0) return store;
        }
        String program = name.matches("[0-9a-f]{16}") ? "firefox.exe" : name.endsWith(".exe") ? name.substring(Math.max(name.lastIndexOf('\\'), name.lastIndexOf('/')) + 1)
            : PROGRAMS.entrySet().stream().filter(entry -> name.contains(entry.getKey())).map(Map.Entry::getValue).findFirst().orElse("");
        if (program.isEmpty()) return 0;
        return top(path -> path.endsWith("\\" + program));
    }

    private static long top(java.util.function.Predicate<String> program) {
        return ProcessHandle.allProcesses().filter(process -> runs(process, program))
            .filter(process -> process.parent().map(parent -> !runs(parent, program)).orElse(true))
            // A stray updater can share the name. The app itself has the children.
            .max(Comparator.comparingLong(process -> process.children().count())).map(ProcessHandle::pid).orElse(0L);
    }

    private static boolean runs(ProcessHandle process, java.util.function.Predicate<String> program) {
        return process.info().command().map(path -> program.test(path.toLowerCase(Locale.ROOT))).orElse(false);
    }
}
