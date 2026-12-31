package stillwave;

import java.io.IOException;
import java.lang.foreign.*;
import java.nio.channels.FileChannel;
import java.nio.file.Path;

import static java.lang.foreign.ValueLayout.JAVA_BYTE;

/** FLAC as described by RFC 9639, straight to the shared 16 bit bus. Mono, stereo, or the front pair of more channels. */
final class Flac extends Pcm {
    private static final int[] BLOCKS = {0, 192, 576, 1152, 2304, 4608, 0, 0, 256, 512, 1024, 2048, 4096, 8192, 16384, 32768};
    private static final int[] RATES = {0, 88200, 176400, 192000, 8000, 16000, 22050, 24000, 32000, 44100, 48000, 96000};
    private static final int[] DEPTHS = {0, 8, 12, 0, 16, 20, 24, 32};
    private static final int[][] FIXED = {{}, {1}, {2, -1}, {3, -3, 1}, {4, -6, 4, -1}};

    private record Frame(int size, int channels, int assignment, int depth, long sample, int header) {}

    private final Arena arena = Arena.ofShared();
    private final MemorySegment data;
    private final long audio, total;
    private final int maxBlock, depth, channels;
    private final long[][] samples;
    private long at, position;
    private int ready, used, skip;
    // Bit reader
    private long offset, cache;
    private int bits;

    Flac(Path path, long ms) throws IOException {
        try {
            try (var file = FileChannel.open(path)) {
                if (file.size() < 42) throw new IOException("Invalid FLAC");
                data = file.map(FileChannel.MapMode.READ_ONLY, 0, file.size(), arena);
            }
            long next = Tags.after(data);
            if (word(next) != 0x664c6143) throw new IOException("Expected FLAC");
            next += 4;
            long info = -1;
            while (true) {
                int kind = octet(next), size = word(next) & 0xffffff;
                if ((kind & 127) == 0 && size >= 34) info = next + 4;
                next += 4L + size;
                if (next >= data.byteSize()) throw new IOException("Damaged FLAC");
                if ((kind & 128) != 0) break;
            }
            if (info < 0) throw new IOException("Damaged FLAC");
            audio = next;
            maxBlock = octet(info + 2) << 8 | octet(info + 3);
            int packed = word(info + 10);
            rate = packed >>> 12;
            channels = (packed >>> 9 & 7) + 1;
            depth = (packed >>> 4 & 31) + 1;
            total = (long)(packed & 15) << 32 | word(info + 14) & 0xffffffffL;
            if (rate <= 0 || rate > 384_000 || total <= 0 || maxBlock < 16 || depth < 4) throw new IOException("Unsupported FLAC stream");
            duration = total * 1000 / rate;
            samples = new long[channels][maxBlock];
            at = audio;
            if (ms > 0) seek(Math.min(ms, duration) * rate / 1000);
        } catch (IOException | RuntimeException failure) {
            arena.close();
            throw failure instanceof IOException known ? known : new IOException("Damaged FLAC", failure);
        }
    }

    private int octet(long index) { return data.get(JAVA_BYTE, index) & 255; }
    private int word(long index) { return octet(index) << 24 | octet(index + 1) << 16 | octet(index + 2) << 8 | octet(index + 3); }

