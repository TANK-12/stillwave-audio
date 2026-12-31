package stillwave;

import java.io.IOException;
import java.lang.foreign.*;
import java.lang.invoke.*;
import java.util.*;

import static java.lang.foreign.ValueLayout.*;

/** PulseAudio and PipeWire. Listens to single app streams, so the game and the microphone are never part of it. */
final class Pulse implements Tap {
    private static final int BACKLOG = CHUNK * 20;
    private static final class Api {
        static final SymbolLookup LIB = SymbolLookup.libraryLookup("libpulse.so.0", Arena.global());

        static MethodHandle of(String name, MemoryLayout result, MemoryLayout... args) {
            return Linker.nativeLinker().downcallHandle(LIB.findOrThrow(name),
                result == null ? FunctionDescriptor.ofVoid(args) : FunctionDescriptor.of(result, args));
        }

        static final MethodHandle LOOP = of("pa_mainloop_new", ADDRESS), LOOP_API = of("pa_mainloop_get_api", ADDRESS, ADDRESS),
            ITERATE = of("pa_mainloop_iterate", JAVA_INT, ADDRESS, JAVA_INT, ADDRESS), LOOP_FREE = of("pa_mainloop_free", null, ADDRESS),
            CONTEXT = of("pa_context_new", ADDRESS, ADDRESS, ADDRESS),
            CONNECT = of("pa_context_connect", JAVA_INT, ADDRESS, ADDRESS, JAVA_INT, ADDRESS),
            STATE = of("pa_context_get_state", JAVA_INT, ADDRESS), DISCONNECT = of("pa_context_disconnect", null, ADDRESS),
            CONTEXT_UNREF = of("pa_context_unref", null, ADDRESS),
            INPUTS = of("pa_context_get_sink_input_info_list", ADDRESS, ADDRESS, ADDRESS, ADDRESS),
            OPERATION_UNREF = of("pa_operation_unref", null, ADDRESS),
            PROPERTY = of("pa_proplist_gets", ADDRESS, ADDRESS, ADDRESS),
            STREAM = of("pa_stream_new", ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS),
            MONITOR = of("pa_stream_set_monitor_stream", JAVA_INT, ADDRESS, JAVA_INT),
            RECORD = of("pa_stream_connect_record", JAVA_INT, ADDRESS, ADDRESS, ADDRESS, JAVA_INT),
            STREAM_STATE = of("pa_stream_get_state", JAVA_INT, ADDRESS),
            PEEK = of("pa_stream_peek", JAVA_INT, ADDRESS, ADDRESS, ADDRESS), DROP = of("pa_stream_drop", JAVA_INT, ADDRESS),
            STREAM_CLOSE = of("pa_stream_disconnect", JAVA_INT, ADDRESS), STREAM_UNREF = of("pa_stream_unref", null, ADDRESS);
    }

    private static final class Voice {
        MemorySegment stream;
        final byte[] fifo = new byte[BACKLOG];
        int size;
    }

    private final long pid;
    private final Arena arena = Arena.ofConfined();
    private final MemorySegment out = arena.allocate(8), length = arena.allocate(8);
    private final MemorySegment specification = arena.allocate(12, 4), buffer = arena.allocate(20, 4), name = arena.allocateFrom("Stillwave meter");
    private final MemorySegment pidKey = arena.allocateFrom("application.process.id"), binaryKey = arena.allocateFrom("application.process.binary"),
        nameKey = arena.allocateFrom("application.name");
    private final MemorySegment listed;
    private final Map<Integer, Voice> voices = new HashMap<>();
    private final Set<Integer> wanted = new HashSet<>();
    private MemorySegment loop, context;
    private long nextList;

