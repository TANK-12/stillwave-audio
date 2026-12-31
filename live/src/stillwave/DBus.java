package stillwave;

import java.io.*;
import java.net.*;
import java.nio.*;
import java.nio.channels.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/** The small part of the D-Bus protocol a media remote needs. One thread, one call at a time, always with a time limit. */
final class DBus implements AutoCloseable {
    record Path(String value) {}
    record Variant(String type, Object value) {}
    static final class Refused extends IOException {
        private static final long serialVersionUID = 1;
        Refused(String message) { super(message); }
    }

    private static final int MAX = 8 << 20;
    private final SocketChannel channel;
    private final Selector selector = Selector.open();
    private ByteBuffer input = ByteBuffer.allocate(1 << 16).order(ByteOrder.LITTLE_ENDIAN);
    private int serial;

    DBus(String address) throws IOException {
        channel = SocketChannel.open(StandardProtocolFamily.UNIX);
        try {
            channel.connect(UnixDomainSocketAddress.of(socket(address)));
            channel.configureBlocking(false);
            channel.register(selector, SelectionKey.OP_READ);
            Object user = null;
            try { user = Files.getAttribute(java.nio.file.Path.of("/proc/self"), "unix:uid"); }
            catch (IOException | UnsupportedOperationException elsewhere) { /* The server may still know the socket's owner. */ }
            String id = user == null ? "" : " " + HexFormat.of().formatHex(user.toString().getBytes(StandardCharsets.US_ASCII));
            write(ByteBuffer.wrap(("\0AUTH EXTERNAL" + id + "\r\n").getBytes(StandardCharsets.US_ASCII)));
            long end = System.nanoTime() + 2_000_000_000L;
            var line = new StringBuilder();
            input.limit(0);
            while (line.indexOf("\r\n") < 0) {
                fill(1, end);
                while (input.hasRemaining() && line.indexOf("\r\n") < 0) line.append((char)input.get());
                if (line.length() > 512) throw new IOException("Unexpected bus greeting");
            }
            if (!line.toString().startsWith("OK")) throw new IOException("The session bus refused the player");
            write(ByteBuffer.wrap("BEGIN\r\n".getBytes(StandardCharsets.US_ASCII)));
            call("org.freedesktop.DBus", "/org/freedesktop/DBus", "org.freedesktop.DBus", "Hello", 2000);
        } catch (IOException | RuntimeException failure) {
            close();
            throw failure;
        }
    }

    static String socket(String address) throws IOException {
        for (String option : (address == null ? "" : address).split(";")) {
            if (!option.startsWith("unix:")) continue;
            for (String pair : option.substring(5).split(","))
                if (pair.startsWith("path=")) return URLDecoder.decode(pair.substring(5).replace("+", "%2B"), StandardCharsets.UTF_8);
        }
        throw new IOException("No session bus here");
    }

    private void write(ByteBuffer data) throws IOException {
        long end = System.nanoTime() + 1_000_000_000L;
        while (data.hasRemaining()) {
            if (channel.write(data) == 0) {
                if (System.nanoTime() > end) throw new IOException("The session bus is busy");
                Thread.yield();
            }
        }
    }

    /** Make at least the given number of bytes readable. */
    private void fill(int wanted, long end) throws IOException {
        if (input.remaining() >= wanted) return;
        if (wanted > MAX) throw new IOException("Bus message too large");
        if (input.capacity() - input.position() < wanted) {
            var next = input.capacity() < wanted ? ByteBuffer.allocate(Math.max(wanted, input.capacity() * 2)).order(ByteOrder.LITTLE_ENDIAN) : input;
            if (next == input) input.compact(); else next.put(input);
            input = next.flip();
        }
        while (input.remaining() < wanted) {
            long left = (end - System.nanoTime()) / 1_000_000;
            if (left <= 0) throw new SocketTimeoutException("No answer in time");
            selector.selectedKeys().clear();
            selector.select(left);
            int position = input.position();
            input.position(input.limit()).limit(input.capacity());
            int count;
            try {
                count = channel.read(input);
            } finally {
                input.limit(input.position()).position(position);
            }
            if (count < 0) throw new EOFException("The session bus closed");
        }
    }

