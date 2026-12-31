package stillwave;

import java.io.*;
import java.lang.foreign.*;
import java.nio.channels.FileChannel;
import java.nio.charset.*;
import java.nio.file.*;
import java.util.*;

import static java.lang.foreign.ValueLayout.JAVA_BYTE;

/** Title, artist, album and cover from ID3v2, Vorbis comments and FLAC blocks. Reads only the part of the file that holds them. */
record Tags(String title, String artist, String album, byte[] picture) {
    static final Tags NONE = new Tags("", "", "", null);
    private static final int MAX_PICTURE = 16 << 20;
    private static final List<String> SIDECARS = List.of("cover", "folder", "album", "front", "artwork");

    /** Bytes taken by a leading ID3v2 tag. */
    static long after(MemorySegment data) {
        if (data.byteSize() < 10 || octet(data, 0) != 'I' || octet(data, 1) != 'D' || octet(data, 2) != '3') return 0;
        long size = 0;
        for (int i = 6; i < 10; i++) size = size * 128 + (octet(data, i) & 127);
        return size + 10 + ((octet(data, 5) & 16) != 0 ? 10 : 0);
    }

    private static int octet(MemorySegment data, long at) { return data.get(JAVA_BYTE, at) & 255; }

    static Tags read(Path file, boolean picture) {
        String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
        try (var channel = FileChannel.open(file); var arena = Arena.ofConfined()) {
            var data = channel.map(FileChannel.MapMode.READ_ONLY, 0, channel.size(), arena);
            if (name.endsWith(".mp3")) return id3(data, picture);
            if (name.endsWith(".flac")) return flac(data, picture);
            if (name.endsWith(".ogg")) return ogg(data, picture);
        } catch (IOException | RuntimeException unreadable) {
            // A broken tag never keeps the music itself from playing.
        }
        return NONE;
    }

    private static Tags id3(MemorySegment data, boolean picture) {
        long end = Math.min(after(data), data.byteSize());
        if (end == 0) return NONE;
        int version = octet(data, 3), flags = octet(data, 5);
        if (version < 2 || version > 4) return NONE;
        boolean old = version == 2;
        long at = 10;
        if ((flags & 64) != 0 && !old) {
            long extra = 0;
            for (int i = 0; i < 4; i++) extra = version == 4 ? extra * 128 + (octet(data, at + i) & 127) : extra * 256 + octet(data, at + i);
            at += version == 4 ? extra : extra + 4;
        }
        String title = "", artist = "", album = "";
        byte[] art = null;
        while (at + (old ? 6 : 10) < end && octet(data, at) != 0) {
            var id = new StringBuilder();
            for (int i = 0; i < (old ? 3 : 4); i++) id.append((char)octet(data, at + i));
            long size = 0;
            for (int i = old ? 3 : 4; i < (old ? 6 : 8); i++) size = version == 4 ? size * 128 + (octet(data, at + i) & 127) : size * 256 + octet(data, at + i);
            int form = old ? 0 : octet(data, at + 9);
            at += old ? 6 : 10;
            if (size <= 0 || at + size > end) break;
            String kind = id.toString();
            boolean cover = kind.equals("APIC") || kind.equals("PIC");
            boolean text = List.of("TIT2", "TT2", "TPE1", "TP1", "TALB", "TAL").contains(kind);
            if ((text && size < 65536 || cover && picture && size <= MAX_PICTURE) && (form & (version == 4 ? 12 : 192)) == 0) {
                byte[] body = data.asSlice(at, size).toArray(JAVA_BYTE);
                if (version == 4 && (form & 1) != 0) body = Arrays.copyOfRange(body, Math.min(4, body.length), body.length);
                if ((flags & 128) != 0 || version == 4 && (form & 2) != 0) body = synchronise(body);
                if (cover) {
                    byte[] found = apic(body, old);
                    // Type three is the front cover. Anything else is only a fallback.
                    if (found != null && (art == null || front(body, old))) art = found;
                } else {
                    String value = text(body, 1, body.length, body.length == 0 ? 0 : body[0]);
                    switch (kind) {
                        case "TIT2", "TT2" -> title = value;
                        case "TPE1", "TP1" -> artist = value;
                        default -> album = value;
                    }
                }
            }
            at += size;
        }
        return new Tags(title, artist, album, art);
    }

    private static byte[] synchronise(byte[] body) {
        var out = new ByteArrayOutputStream(body.length);
        for (int i = 0; i < body.length; i++) {
            out.write(body[i]);
            if (body[i] == -1 && i + 1 < body.length && body[i + 1] == 0) i++;
        }
        return out.toByteArray();
    }

    private static String text(byte[] body, int from, int to, int encoding) {
        if (from >= to) return "";
        Charset charset = switch (encoding) {
            case 1 -> StandardCharsets.UTF_16;
            case 2 -> StandardCharsets.UTF_16BE;
            case 3 -> StandardCharsets.UTF_8;
            default -> StandardCharsets.ISO_8859_1;
        };
        return clean(new String(body, from, to - from, charset));
    }

    /** One line without control characters. Several values become a comma list. */
    static String clean(String value) {
        var parts = new ArrayList<String>();
        for (String part : value.split("\0")) {
            String line = part.replaceAll("[\\p{Cntrl}\\ufeff\\u202a-\\u202e\\u00a7]+", " ").strip();
            if (!line.isEmpty()) parts.add(line);
        }
        String joined = String.join(", ", parts);
        return joined.length() > 300 ? joined.substring(0, 300) : joined;
    }

