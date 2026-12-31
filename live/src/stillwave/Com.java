package stillwave;

import java.io.IOException;
import java.lang.foreign.*;
import java.lang.invoke.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

import static java.lang.foreign.ValueLayout.*;

/** Windows COM and WinRT through java.lang.foreign. Objects are called by their published vtable slot. */
final class Com {
    static final int S_OK = 0, NO_INTERFACE = 0x80004002, E_POINTER = 0x80004003;
    static final Arena FOREVER = Arena.global();
    private static final Linker LINKER = Linker.nativeLinker();
    private static final Map<String, MethodHandle> handles = new ConcurrentHashMap<>();
    private static final MethodHandle CREATE_STRING = api("combase.dll", "WindowsCreateString", "PIP");
    private static final MethodHandle STRING_BUFFER = LINKER.downcallHandle(
        library("combase.dll").findOrThrow("WindowsGetStringRawBuffer"), FunctionDescriptor.of(ADDRESS, ADDRESS, ADDRESS));
    private static final MethodHandle DELETE_STRING = api("combase.dll", "WindowsDeleteString", "P");
    private static final MethodHandle FACTORY = api("combase.dll", "RoGetActivationFactory", "PPP");
    private static final MethodHandle INITIALIZE = api("combase.dll", "RoInitialize", "I");
    private static final MethodHandle UNINITIALIZE = LINKER.downcallHandle(
        library("combase.dll").findOrThrow("RoUninitialize"), FunctionDescriptor.ofVoid());
    static final MemorySegment ASYNC_INFO = guid("00000036-0000-0000-c000-000000000046");

    static final class Failure extends IOException {
        private static final long serialVersionUID = 1;
        final int code;
        Failure(String step, int code) {
            super(step + " 0x" + Integer.toHexString(code));
            this.code = code;
        }
    }

    static SymbolLookup library(String name) {
        return SymbolLookup.libraryLookup(name, FOREVER);
    }

    private static MemoryLayout[] layouts(String shape) {
        var types = new MemoryLayout[shape.length()];
        for (int i = 0; i < types.length; i++) types[i] = switch (shape.charAt(i)) {
            case 'P' -> ADDRESS;
            case 'I' -> JAVA_INT;
            case 'L' -> JAVA_LONG;
            default -> throw new IllegalArgumentException(shape);
        };
        return types;
    }

    /** A function returning HRESULT. P is a pointer, I a 32 bit and L a 64 bit integer. */
    static MethodHandle api(String dll, String name, String shape) {
        return LINKER.downcallHandle(library(dll).findOrThrow(name), FunctionDescriptor.of(JAVA_INT, layouts(shape)));
    }

    static MemorySegment stub(MethodHandle target, String shape) {
        return LINKER.upcallStub(target, FunctionDescriptor.of(JAVA_INT, layouts(shape)), FOREVER);
    }

    static MemorySegment guid(String text) {
        var id = UUID.fromString(text);
        var out = FOREVER.allocate(16, 8);
        out.set(JAVA_INT, 0, (int)(id.getMostSignificantBits() >>> 32));
        out.set(JAVA_SHORT, 4, (short)(id.getMostSignificantBits() >>> 16));
        out.set(JAVA_SHORT, 6, (short)id.getMostSignificantBits());
        for (int i = 0; i < 8; i++) out.set(JAVA_BYTE, 8 + i, (byte)(id.getLeastSignificantBits() >>> (56 - 8 * i)));
        return out;
    }

    static int invoke(MethodHandle handle, Object... args) {
        try {
            return (int)handle.invokeWithArguments(args);
        } catch (Throwable failure) {
            throw new IllegalStateException(failure);
        }
    }

    /** Raw HRESULT of one method. */
    static int raw(MemorySegment self, int slot, Object... args) {
        if (self == null || self.address() == 0) return E_POINTER;
        var vtable = self.reinterpret(8).get(ADDRESS, 0);
        if (vtable.address() == 0) return E_POINTER;
        var method = vtable.reinterpret((slot + 1) * 8L).get(ADDRESS, slot * 8L);
        if (method.address() == 0) return E_POINTER;
        var shape = new StringBuilder("P");
        for (Object arg : args) shape.append(arg instanceof Integer ? 'I' : arg instanceof Long ? 'L' : 'P');
        var handle = handles.computeIfAbsent(shape.toString(), key -> {
            var plain = LINKER.downcallHandle(FunctionDescriptor.of(JAVA_INT, layouts(key)));
            return plain.asSpreader(1, Object[].class, key.length())
                .asType(MethodType.methodType(int.class, MemorySegment.class, Object[].class));
        });
        var all = new Object[args.length + 1];
        all[0] = self;
        System.arraycopy(args, 0, all, 1, args.length);
        try {
            return (int)handle.invokeExact(method, all);
        } catch (Throwable failure) {
            throw new IllegalStateException(failure);
        }
    }