    /** A media process tree, or zero for every app except the game. */
    Pulse(long pid) throws IOException {
        this.pid = pid;
        specification.set(JAVA_INT, 0, 3);
        specification.set(JAVA_INT, 4, Pcm.RATE);
        specification.set(JAVA_BYTE, 8, (byte)2);
        for (int i = 0; i < 4; i++) buffer.set(JAVA_INT, 4 * i, -1);
        buffer.set(JAVA_INT, 16, CHUNK);
        try {
            listed = Linker.nativeLinker().upcallStub(MethodHandles.lookup().findVirtual(Pulse.class, "listed",
                MethodType.methodType(void.class, MemorySegment.class, MemorySegment.class, int.class, MemorySegment.class)).bindTo(this),
                FunctionDescriptor.ofVoid(ADDRESS, ADDRESS, JAVA_INT, ADDRESS), arena);
        } catch (ReflectiveOperationException impossible) {
            throw new AssertionError(impossible);
        }
        try {
            loop = pointer(Api.LOOP);
            if (loop.address() == 0) throw new IOException("Sound server unavailable");
            var api = pointer(Api.LOOP_API, loop);
            if (api.address() == 0) throw new IOException("Sound server unavailable");
            context = pointer(Api.CONTEXT, api, name);
            if (context.address() == 0) throw new IOException("Sound server unavailable");
            // Never start a sound server of our own.
            if (integer(Api.CONNECT, context, MemorySegment.NULL, 1, MemorySegment.NULL) < 0) throw new IOException("Sound server unavailable");
            long end = System.nanoTime() + 2_000_000_000L;
            while (integer(Api.STATE, context) != 4) {
                if (integer(Api.STATE, context) > 4 || System.nanoTime() > end) throw new IOException("Sound server unavailable");
                if (integer(Api.ITERATE, loop, 0, MemorySegment.NULL) <= 0) Thread.sleep(2);
            }
        } catch (InterruptedException stop) {
            close();
            Thread.currentThread().interrupt();
            throw new IOException("Stopped", stop);
        } catch (IOException | RuntimeException | LinkageError failure) {
            close();
            throw failure;
        }
    }

    private static Object invoke(MethodHandle handle, Object... args) {
        try { return handle.invokeWithArguments(args); }
        catch (Throwable failure) { throw new IllegalStateException(failure); }
    }

    private static int integer(MethodHandle handle, Object... args) { return (int)invoke(handle, args); }
    private static MemorySegment pointer(MethodHandle handle, Object... args) { return (MemorySegment)invoke(handle, args); }

    private String property(MemorySegment list, MemorySegment key) {
        var value = pointer(Api.PROPERTY, list, key);
        return value.address() == 0 ? "" : value.reinterpret(4096).getString(0).toLowerCase(Locale.ROOT);
    }

    /** Called by libpulse on this thread while the loop runs. It must never throw. */
    @SuppressWarnings("unused")
    private void listed(MemorySegment context, MemorySegment info, int end, MemorySegment user) {
        try {
            if (end != 0) {
                voices.entrySet().removeIf(entry -> {
                    if (wanted.contains(entry.getKey())) return false;
                    end(entry.getValue());
                    return true;
                });
                for (int index : wanted) if (!voices.containsKey(index) && voices.size() < 8) begin(index);
                return;
            }
            if (info == null || info.address() == 0) return;
            var input = info.reinterpret(376);
            var properties = input.get(ADDRESS, 344);
            if (properties.address() == 0) return;
            String owner = property(properties, pidKey), binary = property(properties, binaryKey), title = property(properties, nameKey);
            if (matches(owner, binary, title)) wanted.add(input.get(JAVA_INT, 0));
        } catch (RuntimeException | LinkageError ignored) {
            // A stream that vanished half way is simply not heard.
        }
    }

    private boolean matches(String owner, String binary, String title) {
        long process = owner.matches("\\d{1,18}") ? Long.parseLong(owner) : 0;
        if (process == ProcessHandle.current().pid() || binary.startsWith("java") || title.contains("minecraft") || title.contains("stillwave")) return false;
        // Two players can share a name or a binary. Neither proves who owns a stream.
        return pid == 0 || process > 0 && descends(process, pid);
    }

    private static boolean descends(long process, long root) {
        var step = ProcessHandle.of(process);
        for (int i = 0; i < 12 && step.isPresent(); i++) {
            if (step.get().pid() == root) return true;
            step = step.get().parent();
        }
        return process == root;
    }

