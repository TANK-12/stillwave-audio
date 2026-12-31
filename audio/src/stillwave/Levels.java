package stillwave;

import java.util.Arrays;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReferenceArray;

/** Read-only local meter shared by the pocket player and audible speaker groups. */
public final class Levels {
    public static final int BANDS = 8;

    /** Lookahead snapshot layout constants (returned by {@link #lookaheadSnapshot()}). */
    public static final int LOOKAHEAD_STATE = 0;
    public static final int LOOKAHEAD_GENERATION = 1;
    public static final int LOOKAHEAD_PLAYED_FRAME = 2;
    public static final int LOOKAHEAD_SAMPLE_RATE = 3;
    public static final int LOOKAHEAD_HORIZON_SEC = 4;
    public static final int LOOKAHEAD_BPM = 5;
    public static final int LOOKAHEAD_BPM_CONF = 6;
    public static final int LOOKAHEAD_CUR_ENERGY = 7;
    public static final int LOOKAHEAD_FUT_ENERGY_1S = 8;
    public static final int LOOKAHEAD_FUT_ENERGY_16S = 9;
    public static final int LOOKAHEAD_DROP_SCORE = 10;
    public static final int LOOKAHEAD_EVENT_COUNT = 11;
    public static final int LOOKAHEAD_EVENTS_START = Lookahead.HEADER_SIZE;
    public static final int LOOKAHEAD_EVENT_STRIDE = Lookahead.EVENT_STRIDE;
    public static final int LOOKAHEAD_MAX_EVENTS = Lookahead.MAX_EVENTS;
    public static final int LOOKAHEAD_SIZE = Lookahead.SNAPSHOT_SIZE;

    public static final int LOOKAHEAD_STATE_UNAVAILABLE = Lookahead.STATE_UNAVAILABLE;
    public static final int LOOKAHEAD_STATE_PLAYING = Lookahead.STATE_PLAYING;
    public static final int LOOKAHEAD_STATE_PLAYING_SILENCE = Lookahead.STATE_PLAYING_SILENCE;
    public static final int LOOKAHEAD_STATE_PAUSED = Lookahead.STATE_PAUSED;
    public static final int LOOKAHEAD_STATE_BUFFERING = Lookahead.STATE_BUFFERING;

    public static final int LOOKAHEAD_KIND_BEAT = Lookahead.KIND_BEAT;
    public static final int LOOKAHEAD_KIND_DOWNBEAT = Lookahead.KIND_DOWNBEAT;
    public static final int LOOKAHEAD_KIND_DROP = Lookahead.KIND_DROP;
    // Seven 2-pole cascaded one-pole crossover cutoffs at 48 kHz: 90, 200, 450, 1000, 2200, 4800, 9500 Hz.
    private static final float[] CUTOFFS = {
            0.01171f, 0.02584f, 0.05720f, 0.12270f, 0.25020f, 0.46651f, 0.71167f
    };
    // Perceptual band weights so bass, vocals, synths, and air register across the same visual scale.
    private static final float[] BAND_WEIGHT = {
            4.8f, 5.4f, 6.4f, 7.6f, 9.2f, 11.5f, 15.5f, 22.0f
    };
    // Percussive onset weights: heavy on kick fundamental (0..1) and punch/snare body (2, 5),
    // intentionally restrained in vocal/pad bands (3..4) so sustained chords/vocals do not false-trigger.
    private static final float[] ONSET_WEIGHT = {
            1.80f, 1.50f, 0.85f, 0.15f, 0.10f, 0.35f, 0.10f, 0.00f
    };
    private static final int FLUX_WINDOW = 40; // 400 ms causal adaptive window at 10 ms chunks
    private static final long MIN_BEAT_GAP_NS = 280_000_000L;

    private static final CopyOnWriteArrayList<Levels> voices = new CopyOnWriteArrayList<>();

    private static volatile float sensitivity = 1;

    /** How strongly the world answers any song. 1 leaves every number as measured, 0 is still, 2 is the strongest. */
    public static void sensitivity(float value) { sensitivity = Float.isFinite(value) ? Math.clamp(value, 0f, 2f) : 1; }
    public static float sensitivity() { return sensitivity; }

    private record Sample(long at, float bass, float mid, float high, long beat, float force,
                          float[] leftBands, float[] rightBands, float leftRms, float rightRms,
                          float leftFlux, float rightFlux, float rawLoudness) {}

