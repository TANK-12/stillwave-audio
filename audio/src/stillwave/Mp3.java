package stillwave;

import javazoom.jl.decoder.Bitstream;
import javazoom.jl.decoder.Decoder;
import javazoom.jl.decoder.Header;
import javazoom.jl.decoder.JavaLayerException;
import javazoom.jl.decoder.SampleBuffer;

import java.io.IOException;
import java.io.InputStream;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;

/** Sparse byte offsets let the decoder seek accurately even in long variable-rate mixes. */
final class Mp3 extends Pcm {
    private static final int STRIDE = 64;
    private static final int[] RATES = {44100, 48000, 32000};
    private static final int[] MPEG1 = {0,32,40,48,56,64,80,96,112,128,160,192,224,256,320,0};
    private static final int[] MPEG2 = {0,8,16,24,32,40,48,56,64,80,96,112,128,144,160,0};
    private static final ValueLayout.OfInt WORD =
            ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.BIG_ENDIAN);

    private record FileKey(Path file, long size, FileTime changed) {}
    private static final Map<FileKey, Index> CACHE = new LinkedHashMap<>();
    record Index(int rate, int samplesPerFrame, long samples, int lead, long[] offsets) {
        long millis() { return samples * 1000 / rate; }
    }

    static Index index(Path path) throws IOException {
        var attr = Files.readAttributes(path, BasicFileAttributes.class);
        FileKey key = new FileKey(path, attr.size(), attr.lastModifiedTime());
        synchronized (CACHE) {
            Index known = CACHE.get(key);
            if (known != null) return known;
        }
        if (!attr.isRegularFile() || key.size < 10) throw new IOException("Invalid MP3");
        Index result;
        try (FileChannel file = FileChannel.open(path); Arena arena = Arena.ofConfined()) {
            result = scan(file.map(FileChannel.MapMode.READ_ONLY, 0, key.size, arena));
        }
        synchronized (CACHE) {
            if (CACHE.size() >= 96) CACHE.remove(CACHE.keySet().iterator().next());
            CACHE.put(key, result);
        }
        return result;
    }

    private static Index scan(MemorySegment data) throws IOException {
        long offset = 0;
        if ((data.get(WORD, 0) >>> 8) == 0x494433) {
            // ID3v2 uses four seven-bit digits. Skip artwork without loading it into the decoder.
            for (int i = 6; i < 10; i++) offset = offset * 128 + (data.get(ValueLayout.JAVA_BYTE, i) & 127);
            offset += 10;
        }
        int frame = 0, rate = 0, samples = 0, lead = 0, tail = 0;
        long[] offsets = new long[128];
        long limit = Math.min(offset + 65536, data.byteSize() - 4);
        while (offset + 4 <= data.byteSize()) {
            int header = data.get(WORD, offset);
            int version = (header >>> 19) & 3;
            int frequency = (header >>> 10) & 3;
            int kbps = (version == 3 ? MPEG1 : MPEG2)[(header >>> 12) & 15];
            if ((header & 0xffe60000) != 0xffe20000 || version == 1 || frequency == 3 || kbps == 0) {
                if (frame != 0 || ++offset > limit) break;
                continue;
            }
            int hz = RATES[frequency] >> (version == 3 ? 0 : version == 2 ? 1 : 2);
            int length = (version == 3 ? 144000 : 72000) * kbps / hz + ((header >>> 9) & 1);
            if (frame == 0) {
                if (offset + length + 4 > data.byteSize()
                        || (data.get(WORD, offset + length) & 0xfffe0c00) != (header & 0xfffe0c00)) {
                    if (++offset > limit) break;
                    continue;
                }
                rate = hz;
                samples = version == 3 ? 1152 : 576;
                boolean mono = ((header >>> 6) & 3) == 3;
                long tag = offset + (version == 3 ? (mono ? 21 : 36) : (mono ? 13 : 21));
                int kind = data.get(WORD, tag);
                if (kind == 0x58696e67 || kind == 0x496e666f) { // Xing or Info
                    lead = samples;
                    int flags = data.get(WORD, tag + 4);
                    long encoder = tag + 8 + Integer.bitCount(flags & 11) * 4L + ((flags & 4) == 0 ? 0 : 100);
                    if (encoder + 24 <= offset + length) {
                        int codec = data.get(WORD, encoder);
                        if (codec == 0x4c414d45 || codec == 0x4c617663 || codec == 0x4c617666) {
                            int trim = data.get(WORD, encoder + 20) & 0xffffff;
                            // Encoder delay and the Layer III synthesis filter both precede sample zero.
                            lead += (trim >>> 12) + 529;
                            tail = Math.max(0, (trim & 4095) - 529);
                        }
                    }
                }
            }
            if (hz != rate || offset + length > data.byteSize()) break;
            if (frame % STRIDE == 0) {
                int entry = frame / STRIDE;
                if (entry == offsets.length) offsets = Arrays.copyOf(offsets, entry * 2);
                offsets[entry] = offset;
            }
            offset += length;
            frame++;
        }
        long total = (long) frame * samples - lead - tail;
        if (total <= 0) throw new IOException("No playable MP3 frames");
        return new Index(rate, samples, total, lead, offsets);
    }

    private final InputStream input;
    private final Bitstream bits;
    private final Decoder decoder = new Decoder();
    private final int frameSize;
    private long skip;
    private long remaining;

    Mp3(Path path, long ms) throws IOException {
        Index index = index(path);
        rate = index.rate;
        duration = index.millis();
        frameSize = index.samplesPerFrame;
        long start = Math.min(ms, index.millis()) * rate / 1000;
        remaining = index.samples - start;
        long target = start + index.lead;
        // Prime the bit reservoir and synthesis filter before the requested sample.
        int block = Math.max(0, (int) (target / frameSize / STRIDE) - 1);
        skip = target - (long) block * STRIDE * frameSize;
        input = Files.newInputStream(path);
        try {
            input.skipNBytes(index.offsets[block]);
            bits = new Bitstream(input);
        } catch (IOException | RuntimeException failure) {
            input.close();
            throw failure;
        }
    }

    @Override
    int read(short[] stereo) throws IOException {
        try {
            while (remaining > 0) {
                Header header = bits.readFrame();
                if (header == null) break;
                SampleBuffer pcm = (SampleBuffer) decoder.decodeFrame(header, bits);
                bits.closeFrame();
                if (skip >= frameSize) {
                    skip -= frameSize;
                    continue;
                }
                int channels = pcm.getChannelCount();
                int start = (int) skip;
                skip = 0;
                int count = (int) Math.min(remaining, pcm.getBufferLength() / channels - start);
                if (count <= 0) continue;
                short[] samples = pcm.getBuffer();
                for (int i = 0; i < count; i++) {
                    int first = (start + i) * channels;
                    stereo[2 * i] = samples[first];
                    stereo[2 * i + 1] = samples[first + channels - 1];
                }
                remaining -= count;
                return count;
            }
            return 0;
        } catch (JavaLayerException | IndexOutOfBoundsException failure) {
            throw new IOException("Damaged MP3 frame", failure);
        }
    }

    @Override
    public void close() throws IOException {
        input.close();
    }
}