    private static void pad(ByteArrayOutputStream out, int size) { while (out.size() % size != 0) out.write(0); }

    private static void integer(ByteArrayOutputStream out, long value, int size) {
        pad(out, size);
        for (int i = 0; i < size; i++) out.write((int)(value >>> (8 * i)));
    }

    private static void string(ByteArrayOutputStream out, String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        integer(out, bytes.length, 4);
        out.writeBytes(bytes);
        out.write(0);
    }

    private static void field(ByteArrayOutputStream out, int code, String type, String value) {
        pad(out, 8);
        out.write(code);
        out.write(1);
        out.write(type.charAt(0));
        out.write(0);
        if (type.equals("g")) {
            out.write(value.length());
            out.writeBytes(value.getBytes(StandardCharsets.US_ASCII));
            out.write(0);
        } else string(out, value);
    }

    /** Arguments are strings, paths and signed 64 bit integers. Returns every value of the reply. */
    List<Object> call(String target, String path, String type, String member, int limitMs, Object... args) throws IOException {
        var body = new ByteArrayOutputStream();
        var signature = new StringBuilder();
        for (Object arg : args) switch (arg) {
            case Long value -> { signature.append('x'); integer(body, value, 8); }
            case Path value -> { signature.append('o'); string(body, value.value()); }
            default -> { signature.append('s'); string(body, arg.toString()); }
        }
        var fields = new ByteArrayOutputStream();
        field(fields, 1, "o", path);
        field(fields, 2, "s", type);
        field(fields, 3, "s", member);
        field(fields, 6, "s", target);
        if (!signature.isEmpty()) field(fields, 8, "g", signature.toString());
        var message = new ByteArrayOutputStream();
        int id = ++serial;
        // Little endian, method call, never start a program just to ask, protocol 1.
        message.writeBytes(new byte[]{'l', 1, 2, 1});
        integer(message, body.size(), 4);
        integer(message, id, 4);
        integer(message, fields.size(), 4);
        message.writeBytes(fields.toByteArray());
        pad(message, 8);
        message.writeBytes(body.toByteArray());
        write(ByteBuffer.wrap(message.toByteArray()));
        long end = System.nanoTime() + limitMs * 1_000_000L;
        while (true) {
            var reply = message(end);
            if (reply.answers != id) continue;
            if (reply.kind == 3) throw new Refused(reply.values.isEmpty() ? reply.error : String.valueOf(reply.values.getFirst()));
            return reply.values;
        }
    }

    private static final class Message {
        int kind;
        long answers;
        String error = "", signature = "";
        List<Object> values = List.of();
    }

    private Message message(long end) throws IOException {
        fill(16, end);
        int start = input.position();
        if (input.get(start) != 'l' && input.get(start) != 'B') throw new IOException("Unreadable bus message");
        input.order(input.get(start) == 'l' ? ByteOrder.LITTLE_ENDIAN : ByteOrder.BIG_ENDIAN);
        long body = input.getInt(start + 4) & 0xffffffffL, fields = input.getInt(start + 12) & 0xffffffffL;
        long size = (16 + fields + 7 & ~7L) + body;
        if (size > MAX) throw new IOException("Bus message too large");
        fill((int)size, end);
        // fill() may have moved the bytes, but the order must survive a new buffer.
        start = input.position();
        input.order(input.get(start) == 'l' ? ByteOrder.LITTLE_ENDIAN : ByteOrder.BIG_ENDIAN);
        var data = input.slice(start, (int)size).order(input.order());
        input.position(start + (int)size);
        var message = new Message();
        message.kind = data.get(1);
        try {
            data.position(12);
            for (Object entry : (List<?>)new Reader(data).value("a(yv)")) {
                var pair = (List<?>)entry;
                Object value = ((Variant)pair.get(1)).value();
                switch ((Byte)pair.get(0)) {
                    case 4 -> message.error = value.toString();
                    case 5 -> message.answers = ((Number)value).longValue();
                    case 8 -> message.signature = value.toString();
                    default -> { }
                }
            }
            if (message.kind == 2 || message.kind == 3) {
                data.position((int)(size - body));
                message.values = new Reader(data.slice().order(data.order())).all(message.signature);
            }
        } catch (BufferUnderflowException | IndexOutOfBoundsException | IllegalArgumentException | ClassCastException broken) {
            throw new IOException("Unreadable bus message", broken);
        }
        return message;
    }