    // Cover the device's five queued chunks without waiting for a render thread.
    private final AtomicReferenceArray<Sample> history = new AtomicReferenceArray<>(16);
    private int next;
    private final float[] low = new float[2], broad = new float[2];
    private final float[][] stageA = new float[2][BANDS - 1];
    private final float[][] stageB = new float[2][BANDS - 1];
    private final float[] prevBandEnergy = new float[2];
    private final float[] slowBandEnergy = new float[2];
    private final float[] prevLog = new float[BANDS];
    private final float[] prev2Log = new float[BANDS];
    private final float[] fluxRing = new float[FLUX_WINDOW];
    private final float[] fluxSort = new float[FLUX_WINDOW];
    private int fluxIdx, chunksSeen;
    private float fluxPrev2, fluxPrev1, prevKickEnergy, peakFlux;
    private float peak, stereoPeak;
    private long beat;
    private float force;
    private volatile float lastLoudness;

    Levels() { voices.add(this); }
    void close() { voices.remove(this); }
    float lastLoudness() { return lastLoudness; }

    void reset() {
        for (int i = 0; i < history.length(); i++) history.set(i, null);
        low[0] = low[1] = broad[0] = broad[1] = peak = stereoPeak = 0;
        prevBandEnergy[0] = prevBandEnergy[1] = slowBandEnergy[0] = slowBandEnergy[1] = 0;
        Arrays.fill(prevLog, 0f);
        Arrays.fill(prev2Log, 0f);
        Arrays.fill(fluxRing, 0f);
        fluxIdx = chunksSeen = 0;
        fluxPrev2 = fluxPrev1 = prevKickEnergy = peakFlux = 0;
        for (int ch = 0; ch < 2; ch++) {
            for (int b = 0; b < BANDS - 1; b++) {
                stageA[ch][b] = 0;
                stageB[ch][b] = 0;
            }
        }
        beat = 0;
        force = 0;
        lastLoudness = 0;
    }