    private static int kindAt(byte[] body, boolean old) {
        if (old) return 4;
        int at = 1;
        while (at < body.length && body[at] != 0) at++;
        return at + 1;
    }

    private static boolean front(byte[] body, boolean old) {
        int at = kindAt(body, old);
        return at < body.length && body[at] == 3;
    }

    private static byte[] apic(byte[] body, boolean old) {
        int at = kindAt(body, old) + 1;
        boolean wide = body.length > 0 && (body[0] == 1 || body[0] == 2);
        while (at < body.length && !(body[at] == 0 && (!wide || at + 1 < body.length && body[at + 1] == 0))) at += wide ? 2 : 1;
        at += wide ? 2 : 1;
        return at < body.length ? Arrays.copyOfRange(body, at, body.length) : null;
    }

    private static Tags flac(MemorySegment data, boolean picture) {
        long at = after(data) + 4;
        Tags result = NONE;
        byte[] art = null;
        while (at + 4 < data.byteSize()) {
            int kind = octet(data, at), size = octet(data, at + 1) << 16 | octet(data, at + 2) << 8 | octet(data, at + 3);
            at += 4;
            if (at + size > data.byteSize()) break;
            if ((kind & 127) == 4) result = comments(data.asSlice(at, size).toArray(JAVA_BYTE), 0, picture);
            if ((kind & 127) == 6 && picture && art == null) art = block(data.asSlice(at, size).toArray(JAVA_BYTE));
            at += size;
            if ((kind & 128) != 0) break;
        }
        return new Tags(result.title, result.artist, result.album, art == null ? result.picture : art);
    }

    private static Tags ogg(MemorySegment data, boolean picture) {
        // The comment header is the second packet. Join it from as many pages as it spans.
        var packet = new ByteArrayOutputStream();
        int packets = 0;
        long at = 0;
        while (at + 27 < data.byteSize() && packets < 2 && packet.size() < MAX_PICTURE * 3 / 2) {
            if (octet(data, at) != 'O' || octet(data, at + 1) != 'g') break;
            int segments = octet(data, at + 26);
            long body = at + 27 + segments;
            for (int i = 0; i < segments && packets < 2; i++) {
                int size = octet(data, at + 27 + i);
                if (packets == 1) packet.writeBytes(data.asSlice(body, size).toArray(JAVA_BYTE));
                body += size;
                if (size < 255) packets++;
            }
            at = body;
        }
        byte[] bytes = packet.toByteArray();
        return bytes.length > 7 && bytes[0] == 3 ? comments(bytes, 7, picture) : NONE;
    }

    private static int little(byte[] data, int at) {
        return data[at] & 255 | (data[at + 1] & 255) << 8 | (data[at + 2] & 255) << 16 | (data[at + 3] & 255) << 24;
    }

    private static Tags comments(byte[] data, int at, boolean picture) {
        at += 4 + little(data, at);
        int count = little(data, at);
        at += 4;
        var values = new HashMap<String, String>();
        byte[] art = null;
        for (int i = 0; i < count && at + 4 <= data.length; i++) {
            int size = little(data, at);
            at += 4;
            if (size < 0 || at + size > data.length) break;
            int split = at;
            while (split < at + size && data[split] != '=') split++;
            String key = new String(data, at, split - at, StandardCharsets.US_ASCII).toUpperCase(Locale.ROOT);
            if (split < at + size) {
                if (key.equals("METADATA_BLOCK_PICTURE")) {
                    if (picture && art == null) art = block(Base64.getMimeDecoder().decode(new String(data, split + 1, at + size - split - 1, StandardCharsets.US_ASCII)));
                } else if (size < 4096) values.merge(key, clean(new String(data, split + 1, at + size - split - 1, StandardCharsets.UTF_8)), (a, b) -> a + ", " + b);
            }
            at += size;
        }
        return new Tags(values.getOrDefault("TITLE", ""), values.getOrDefault("ARTIST", ""), values.getOrDefault("ALBUM", ""), art);
    }

    private static byte[] block(byte[] data) {
        var in = java.nio.ByteBuffer.wrap(data);
        in.getInt();
        in.position(in.position() + 4 + in.getInt(in.position()));
        in.position(in.position() + 4 + in.getInt(in.position()) + 16);
        int size = in.getInt();
        if (size <= 0 || size > in.remaining()) return null;
        return Arrays.copyOfRange(data, in.position(), in.position() + size);
    }

    /** The picture inside the file, then one named like the track, then the folder's cover. */
    static byte[] cover(Path file) {
        byte[] inside = read(file, true).picture;
        if (inside != null) return inside;
        String name = file.getFileName().toString();
        String base = name.substring(0, Math.max(0, name.lastIndexOf('.'))).toLowerCase(Locale.ROOT);
        Path own = null, shared = null;
        int best = SIDECARS.size();
        try (var siblings = Files.newDirectoryStream(file.getParent(), "*.{jpg,jpeg,png,JPG,JPEG,PNG}")) {
            for (Path image : siblings) {
                String title = image.getFileName().toString().toLowerCase(Locale.ROOT);
                title = title.substring(0, title.lastIndexOf('.'));
                if (title.equals(base)) own = image;
                int rank = SIDECARS.indexOf(title);
                if (rank >= 0 && rank < best) { best = rank; shared = image; }
            }
            Path chosen = own == null ? shared : own;
            return chosen == null || Files.size(chosen) > MAX_PICTURE ? null : Files.readAllBytes(chosen);
        } catch (IOException | DirectoryIteratorException unreadable) {
            return null;
        }
    }
}