    /** A frame header is accepted only with a matching checksum. */
    private Frame header(long start) {
        if (start + 6 > data.byteSize() || octet(start) != 0xff || (octet(start + 1) & 0xfe) != 0xf8) return null;
        int block = octet(start + 2) >> 4, frequency = octet(start + 2) & 15;
        int assignment = octet(start + 3) >> 4, size = octet(start + 3) >> 1 & 7;
        if (block == 0 || frequency == 15 || assignment > 10 || size == 3 || (octet(start + 3) & 1) != 0) return null;
        long next = start + 4;
        int first = octet(next++);
        long number = first;
        if (first >= 0x80) {
            int extra = Integer.numberOfLeadingZeros(~(first << 24)) - 1;
            if (extra < 1 || extra > 6 || next + extra >= data.byteSize()) return null;
            number = first & 0x3f >> extra;
            for (int i = 0; i < extra; i++) {
                int part = octet(next++);
                if ((part & 0xc0) != 0x80) return null;
                number = number << 6 | part & 63;
            }
        }
        // A constant mono frame can be only eleven bytes including checksums.
        int blockBytes = block == 6 ? 1 : block == 7 ? 2 : 0;
        int rateBytes = frequency == 12 ? 1 : frequency >= 13 ? 2 : 0;
        if (next + blockBytes + rateBytes >= data.byteSize()) return null;
        int count = BLOCKS[block];
        if (block == 6) count = octet(next++) + 1;
        else if (block == 7) { count = (octet(next) << 8 | octet(next + 1)) + 1; next += 2; }
        next += rateBytes;
        int check = 0;
        for (long i = start; i < next; i++) {
            check ^= octet(i);
            for (int k = 0; k < 8; k++) check = check << 1 ^ ((check & 128) != 0 ? 0x107 : 0);
        }
        if ((check & 255) != octet(next) || count > maxBlock) return null;
        int wide = assignment < 8 ? assignment + 1 : 2;
        if (wide != channels || frequency > 0 && frequency < 12 && RATES[frequency] != rate) return null;
        boolean variable = (octet(start + 1) & 1) != 0;
        return new Frame(count, wide, assignment, size == 0 ? depth : DEPTHS[size], variable ? number : number * maxBlock, (int)(next + 1 - start));
    }

    private long find(long from, long limit) {
        for (long i = from; i < Math.min(limit, data.byteSize() - 5); i++)
            if (octet(i) == 0xff && header(i) != null) return i;
        return -1;
    }

    private void seek(long target) throws IOException {
        long low = audio, high = data.byteSize();
        while (high - low > 65536) {
            long middle = low + (high - low) / 2, frame = find(middle, high);
            if (frame < 0 || header(frame).sample > target) high = middle;
            else low = frame;
        }
        at = low;
        while (true) {
            var frame = header(at);
            if (frame == null) {
                at = find(at + 1, data.byteSize());
                if (at < 0) throw new IOException("Damaged FLAC");
                continue;
            }
            if (target < frame.sample + frame.size) { skip = (int)Math.max(0, target - frame.sample); position = Math.max(target, frame.sample); return; }
            long next = find(at + frame.header, data.byteSize());
            if (next < 0) { skip = 0; position = total; at = data.byteSize(); return; }
            at = next;
        }
    }

    private void start(long byteOffset) { offset = byteOffset; cache = 0; bits = 0; }

    private void fill() {
        while (bits <= 56) {
            cache |= (long)(offset < data.byteSize() ? octet(offset) : 0) << 56 - bits;
            if (offset++ > data.byteSize() + 16) throw new IndexOutOfBoundsException();
            bits += 8;
        }
    }

    private int take(int count) {
        if (count == 0) return 0;
        if (bits < count) fill();
        int value = (int)(cache >>> 64 - count);
        cache <<= count;
        bits -= count;
        return value;
    }

    private long signed(int count) {
        long value = count > 32 ? (long)take(count - 32) << 32 | take(32) & 0xffffffffL : take(count) & 0xffffffffL;
        return value << 64 - count >> 64 - count;
    }

    private int unary() {
        int zeros = 0;
        while (true) {
            if (bits == 0) fill();
            int run = Math.min(bits, Long.numberOfLeadingZeros(cache));
            zeros += run;
            if (run < bits) {
                cache = run == 63 ? 0 : cache << run + 1;
                bits -= run + 1;
                return zeros;
            }
            cache = 0;
            bits = 0;
        }
    }

