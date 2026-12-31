package stillwave;

import java.io.IOException;
import java.nio.file.Path;

/** The loudness outline of a whole track, measured off the game thread and kept only in memory. */
final class Peaks {
    static final int COUNT = 240;
    private static final long FULL_MS = 150_000;

    /** Values from 0 to 1. Long mixes are sampled, because their outline needs no more than that. */
    static float[] of(Path file, java.util.function.BooleanSupplier cancelled) throws IOException { return of(file, cancelled, FULL_MS); }

    static float[] of(Path file, java.util.function.BooleanSupplier cancelled, long full) throws IOException {
        var out = new float[COUNT];
        var pcm = new short[960];
        try (Pcm source = Pcm.open(file, 0)) {
            long frames = source.duration * Pcm.RATE / 1000;
            if (source.duration <= full) {
                long done = 0;
                var sums = new double[COUNT];
                var counts = new int[COUNT];
                for (int count; (count = source.pull(pcm)) > 0; done += count) {
                    if (cancelled.getAsBoolean()) return null;
                    int bucket = (int)Math.min(COUNT - 1, done * COUNT / Math.max(1, frames));
                    sums[bucket] += energy(pcm, count);
                    counts[bucket] += count;
                }
                for (int i = 0; i < COUNT; i++) out[i] = counts[i] == 0 ? 0 : (float)Math.sqrt(sums[i] / counts[i]);
                return normal(out);
            }
        }
        long duration = Audio.duration(file);
        for (int i = 0; i < COUNT; i++) {
            if (cancelled.getAsBoolean()) return null;
            double sum = 0;
            int total = 0;
            try (Pcm source = Pcm.open(file, (long)((i + .5) * duration / COUNT))) {
                for (int k = 0, count; k < 20 && (count = source.pull(pcm)) > 0; k++) { sum += energy(pcm, count); total += count; }
            }
            out[i] = total == 0 ? 0 : (float)Math.sqrt(sum / total);
        }
        return normal(out);
    }

    private static double energy(short[] pcm, int frames) {
        double sum = 0;
        for (int i = 0; i < frames * 2; i++) sum += pcm[i] * (double)pcm[i];
        return sum;
    }

    private static float[] normal(float[] values) {
        float top = 0;
        for (float value : values) top = Math.max(top, value);
        // Keep quiet passages visible without flattening the drops.
        for (int i = 0; i < values.length; i++) values[i] = top < 1 ? 0 : (float)Math.pow(values[i] / top, .8);
        return values;
    }
}