    void measure(byte[] pcm, int frames, int queued, long now) {
        if (frames <= 0) return;
        double bass = 0, mid = 0, high = 0;
        double[][] bandPower = new double[2][BANDS];
        double[] channelPower = new double[2];
        for (int i = 0; i < frames * 2; i++) {
            int channel = i & 1;
            float value = ((pcm[2 * i] & 255) | (pcm[2 * i + 1] << 8)) / 32768f;
            channelPower[channel] += value * value;
            // One-pole crossovers at 160 Hz and 3.2 kHz on the 48 kHz output bus.
            low[channel] += .02073f * (value - low[channel]);
            broad[channel] += .34222f * (value - broad[channel]);
            float body = broad[channel] - low[channel];
            float air = value - broad[channel];
            bass += low[channel] * low[channel];
            mid += body * body;
            high += air * air;

            // 8-band per-channel 2-pole crossover bank (unconditionally stable, sums cleanly to full spectrum).
            float[] a = stageA[channel];
            float[] b = stageB[channel];
            float prevLp = 0;
            for (int k = 0; k < BANDS - 1; k++) {
                float alpha = CUTOFFS[k];
                a[k] += alpha * (value - a[k]);
                b[k] += alpha * (a[k] - b[k]);
                float bandVal = b[k] - prevLp;
                bandPower[channel][k] += bandVal * bandVal;
                prevLp = b[k];
            }
            float topVal = value - prevLp;
            bandPower[channel][BANDS - 1] += topVal * topVal;
        }
        float bottom = rms(bass, frames, 6);
        float body = rms(mid, frames, 7);
        float air = rms(high, frames, 18);
        long chunkNs = frames * 1_000_000_000L / Pcm.RATE;
        long at = now + Math.max(0, queued - frames) * 1_000_000_000L / Pcm.RATE;
        float energy = bottom + .32f * body;
        peak = Math.max(energy, peak * .9975f);
        float scale = Math.clamp(1 / (peak + .08f), .5f, 2.5f);

        // Multi-band log-compressed superflux beat detector (adaptive to listening volume via scale,
        // rejects steady pads/vocals & 50Hz half-cycle ripple while keeping quiet listening responsive).
        float flux = 0f;
        float kickEnergy = 0f;
        float[] curLog = new float[BANDS];
        for (int k = 0; k < BANDS; k++) {
            float monoRms = (float) Math.sqrt((bandPower[0][k] + bandPower[1][k]) / (2.0 * frames)) * BAND_WEIGHT[k];
            float lg = (float) Math.log1p(16.0 * monoRms * scale);
            curLog[k] = lg;
            float diff = lg - Math.max(prevLog[k], prev2Log[k]);
            if (diff > 0f) flux += ONSET_WEIGHT[k] * diff;
            if (k <= 1) kickEnergy += monoRms;
            else if (k == 2) kickEnergy += 0.60f * monoRms;
        }
        peakFlux = Math.max(flux, peakFlux * 0.996f);
        fluxRing[fluxIdx] = flux;
        fluxIdx = (fluxIdx + 1) % FLUX_WINDOW;
        System.arraycopy(fluxRing, 0, fluxSort, 0, FLUX_WINDOW);
        Arrays.sort(fluxSort);
        float med = fluxSort[FLUX_WINDOW / 2];
        float q75 = fluxSort[(FLUX_WINDOW * 3) / 4];
        float mean = 0f;
        for (int i = 0; i < FLUX_WINDOW; i++) mean += fluxRing[i];
        mean /= FLUX_WINDOW;
        float thr = Math.max(Math.max(0.40f, peakFlux * 0.24f),
                Math.max(med + 1.80f * (q75 - med) + 0.22f, mean * 1.65f + 0.15f));

        // Peak-pick at the previous chunk (10ms confirmation compensated against queued speaker latency).
        long onsetAt = Math.max(now, at - chunkNs);
        if (chunksSeen >= 3 && fluxPrev1 > thr && fluxPrev1 >= fluxPrev2 && fluxPrev1 > flux
                && prevKickEnergy > 0.032f && prevKickEnergy * scale > 0.16f
                && (beat == 0 || onsetAt - beat >= MIN_BEAT_GAP_NS)) {
            beat = onsetAt;
            force = fluxPrev1 / thr;
        }
        System.arraycopy(prevLog, 0, prev2Log, 0, BANDS);
        System.arraycopy(curLog, 0, prevLog, 0, BANDS);
        fluxPrev2 = fluxPrev1;
        fluxPrev1 = flux;
        prevKickEnergy = kickEnergy;
        chunksSeen++;

        float leftRmsRaw = (float) Math.sqrt(channelPower[0] / frames) * 3.8f;
        float rightRmsRaw = (float) Math.sqrt(channelPower[1] / frames) * 3.8f;
        float maxChan = Math.max(leftRmsRaw, rightRmsRaw);
        stereoPeak = Math.max(maxChan, stereoPeak * .994f);
        float stereoScale = Math.clamp(1 / (stereoPeak + .07f), .55f, 3.0f);

        float[] leftBands = new float[BANDS];
        float[] rightBands = new float[BANDS];
        float[] chanFlux = new float[2];
        for (int ch = 0; ch < 2; ch++) {
            float[] dst = ch == 0 ? leftBands : rightBands;
            float punchEnergy = 0;
            for (int k = 0; k < BANDS; k++) {
                float raw = (float) Math.sqrt(bandPower[ch][k] / frames) * BAND_WEIGHT[k];
                float shaped = raw * stereoScale;
                // Gentle knee compression keeps lively dynamic contrast without pinning flat at 1.0.
                dst[k] = Math.min(1f, shaped / (1f + 0.35f * shaped));
                if (k <= 3) punchEnergy += raw * (k <= 1 ? 0.42f : 0.16f);
            }
            float delta = Math.max(0f, punchEnergy - prevBandEnergy[ch]);
            float lift = Math.max(0f, punchEnergy - slowBandEnergy[ch] * 1.08f);
            float fluxRaw = (delta * 2.4f + lift * 1.5f) * stereoScale;
            chanFlux[ch] = punchEnergy > 0.015f ? Math.min(1f, fluxRaw / (1f + 0.45f * fluxRaw)) : 0f;
            prevBandEnergy[ch] = punchEnergy;
            slowBandEnergy[ch] += 0.065f * (punchEnergy - slowBandEnergy[ch]);
        }

        // Gentle proportional M/S contrast on upper bands (2..7) only when both channels carry audio:
        // preserves 100% pure mono symmetry and 100% L/R zero-bleed isolation while making real stereo mixes pop.
        if (leftRmsRaw > 1e-4f && rightRmsRaw > 1e-4f) {
            for (int k = 2; k < BANDS; k++) {
                float midVal = 0.5f * (leftBands[k] + rightBands[k]);
                float sideVal = 0.5f * (leftBands[k] - rightBands[k]) * 1.45f;
                leftBands[k] = Math.clamp(midVal + sideVal, 0f, 1f);
                rightBands[k] = Math.clamp(midVal - sideVal, 0f, 1f);
            }
        }

        float leftRms = Math.min(1f, leftRmsRaw * stereoScale);
        float rightRms = Math.min(1f, rightRmsRaw * stereoScale);
        float rawLoudness = leftRmsRaw + rightRmsRaw;
        lastLoudness = rawLoudness;
        history.set(next, new Sample(at, Math.min(1, bottom * scale), Math.min(1, body * scale),
                Math.min(1, air * scale), beat, force, leftBands, rightBands, leftRms, rightRms,
                chanFlux[0], chanFlux[1], rawLoudness));
        next = (next + 1) % history.length();
    }