    private void subframe(long[] out, int size, int width) throws IOException {
        if (take(1) != 0) throw new IOException("Damaged FLAC frame");
        int kind = take(6), wasted = take(1) == 0 ? 0 : unary() + 1;
        width -= wasted;
        if (width <= 0) throw new IOException("Damaged FLAC frame");
        if (kind == 0) java.util.Arrays.fill(out, 0, size, signed(width));
        else if (kind == 1) for (int i = 0; i < size; i++) out[i] = signed(width);
        else if (kind >= 8 && kind <= 12 || kind >= 32) {
            int order = kind >= 32 ? kind - 31 : kind - 8, shift = 0;
            if (order > size) throw new IOException("Damaged FLAC frame");
            for (int i = 0; i < order; i++) out[i] = signed(width);
            int[] weights;
            if (kind >= 32) {
                int precision = take(4) + 1;
                shift = (int)signed(5);
                if (precision == 16 || shift < 0) throw new IOException("Damaged FLAC frame");
                weights = new int[order];
                for (int i = 0; i < order; i++) weights[i] = (int)signed(precision);
            } else weights = FIXED[order];
            residual(out, size, order);
            for (int i = order; i < size; i++) {
                long sum = 0;
                for (int k = 0; k < order; k++) sum += weights[k] * out[i - 1 - k];
                out[i] += sum >> shift;
            }
        } else throw new IOException("Damaged FLAC frame");
        if (wasted > 0) for (int i = 0; i < size; i++) out[i] <<= wasted;
    }

    private void residual(long[] out, int size, int order) throws IOException {
        int method = take(2), parts = take(4), field = method == 0 ? 4 : 5;
        if (method > 1 || (size >> parts) << parts != size || size >> parts < order) throw new IOException("Damaged FLAC frame");
        int i = order;
        for (int part = 0; part < 1 << parts; part++) {
            int end = (part + 1) * (size >> parts), rice = take(field);
            if (rice == (1 << field) - 1) {
                int raw = take(5);
                for (; i < end; i++) out[i] = raw == 0 ? 0 : signed(raw);
            } else for (; i < end; i++) {
                long value = (long)unary() << rice | take(rice) & 0xffffffffL;
                out[i] = value >>> 1 ^ -(value & 1);
            }
        }
    }

    private boolean decode() throws IOException {
        while (position < total && at < data.byteSize()) {
            var frame = header(at);
            if (frame == null) {
                // Step over damage or a trailing tag.
                at = find(at + 1, data.byteSize());
                if (at < 0) return false;
                continue;
            }
            try {
                start(at + frame.header);
                for (int channel = 0; channel < frame.channels; channel++) {
                    int side = frame.assignment == 8 || frame.assignment == 10 ? 1 : frame.assignment == 9 ? 0 : -1;
                    subframe(samples[channel], frame.size, frame.depth + (channel == side ? 1 : 0));
                }
                at = offset - bits / 8 + 2;
            } catch (IndexOutOfBoundsException damaged) {
                throw new IOException("Damaged FLAC frame", damaged);
            }
            long[] a = samples[0], b = samples[Math.min(1, channels - 1)];
            for (int i = 0; i < frame.size; i++) {
                switch (frame.assignment) {
                    case 8 -> b[i] = a[i] - b[i];
                    case 9 -> a[i] += b[i];
                    case 10 -> {
                        long middle = a[i] * 2 + (b[i] & 1);
                        a[i] = middle + b[i] >> 1;
                        b[i] = middle - b[i] >> 1;
                    }
                    default -> { }
                }
            }
            // Bring any depth to 16 bit once, in place.
            int shift = frame.depth - 16;
            for (long[] channel : a == b ? new long[][]{a} : new long[][]{a, b})
                for (int i = 0; i < frame.size; i++) channel[i] = Math.clamp(shift > 0 ? channel[i] + (1L << shift - 1) >> shift
                    : channel[i] << -shift, Short.MIN_VALUE, Short.MAX_VALUE);
            used = Math.min(skip, frame.size);
            skip = 0;
            ready = frame.size;
            if (used < ready) return true;
        }
        return false;
    }

    @Override int read(short[] target) throws IOException {
        if (used == ready && !decode()) return 0;
        int count = (int)Math.min(Math.min(target.length / 2, ready - used), total - position);
        if (count <= 0) return 0;
        long[] a = samples[0], b = samples[Math.min(1, channels - 1)];
        for (int i = 0; i < count; i++) {
            target[2 * i] = (short)a[used + i];
            target[2 * i + 1] = (short)b[used + i];
        }
        used += count;
        position += count;
        return count;
    }

    @Override public void close() { arena.close(); }
}
