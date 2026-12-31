package stillwave;

import org.lwjgl.stb.STBVorbisInfo;
import static org.lwjgl.stb.STBVorbis.*;

import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioInputStream;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.UnsupportedAudioFileException;
import java.io.Closeable;
import java.io.IOException;
import java.lang.foreign.Arena;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.util.Locale;

/** Stream stereo sample pairs into a fixed 48 kHz bus, including during a rate-changing crossfade. */
abstract class Pcm implements Closeable {
    static final int RATE = 48000;
    int rate;
    long duration;
    private final short[] block = new short[2304];
    private int index, count, phase;
    private int left, right;
    private boolean primed;

    static Pcm open(Path file, long ms) throws IOException {
        String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
        if (name.endsWith(".mp3")) return new Mp3(file, ms);
        if (name.endsWith(".ogg")) return new Vorbis(file, ms);
        if (name.endsWith(".wav")) return new Wave(file, ms);
        if (name.endsWith(".flac")) return new Flac(file, ms);
        throw new IOException("Choose MP3, Ogg Vorbis, FLAC or WAV");
    }

    abstract int read(short[] target) throws IOException;

    private boolean ready() throws IOException {
        if (index == count) {
            count = read(block);
            index = 0;
        }
        return count > 0;
    }

    int pull(short[] output) throws IOException {
        int written = 0;
        while (written < output.length) {
            while (!primed || phase >= RATE) {
                if (!ready()) return written / 2;
                left = block[2 * index];
                right = block[2 * index++ + 1];
                if (primed) phase -= RATE;
                primed = true;
            }
            if (phase == 0 || !ready()) {
                output[written++] = (short) left;
                output[written++] = (short) right;
            } else {
                float mix = phase / (float) RATE;
                output[written++] = (short) (left + mix * (block[2 * index] - left));
                output[written++] = (short) (right + mix * (block[2 * index + 1] - right));
            }
            phase += rate;
        }
        return written / 2;
    }

    private static final class Vorbis extends Pcm {
        private final Arena arena = Arena.ofConfined();
        private long handle;

        Vorbis(Path path, long ms) throws IOException {
            // Map compressed pages rather than passing Windows paths through the C filename API.
            try (FileChannel file = FileChannel.open(path); var info = STBVorbisInfo.malloc()) {
                long size = file.size();
                if (size == 0 || size > Integer.MAX_VALUE) throw new IOException("Invalid Ogg size");
                ByteBuffer mapped = file.map(FileChannel.MapMode.READ_ONLY, 0, size, arena).asByteBuffer();
                handle = stb_vorbis_open_memory(mapped, new int[1], null);
                if (handle == 0) throw new IOException("Expected Ogg Vorbis");
                rate = stb_vorbis_get_info(handle, info).sample_rate();
                int samples = stb_vorbis_stream_length_in_samples(handle);
                if (rate <= 0 || samples <= 0) throw new IOException("Invalid Vorbis stream");
                duration = samples * 1000L / rate;
                if (ms > 0 && !stb_vorbis_seek(handle, (int) (Math.min(ms, duration) * rate / 1000))) {
                    throw new IOException("Vorbis seek failed");
                }
            } catch (IOException | RuntimeException | LinkageError failure) {
                close();
                throw failure;
            }
        }

        @Override int read(short[] target) {
            return stb_vorbis_get_samples_short_interleaved(handle, 2, target);
        }

        @Override public void close() {
            if (handle != 0) stb_vorbis_close(handle);
            arena.close();
        }
    }

    private static final class Wave extends Pcm {
        private final AudioInputStream stream;
        private final byte[] bytes = new byte[4608];

        Wave(Path path, long ms) throws IOException {
            AudioInputStream raw;
            try {
                raw = AudioSystem.getAudioInputStream(path.toFile());
            } catch (UnsupportedAudioFileException failure) {
                throw new IOException("Unsupported WAV", failure);
            }
            try {
                AudioFormat format = raw.getFormat();
                rate = Math.round(format.getSampleRate());
                long frames = raw.getFrameLength();
                if (frames <= 0 || rate <= 0 || format.getChannels() > 2) {
                    throw new IOException("Expected mono or stereo WAV");
                }
                duration = frames * 1000 / rate;
                stream = AudioSystem.getAudioInputStream(
                        new AudioFormat(rate, 16, format.getChannels(), true, false), raw);
                stream.skipNBytes(Math.min(ms, duration) * rate / 1000 * stream.getFormat().getFrameSize());
            } catch (IllegalArgumentException | IOException failure) {
                raw.close();
                throw new IOException("Cannot decode WAV", failure);
            }
        }

        @Override int read(short[] target) throws IOException {
            int stride = stream.getFormat().getFrameSize();
            int length = stream.read(bytes, 0, target.length / 2 * stride);
            if (length <= 0) return 0;
            for (int offset = 0; offset < length; offset += stride) {
                int last = offset + stride - 2;
                int out = 2 * (offset / stride);
                target[out] = (short) ((bytes[offset] & 255) | (bytes[offset + 1] << 8));
                target[out + 1] = (short) ((bytes[last] & 255) | (bytes[last + 1] << 8));
            }
            return length / stride;
        }

        @Override public void close() throws IOException {
            stream.close();
        }
    }
}