    private static float rms(double power, int frames, float scale) {
        return (float) Math.sqrt(power / (2 * frames)) * scale;
    }

    /** Fresh array: strongest per-band levels (0..1) and dominant voice's last onset in System.nanoTime units. */
    public static double[] snapshot() { return read(System.nanoTime()); }

    /**
     * Fresh 24-element stereo spectrum snapshot:
     * [0..7] Left 8 bands (sub-bass..air), [8..15] Right 8 bands,
     * [16] Left RMS, [17] Right RMS, [18] Bass, [19] Mid, [20] High,
     * [21] Dominant voice's last onset in System.nanoTime units, [22] Left flux punch, [23] Right flux punch.
     */
    public static double[] stereoSnapshot() { return readStereo(System.nanoTime()); }

    /**
     * Fresh 72-element automatic PCM lookahead snapshot for upcoming beats, downbeats, and drops
     * over the next ~2.2 seconds of local playback. Timestamps are converted live from absolute
     * sample-frame indices using the sink's audible playback clock. See {@code LOOKAHEAD_*} constants.
     */
    public static double[] lookaheadSnapshot() { return Lookahead.snapshot(System.nanoTime()); }

    static double[] readLookahead(long nowNs) { return Lookahead.snapshot(nowNs); }

    static double[] read(long now) {
        double[] levels = new double[4];
        float dominantLoudness = -1f;
        long dominantBeat = 0L;
        for (var voice : voices) {
            Sample latest = latestFor(voice, now);
            if (latest == null) continue;
            levels[0] = Math.max(levels[0], latest.bass);
            levels[1] = Math.max(levels[1], latest.mid);
            levels[2] = Math.max(levels[2], latest.high);
            if (latest.rawLoudness > dominantLoudness) {
                dominantLoudness = latest.rawLoudness;
                dominantBeat = beatOf(latest, now);
            }
        }
        react(levels, 0, 3);
        levels[3] = dominantBeat;
        return levels;
    }

    static double[] readStereo(long now) {
        double[] out = new double[24];
        float dominantLoudness = -1f;
        long dominantBeat = 0L;
        for (var voice : voices) {
            Sample latest = latestFor(voice, now);
            if (latest == null) continue;
            for (int k = 0; k < BANDS; k++) {
                out[k] = Math.max(out[k], latest.leftBands[k]);
                out[BANDS + k] = Math.max(out[BANDS + k], latest.rightBands[k]);
            }
            out[16] = Math.max(out[16], latest.leftRms);
            out[17] = Math.max(out[17], latest.rightRms);
            out[18] = Math.max(out[18], latest.bass);
            out[19] = Math.max(out[19], latest.mid);
            out[20] = Math.max(out[20], latest.high);
            out[22] = Math.max(out[22], latest.leftFlux);
            out[23] = Math.max(out[23], latest.rightFlux);
            if (latest.rawLoudness > dominantLoudness) {
                dominantLoudness = latest.rawLoudness;
                dominantBeat = beatOf(latest, now);
            }
        }
        react(out, 0, 24);
        out[21] = dominantBeat;
        return out;
    }

    private static void react(double[] values, int from, int to) {
        float strength = sensitivity;
        if (strength == 1) return;
        for (int i = from; i < to; i++) values[i] = Math.min(1, values[i] * strength);
    }

    /** A lower sensitivity lets only the harder hits through. */
    private static long beatOf(Sample latest, long now) {
        return latest.beat != 0 && now >= latest.beat && now - latest.beat < 200_000_000L
            && (sensitivity >= 1 || latest.force * sensitivity > 1) ? latest.beat : 0L;
    }

    private static Sample latestFor(Levels voice, long now) {
        Sample latest = null;
        for (int i = 0; i < voice.history.length(); i++) {
            Sample sample = voice.history.get(i);
            if (sample != null && now >= sample.at && now - sample.at < 120_000_000L
                    && (latest == null || sample.at > latest.at)) latest = sample;
        }
        return latest;
    }
}