    private void begin(int index) {
        var voice = new Voice();
        voice.stream = pointer(Api.STREAM, context, name, specification, MemorySegment.NULL);
        if (voice.stream.address() == 0) return;
        if (integer(Api.MONITOR, voice.stream, index) < 0) {
            // An unbound recording stream could read the default input device.
            invoke(Api.STREAM_UNREF, voice.stream);
            return;
        }
        // Low latency, and stay with this app instead of following a moved device to a microphone.
        if (integer(Api.RECORD, voice.stream, MemorySegment.NULL, buffer, 0x2000 | 0x200) < 0) invoke(Api.STREAM_UNREF, voice.stream);
        else voices.put(index, voice);
    }

    private void end(Voice voice) {
        integer(Api.STREAM_CLOSE, voice.stream);
        invoke(Api.STREAM_UNREF, voice.stream);
        Arrays.fill(voice.fifo, (byte)0);
    }

    @Override public int read(byte[] pcm) throws IOException {
        for (int i = 0; i < 64; i++) {
            int events = integer(Api.ITERATE, loop, 0, MemorySegment.NULL);
            if (events < 0) throw new IOException("Sound server closed");
            if (events == 0) break;
        }
        if (integer(Api.STATE, context) != 4) throw new IOException("Sound server closed");
        long now = Deck.now();
        if (now >= nextList) {
            nextList = now + (voices.isEmpty() ? 250 : 1500);
            wanted.clear();
            var operation = pointer(Api.INPUTS, context, listed, MemorySegment.NULL);
            if (operation.address() != 0) invoke(Api.OPERATION_UNREF, operation);
        }
        boolean ready = !voices.isEmpty(), late = false;
        for (var entries = voices.values().iterator(); entries.hasNext();) {
            var voice = entries.next();
            int state = integer(Api.STREAM_STATE, voice.stream);
            if (state > 2) { end(voice); entries.remove(); continue; }
            if (state == 2) drain(voice);
            ready &= voice.size >= CHUNK;
            late |= voice.size >= CHUNK * 2;
        }
        if (!ready && !late || pcm.length < CHUNK) return 0;
        int[] mix = new int[CHUNK / 2];
        for (var voice : voices.values()) {
            if (voice.size < CHUNK) continue;
            for (int i = 0; i < mix.length; i++) mix[i] += (voice.fifo[2 * i] & 255) | voice.fifo[2 * i + 1] << 8;
            voice.size -= CHUNK;
            System.arraycopy(voice.fifo, CHUNK, voice.fifo, 0, voice.size);
        }
        for (int i = 0; i < mix.length; i++) {
            int value = Math.clamp(mix[i], Short.MIN_VALUE, Short.MAX_VALUE);
            pcm[2 * i] = (byte)value;
            pcm[2 * i + 1] = (byte)(value >> 8);
        }
        return CHUNK;
    }

    private void drain(Voice voice) {
        for (int i = 0; i < 32; i++) {
            if (integer(Api.PEEK, voice.stream, out, length) < 0) return;
            long size = length.get(JAVA_LONG, 0);
            if (size <= 0) return;
            var data = out.get(ADDRESS, 0);
            if (data.address() != 0) {
                int count = (int)Math.min(size, BACKLOG);
                if (voice.size + count > BACKLOG) {
                    // After a stall only the newest sound matters.
                    int keep = BACKLOG - count;
                    System.arraycopy(voice.fifo, voice.size - keep, voice.fifo, 0, keep);
                    voice.size = keep;
                }
                MemorySegment.copy(data.reinterpret(size), JAVA_BYTE, size - count, voice.fifo, voice.size, count);
                voice.size += count;
            }
            integer(Api.DROP, voice.stream);
        }
    }

    /** Zero while no matching app has a sound stream open. */
    int streams() { return voices.size(); }

    @Override public boolean active() {
        for (var voice : voices.values()) if (integer(Api.STREAM_STATE, voice.stream) == 2) return true;
        return false;
    }

    @Override public Tap.Scope scope() { return pid == 0 ? Tap.Scope.OTHERS : Tap.Scope.APP; }

    @Override public void close() {
        voices.values().forEach(this::end);
        voices.clear();
        if (context != null && context.address() != 0) {
            invoke(Api.DISCONNECT, context);
            invoke(Api.CONTEXT_UNREF, context);
        }
        if (loop != null && loop.address() != 0) invoke(Api.LOOP_FREE, loop);
        context = loop = null;
        arena.close();
    }
}
