package stillwave;

import java.util.Arrays;

/** Sixteen bars, bass in the middle, left ear on the left. It shows the numbers the world reads, quiet parts lifted a little. */
final class Meter {
    private final float[] level = new float[16], peak = new float[16];
    private final long[] held = new long[16];
    private long last;

    private void step() {
        long now = System.nanoTime();
        if (now - last < 1_000_000) return;
        float seconds = Math.clamp((now - last) * 1e-9f, 0, .1f);
        last = now;
        double[] heard = Levels.stereoSnapshot();
        for (int i = 0; i < 16; i++) {
            float target = (float)(i < 8 ? heard[7 - i] : heard[i]);
            level[i] += (target - level[i]) * (1 - (float)Math.exp(-seconds * (target > level[i] ? 28 : 7.5f)));
            if (level[i] < .004f) level[i] = 0;
            if (level[i] >= peak[i]) { peak[i] = level[i]; held[i] = now + 320_000_000L; }
            else if (now > held[i]) peak[i] = Math.max(level[i], peak[i] - seconds * 1.15f);
        }
    }

    float energy() {
        float sum = 0;
        for (float value : level) sum += value;
        return sum / level.length;
    }

    /** Rungs of two pixels with a one pixel gap. */
    void draw(Paint paint, int x, int y, int width, int height, int color) {
        step();
        int middle = 8, gap = 2, bar = Math.max(2, (width - middle - 14 * gap) / 16);
        int used = 16 * bar + 14 * gap + middle, left = x + (width - used) / 2, rungs = height / 3;
        for (int i = 0; i < 16; i++) {
            int at = left + i * (bar + gap) + (i > 7 ? middle - gap : 0);
            int lit = (int)Math.round(Math.pow(level[i], .7) * rungs), cap = (int)Math.round(Math.pow(peak[i], .7) * rungs);
            for (int k = 0; k < Math.max(1, lit); k++) {
                double part = (k + 1) / (double)rungs;
                int tone = lit == 0 ? 0xff232938 : part <= .5 ? Paint.mix(Paint.WELL, color, .62) : part <= .85 ? color : Paint.mix(color, Paint.PAPER, .4);
                paint.rect(at, y + height - 3 * k - 2, bar, 2, tone);
            }
            if (cap > lit && cap > 1) paint.rect(at, y + height - 3 * (cap - 1) - 2, bar, 2, Paint.mix(color, Paint.PAPER, .7));
        }
        paint.rect(left + 8 * bar + 7 * gap + middle / 2 - 1, y, 1, height, 0xff262d3d);
    }

    void clear() {
        Arrays.fill(level, 0);
        Arrays.fill(peak, 0);
    }
}