    private static final class Reader {
        private final ByteBuffer data;
        private int depth;
        Reader(ByteBuffer data) { this.data = data; }

        private void align(int size) {
            int extra = data.position() % size;
            if (extra != 0) data.position(data.position() + size - extra);
        }

        /** Length of the first complete type. */
        static int span(String type) {
            char first = type.charAt(0);
            if (first == 'a') return 1 + span(type.substring(1));
            if (first != '(' && first != '{') return 1;
            int level = 0;
            for (int i = 0; i < type.length(); i++) {
                char c = type.charAt(i);
                if (c == '(' || c == '{') level++;
                if ((c == ')' || c == '}') && --level == 0) return i + 1;
            }
            throw new IllegalArgumentException(type);
        }

        List<Object> all(String signature) {
            var values = new ArrayList<Object>();
            while (!signature.isEmpty()) {
                int size = span(signature);
                values.add(value(signature.substring(0, size)));
                signature = signature.substring(size);
            }
            return values;
        }

        private String text(int length) {
            byte[] bytes = new byte[Math.min(length, data.remaining())];
            if (bytes.length != length) throw new BufferUnderflowException();
            data.get(bytes);
            data.get();
            return new String(bytes, StandardCharsets.UTF_8);
        }

        Object value(String type) {
            if (++depth > 24) throw new IllegalArgumentException("Too deep");
            try {
                return switch (type.charAt(0)) {
                    case 'y' -> data.get();
                    case 'b' -> { align(4); yield data.getInt() != 0; }
                    case 'n' -> { align(2); yield (long)data.getShort(); }
                    case 'q' -> { align(2); yield data.getShort() & 0xffffL; }
                    case 'i', 'h' -> { align(4); yield (long)data.getInt(); }
                    case 'u' -> { align(4); yield data.getInt() & 0xffffffffL; }
                    case 'x', 't' -> { align(8); yield data.getLong(); }
                    case 'd' -> { align(8); yield data.getDouble(); }
                    case 's' -> { align(4); yield text(data.getInt()); }
                    case 'o' -> { align(4); yield new Path(text(data.getInt())); }
                    case 'g' -> text(data.get() & 255);
                    case 'v' -> { String inner = text(data.get() & 255); yield new Variant(inner, value(inner)); }
                    case '(' , '{' -> { align(8); yield all(type.substring(1, type.length() - 1)); }
                    case 'a' -> array(type.substring(1));
                    default -> throw new IllegalArgumentException(type);
                };
            } finally {
                depth--;
            }
        }

        private Object array(String type) {
            align(4);
            int size = data.getInt();
            align(switch (type.charAt(0)) {
                case 'x', 't', 'd', '(', '{' -> 8;
                case 'y', 'g', 'v' -> 1;
                case 'n', 'q' -> 2;
                default -> 4;
            });
            int end = data.position() + size;
            if (size < 0 || end > data.limit()) throw new BufferUnderflowException();
            if (type.charAt(0) == '{') {
                var map = new LinkedHashMap<Object, Object>();
                while (data.position() < end) {
                    var pair = (List<?>)value(type);
                    map.put(pair.get(0), pair.get(1) instanceof Variant variant ? variant.value() : pair.get(1));
                }
                return map;
            }
            var list = new ArrayList<Object>();
            while (data.position() < end) list.add(value(type));
            return list;
        }
    }

    @Override public void close() {
        try { selector.close(); } catch (IOException ignored) { /* Nothing is left to save. */ }
        try { channel.close(); } catch (IOException ignored) { /* Same. */ }
    }
}