    static void call(String step, MemorySegment self, int slot, Object... args) throws Failure {
        int result = raw(self, slot, args);
        if (result < 0) throw new Failure(step, result);
    }

    /** One thread keeps one apartment for its lifetime. */
    static void enter() throws Failure {
        int result = invoke(INITIALIZE, 1);
        if (result < 0) throw new Failure("Windows runtime", result);
    }

    static void leave() {
        try { UNINITIALIZE.invokeExact(); } catch (Throwable ignored) { /* The thread is ending. */ }
    }

    /** Owns every reference taken during one piece of work. */
    static final class Scope implements AutoCloseable {
        final Arena arena = Arena.ofConfined();
        private final Deque<MemorySegment> owned = new ArrayDeque<>();
        private final Deque<MemorySegment> strings = new ArrayDeque<>();
        final MemorySegment out = arena.allocate(8, 8);

        MemorySegment own(MemorySegment object) {
            if (object.address() != 0) owned.push(object);
            return object;
        }

        /** The object returned through a final out parameter. A null pointer is a valid answer. */
        MemorySegment object(String step, MemorySegment self, int slot, Object... args) throws Failure {
            out.set(JAVA_LONG, 0, 0);
            var all = Arrays.copyOf(args, args.length + 1);
            all[args.length] = out;
            call(step, self, slot, all);
            return own(out.get(ADDRESS, 0));
        }

        MemorySegment cast(MemorySegment self, MemorySegment type) throws Failure {
            return object("Interface", self, 0, type);
        }

        int number(String step, MemorySegment self, int slot) throws Failure {
            out.set(JAVA_LONG, 0, 0);
            call(step, self, slot, out);
            return out.get(JAVA_INT, 0);
        }

        long wide(String step, MemorySegment self, int slot) throws Failure {
            out.set(JAVA_LONG, 0, 0);
            call(step, self, slot, out);
            return out.get(JAVA_LONG, 0);
        }

        boolean flag(MemorySegment self, int slot) throws Failure {
            return (number("Flag", self, slot) & 255) != 0;
        }

        String text(MemorySegment self, int slot) throws Failure {
            out.set(JAVA_LONG, 0, 0);
            call("Text", self, slot, out);
            var string = out.get(ADDRESS, 0);
            if (string.address() == 0) return "";
            strings.push(string);
            try {
                var buffer = (MemorySegment)STRING_BUFFER.invokeExact(string, out);
                int length = out.get(JAVA_INT, 0);
                return new String(buffer.reinterpret(length * 2L).toArray(JAVA_CHAR));
            } catch (Throwable failure) {
                throw new IllegalStateException(failure);
            }
        }

        MemorySegment factory(String name, MemorySegment type) throws Failure {
            var chars = arena.allocate(name.length() * 2L + 2, 2);
            MemorySegment.copy(name.toCharArray(), 0, chars, JAVA_CHAR, 0, name.length());
            int result = invoke(CREATE_STRING, chars, name.length(), out);
            if (result < 0) throw new Failure(name, result);
            var string = out.get(ADDRESS, 0);
            strings.push(string);
            result = invoke(FACTORY, string, type, out);
            if (result < 0) throw new Failure(name, result);
            return own(out.get(ADDRESS, 0));
        }

        /** Wait for an IAsyncOperation. Never on the game thread. */
        void await(MemorySegment operation, int limitMs) throws IOException {
            var info = cast(operation, ASYNC_INFO);
            long end = System.nanoTime() + limitMs * 1_000_000L;
            while (true) {
                int state = number("Wait", info, 7);
                if (state == 1) return;
                if (state != 0) throw new Failure("Request", number("Error", info, 8));
                if (System.nanoTime() > end) {
                    raw(info, 9);
                    throw new Media.Refused("The music app did not answer");
                }
                try { Thread.sleep(4); } catch (InterruptedException stop) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Stopped", stop);
                }
            }
        }

        MemorySegment result(MemorySegment operation, int limitMs) throws IOException {
            await(operation, limitMs);
            return object("Result", operation, 8);
        }

        @Override public void close() {
            while (!strings.isEmpty()) invoke(DELETE_STRING, strings.pop());
            while (!owned.isEmpty()) release(owned.pop());
            arena.close();
        }
    }

    static void release(MemorySegment object) {
        if (object != null && object.address() != 0) raw(object, 2);
    }

    static void keep(MemorySegment object) {
        if (object != null && object.address() != 0) raw(object, 1);
    }
}
