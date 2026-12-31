package stillwave;

import java.io.Closeable;
import java.io.IOException;
import java.util.Arrays;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Rolling 2.2-second PCM lookahead buffer and 14-second musical analyzer for local Stillwave playback.
 *
 * <p>Events are stored against absolute decoded 48 kHz sample-frame indices with a monotonic
 * playback generation ID and converted to {@link System#nanoTime()} timestamps live on every
 * snapshot read using the sink's audible playback position ({@code sent - queued}). This keeps
 * future beat and drop predictions locked to the speakers across warmup, buffering, crossfades,
 * seeks, pauses, and 60-minute mixes with changing tempo.
 */
final class Lookahead {
    static final int RATE = Pcm.RATE;
    static final int CHUNK = RATE / 100; // 480 stereo frames = 10 ms
    static final int BUFFER_CHUNKS = 225; // 2.25 s future PCM ring buffer (~432 KB)
    private static final int HIST_CHUNKS = 1400; // 14.0 s rolling analysis history
    private static final int FLUX_WINDOW = 40; // 400 ms adaptive onset window
    private static final int DROP_POST_CHUNKS = 24; // 240 ms post-onset bass sustain confirmation
    private static final int MIN_LAG = 30; // 200 BPM at 10 ms step
    private static final int MAX_LAG = 109; // ~55 BPM at 10 ms step
    private static final int TEMPO_WINDOW = 1000; // 10.0 s autocorrelation window at 10 ms step
    private static final long MIN_BEAT_FRAMES = RATE * 260L / 1000L;
    private static final long MIN_DOWNBEAT_FRAMES = RATE * 1150L / 1000L;
    private static final long MIN_DROP_FRAMES = RATE * 6000L / 1000L;
    private static final long PREFETCH_BUDGET_NS = 800_000L; // max 0.8 ms extra work after each 10 ms write
    private static final long DOMINANT_HOLD_NS = 350_000_000L;
    private static final long STALE_VOICE_NS = 500_000_000L;

    // Public snapshot schema constants mirrored on Levels
    static final int STATE_UNAVAILABLE = 0;
    static final int STATE_PLAYING = 1;
    static final int STATE_PLAYING_SILENCE = 2;
    static final int STATE_PAUSED = 3;
    static final int STATE_BUFFERING = 4;

    static final int KIND_BEAT = 1;
    static final int KIND_DOWNBEAT = 2;
    static final int KIND_DROP = 3;

    static final int HEADER_SIZE = 12;
    static final int MAX_EVENTS = 12;
    static final int EVENT_STRIDE = 5; // [targetNs, strength, kind, targetFrame, tint]
    static final int SNAPSHOT_SIZE = HEADER_SIZE + MAX_EVENTS * EVENT_STRIDE; // 72 doubles

    // 8-band 2-pole crossover cutoffs at 24 kHz (2:1 mono decimated from 48 kHz): 90..9500 Hz
    private static final int BANDS = Levels.BANDS;
    private static final float[] CUTOFFS = {
            0.02329f, 0.05101f, 0.11114f, 0.23034f, 0.43782f, 0.71535f, 0.91680f
    };
    private static final float[] BAND_WEIGHT = {
            4.8f, 5.4f, 6.4f, 7.6f, 9.2f, 11.5f, 15.5f, 22.0f
    };
    private static final float[] ONSET_WEIGHT = {
            1.80f, 1.50f, 0.85f, 0.15f, 0.10f, 0.35f, 0.10f, 0.00f
    };

    private static final CopyOnWriteArrayList<Lookahead> VOICES = new CopyOnWriteArrayList<>();
    private static final AtomicLong GEN_COUNTER = new AtomicLong(1);
    private static volatile Lookahead stickyDominant;
    private static volatile long stickyUntilNs;

    private record Event(long generation, long frame, float strength, int kind, float tint) {}

    /** Immutable state published atomically by the mixer thread for lock-free snapshot reads. */
    private record State(
            int mode,
            long generation,
            long playedFrame,
            long decodedFrame,
            long anchorNs,
            float loudness,
            float bpm,
            float bpmConf,
            float curEnergy,
            float futEnergy1s,
            float futEnergy16s,
            float dropScore,
            Event[] events
    ) {
        static final State IDLE = new State(
                STATE_UNAVAILABLE, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, new Event[0]
        );
    }

    /**
     * Bit-exact 48 kHz PCM ring buffer wrapping an underlying {@link Pcm} stream.
     * Supports opportunistic future prefetch and seamless crossfade draining with zero sample loss.
     */
    static final class Stream implements Closeable {
        final Pcm source;
        final long duration;
        private final short[] ring = new short[BUFFER_CHUNKS * CHUNK * 2];
        private final int[] ringFrames = new int[BUFFER_CHUNKS];
        private final short[] scratch = new short[CHUNK * 2];
        private int head, count;
        private long decodedFrames;
        private long consumedFrames;
        private boolean eof;
        private final Lookahead analyzer;
        private final long generation;

        Stream(Pcm source, Lookahead analyzer, long generation) {
            this.source = source;
            this.duration = source.duration;
            this.analyzer = analyzer;
            this.generation = generation;
        }

        /** Pulls the next exact chunk of stereo frames (identical to {@link Pcm#pull(short[])}). */
        int pull(short[] output) throws IOException {
            int maxFrames = output.length / 2;
            int written = 0;
            while (written < maxFrames) {
                if (count == 0) {
                    if (!decodeOne()) break;
                }
                int avail = ringFrames[head];
                if (avail <= 0) {
                    head = (head + 1) % BUFFER_CHUNKS;
                    count--;
                    continue;
                }
                int base = head * (CHUNK * 2);
                int take = Math.min(avail, maxFrames - written);
                System.arraycopy(ring, base, output, written * 2, take * 2);
                if (take < avail) {
                    // Partial read: shift remainder in slot (rare; Mixer always pulls CHUNK frames)
                    System.arraycopy(ring, base + take * 2, ring, base, (avail - take) * 2);
                    ringFrames[head] = avail - take;
                } else {
                    head = (head + 1) % BUFFER_CHUNKS;
                    count--;
                }
                written += take;
                consumedFrames += take;
            }
            return written;
        }

        /** Opportunistically decodes and analyzes future chunks without exceeding the time budget. */
        void prefetch(long budgetNs) throws IOException {
            if (eof || count >= BUFFER_CHUNKS) return;
            long start = System.nanoTime();
            long deadline = start + budgetNs;
            // While filling (< 2.10 s), allow net +1 chunk/tick unless a cold JIT/CPU spike made step 1 slow
            long softCapNs = start + 2_000_000L;
            int maxSteps = count < BUFFER_CHUNKS - 15 ? 3 : 1;
            int steps = 0;
            while (!eof && count < BUFFER_CHUNKS && steps < maxSteps) {
                long now = System.nanoTime();
                if (steps >= 1 && now >= deadline) {
                    if (count >= BUFFER_CHUNKS - 15 || steps >= 2 || now >= softCapNs) break;
                }
                if (!decodeOne()) break;
                steps++;
            }
        }

        private boolean decodeOne() throws IOException {
            if (eof || count >= BUFFER_CHUNKS) return false;
            int got = source.pull(scratch);
            if (got <= 0) {
                eof = true;
                return false;
            }
            int tail = (head + count) % BUFFER_CHUNKS;
            int base = tail * (CHUNK * 2);
            System.arraycopy(scratch, 0, ring, base, got * 2);
            long startFrame = decodedFrames;
            ringFrames[tail] = got;
            decodedFrames += got;
            count++;
            if (analyzer != null) {
                analyzer.analyzeFutureChunk(generation, scratch, got, startFrame);
            }
            return true;
        }

        long decodedFrames() { return decodedFrames; }
        long consumedFrames() { return consumedFrames; }
        boolean eof() { return eof; }

        @Override public void close() throws IOException {
            source.close();
        }
    }

    // Per-voice analyzer state (mutated only by the owning Audio mixer thread)
    private volatile State published = State.IDLE;
    private long activeGen;
    private long decodedUpToFrame;
    private final float[] stageA = new float[BANDS - 1];
    private final float[] stageB = new float[BANDS - 1];
    private final float[] prevLog = new float[BANDS];
    private final float[] prev2Log = new float[BANDS];
    private final double[] bandPowerScratch = new double[BANDS];
    private final float[] monoBandScratch = new float[BANDS];
    private final float[] curLogScratch = new float[BANDS];
    private final float[] tempoSigScratch = new float[TEMPO_WINDOW];
    private final double[] tempoRawScratch = new double[MAX_LAG + 1];
    private final float[] fluxWindow = new float[FLUX_WINDOW];
    private final float[] fluxSort = new float[FLUX_WINDOW];
    private int fluxWinIdx;
    private float peakEnergy, slowPeakEnergy, slowPeakBass, peakFlux;
    private float fluxPrev2, fluxPrev1, prevKickEnergy, prevSubRatio;

    // 14-second rolling history ring indexed by absolute chunk index (frame / CHUNK)
    private final float[] histFlux = new float[HIST_CHUNKS];
    private final float[] histBass = new float[HIST_CHUNKS];
    private final float[] histEnergy = new float[HIST_CHUNKS];
    private final float[] histTint = new float[HIST_CHUNKS];
    private final long[] histFrame = new long[HIST_CHUNKS];
    private long totalChunks;

    // Pending onset candidates waiting DROP_POST_CHUNKS for post-onset sustain confirmation
    private static final int MAX_PENDING = 48;
    private final long[] pendChunkIdx = new long[MAX_PENDING];
    private final long[] pendFrame = new long[MAX_PENDING];
    private final float[] pendRatio = new float[MAX_PENDING];
    private final float[] pendKick = new float[MAX_PENDING];
    private final float[] pendTint = new float[MAX_PENDING];
    private int pendCount;

    // Confirmed upcoming events ring (ordered by frame)
    private static final int MAX_STORED_EVENTS = 64;
    private static final Event[] NO_EVENTS = new Event[0];
    private final Event[] storedEvents = new Event[MAX_STORED_EVENTS];
    private Event[] cachedEvents = NO_EVENTS;
    private boolean eventsDirty;
    private int storedCount;
    private long lastBeatFrame = -RATE;
    private long lastDownbeatFrame = -RATE * 4L;
    private long lastDropFrame = -RATE * 10L;

    private float bpm;
    private float bpmConf;
    private int chunksSinceBpm;

    Lookahead() {
        VOICES.add(this);
    }

    void close() {
        VOICES.remove(this);
        published = State.IDLE;
        if (stickyDominant == this) stickyDominant = null;
    }

    /** Starts a fresh playback generation (track change, seek, replay). Discards all stale events. */
    long startGeneration() {
        long gen = GEN_COUNTER.incrementAndGet();
        resetState(gen);
        return gen;
    }

    /** Marks the voice paused (freezes playback clock at current played frame, discards unplayed predictions). */
    void markPaused(long playedFrame, long nowNs) {
        long gen = GEN_COUNTER.incrementAndGet();
        activeGen = gen;
        pendCount = 0;
        storedCount = 0;
        cachedEvents = NO_EVENTS;
        eventsDirty = false;
        published = new State(STATE_PAUSED, gen, Math.max(0, playedFrame), Math.max(0, playedFrame),
                nowNs, 0f, bpm, 0f, 0f, 0f, 0f, 0f, NO_EVENTS);
    }

    void clear() {
        long gen = GEN_COUNTER.incrementAndGet();
        resetState(gen);
        published = State.IDLE;
    }

    private void resetState(long gen) {
        activeGen = gen;
        decodedUpToFrame = 0;
        Arrays.fill(stageA, 0f);
        Arrays.fill(stageB, 0f);
        Arrays.fill(prevLog, 0f);
        Arrays.fill(prev2Log, 0f);
        Arrays.fill(fluxWindow, 0f);
        Arrays.fill(histFlux, 0f);
        Arrays.fill(histBass, 0f);
        Arrays.fill(histEnergy, 0f);
        Arrays.fill(histTint, 0f);
        Arrays.fill(histFrame, 0L);
        fluxWinIdx = 0;
        peakEnergy = slowPeakEnergy = slowPeakBass = peakFlux = 0f;
        fluxPrev2 = fluxPrev1 = prevKickEnergy = prevSubRatio = 0f;
        totalChunks = 0;
        pendCount = 0;
        storedCount = 0;
        cachedEvents = NO_EVENTS;
        eventsDirty = false;
        lastBeatFrame = -RATE;
        lastDownbeatFrame = -RATE * 4L;
        lastDropFrame = -RATE * 10L;
        bpm = 0f;
        bpmConf = 0f;
        chunksSinceBpm = 0;
    }

    /** Analyzes one newly decoded future PCM chunk (always unscaled source PCM, gain-independent). */
    void analyzeFutureChunk(long gen, short[] stereo, int frames, long startFrame) {
        if (gen != activeGen || frames <= 0) return;
        double[] bandPower = bandPowerScratch;
        Arrays.fill(bandPower, 0.0);
        // 2:1 box-averaged mono decimation (48 kHz stereo -> 24 kHz mono): 4x faster with full 0..12 kHz coverage
        int pairs = Math.max(1, frames / 2);
        for (int p = 0; p < pairs; p++) {
            int i0 = p * 4;
            int i1 = Math.min(frames * 2 - 2, i0 + 2);
            float val = (stereo[i0] + stereo[i0 + 1] + stereo[i1] + stereo[i1 + 1]) * (0.25f / 32768f);
            float prevLp = 0f;
            for (int k = 0; k < BANDS - 1; k++) {
                float alpha = CUTOFFS[k];
                stageA[k] += alpha * (val - stageA[k]);
                stageB[k] += alpha * (stageA[k] - stageB[k]);
                float bandVal = stageB[k] - prevLp;
                bandPower[k] += bandVal * bandVal;
                prevLp = stageB[k];
            }
            float topVal = val - prevLp;
            bandPower[BANDS - 1] += topVal * topVal;
        }

        float[] monoBand = monoBandScratch;
        for (int k = 0; k < BANDS; k++) {
            monoBand[k] = (float) Math.sqrt(bandPower[k] / pairs) * BAND_WEIGHT[k];
        }
        float bassE = 0.55f * monoBand[0] + 0.45f * monoBand[1];
        float midE = (monoBand[2] + monoBand[3] + monoBand[4]) / 3f;
        float highE = (monoBand[5] + monoBand[6] + monoBand[7]) / 3f;
        float rawEnergy = bassE + 0.55f * midE + 0.30f * highE;

        peakEnergy = Math.max(rawEnergy, peakEnergy * 0.9975f);
        // Slow 17-second dynamic envelope preserves real quiet-breakdown vs drop contrast!
        slowPeakEnergy = Math.max(rawEnergy, slowPeakEnergy * 0.9996f);
        slowPeakBass = Math.max(bassE, slowPeakBass * 0.9996f);
        float scale = Math.clamp(1f / (peakEnergy + 0.08f), 0.5f, 2.5f);
        float normEnergy = Math.min(1f, rawEnergy / Math.max(0.18f, slowPeakEnergy));
        float normBass = Math.min(1f, bassE / Math.max(0.12f, slowPeakBass));
        float tint = Math.clamp(highE / (bassE + highE + 0.05f), 0f, 1f);

        float flux = 0f;
        float kickEnergy = 0f;
        float[] curLog = curLogScratch;
        for (int k = 0; k < BANDS; k++) {
            float lg = (float) Math.log1p(16.0 * monoBand[k] * scale);
            curLog[k] = lg;
            float diff = lg - Math.max(prevLog[k], prev2Log[k]);
            if (diff > 0f) flux += ONSET_WEIGHT[k] * diff;
            if (k == 0) kickEnergy += 1.00f * monoBand[k];
            else if (k == 1) kickEnergy += 0.55f * monoBand[k];
        }
        float subRatio = monoBand[0] / (monoBand[2] + 0.05f);

        peakFlux = Math.max(flux, peakFlux * 0.996f);
        fluxWindow[fluxWinIdx] = flux;
        fluxWinIdx = (fluxWinIdx + 1) % FLUX_WINDOW;
        System.arraycopy(fluxWindow, 0, fluxSort, 0, FLUX_WINDOW);
        Arrays.sort(fluxSort);
        float med = fluxSort[FLUX_WINDOW / 2];
        float q75 = fluxSort[(FLUX_WINDOW * 3) / 4];
        float mean = 0f;
        for (int i = 0; i < FLUX_WINDOW; i++) mean += fluxWindow[i];
        mean /= FLUX_WINDOW;
        float thr = Math.max(Math.max(0.55f, peakFlux * 0.25f),
                Math.max(med + 2.00f * (q75 - med) + 0.28f, mean * 1.75f + 0.20f));

        long cIdx = totalChunks;
        int slot = (int) (cIdx % HIST_CHUNKS);
        histFlux[slot] = flux;
        histBass[slot] = normBass;
        histEnergy[slot] = normEnergy;
        histTint[slot] = tint;
        histFrame[slot] = startFrame;

        // Peak-pick at previous chunk (cIdx - 1), gated on real sub/kick energy so pure mid pads emit 0 false beats
        float kickNorm = prevKickEnergy / Math.max(0.18f, slowPeakBass);
        if (cIdx >= 3 && fluxPrev1 > thr && fluxPrev1 >= fluxPrev2 && fluxPrev1 > flux
                && prevKickEnergy > 0.085f && prevSubRatio > 0.24f && kickNorm > 0.18f && prevKickEnergy * scale > 0.18f) {
            long onsetIdx = cIdx - 1;
            long onsetFrame = Math.max(0L, startFrame - CHUNK);
            boolean strongDropPreempt = fluxPrev1 > thr * 2.2f && kickNorm > 0.55f
                    && onsetFrame - lastBeatFrame >= RATE * 120L / 1000L;
            if (onsetFrame - lastBeatFrame >= MIN_BEAT_FRAMES || strongDropPreempt) {
                queuePending(onsetIdx, onsetFrame, fluxPrev1 / thr, Math.min(1f, prevKickEnergy * scale * 0.65f), tint);
                lastBeatFrame = onsetFrame;
            }
        }

        System.arraycopy(prevLog, 0, prev2Log, 0, BANDS);
        System.arraycopy(curLog, 0, prevLog, 0, BANDS);
        fluxPrev2 = fluxPrev1;
        fluxPrev1 = flux;
        prevKickEnergy = kickEnergy;
        prevSubRatio = subRatio;
        totalChunks++;
        decodedUpToFrame = startFrame + frames;

        if (++chunksSinceBpm >= 50 && totalChunks >= 260) {
            chunksSinceBpm = 0;
            estimateTempo();
        }
        resolvePending(gen);
    }

    private void queuePending(long chunkIdx, long frame, float ratio, float kick, float tint) {
        if (pendCount >= MAX_PENDING) {
            // Drop oldest if saturated
            System.arraycopy(pendChunkIdx, 1, pendChunkIdx, 0, MAX_PENDING - 1);
            System.arraycopy(pendFrame, 1, pendFrame, 0, MAX_PENDING - 1);
            System.arraycopy(pendRatio, 1, pendRatio, 0, MAX_PENDING - 1);
            System.arraycopy(pendKick, 1, pendKick, 0, MAX_PENDING - 1);
            System.arraycopy(pendTint, 1, pendTint, 0, MAX_PENDING - 1);
            pendCount = MAX_PENDING - 1;
        }
        pendChunkIdx[pendCount] = chunkIdx;
        pendFrame[pendCount] = frame;
        pendRatio[pendCount] = ratio;
        pendKick[pendCount] = kick;
        pendTint[pendCount] = tint;
        pendCount++;
    }

    /** Confirms pending onsets once DROP_POST_CHUNKS (240 ms) of post-onset energy is visible. */
    private void resolvePending(long gen) {
        int write = 0;
        for (int i = 0; i < pendCount; i++) {
            long idx = pendChunkIdx[i];
            if (totalChunks - idx < DROP_POST_CHUNKS) {
                if (write != i) {
                    pendChunkIdx[write] = pendChunkIdx[i];
                    pendFrame[write] = pendFrame[i];
                    pendRatio[write] = pendRatio[i];
                    pendKick[write] = pendKick[i];
                    pendTint[write] = pendTint[i];
                }
                write++;
                continue;
            }
            long frame = pendFrame[i];
            float ratio = pendRatio[i];
            float kick = pendKick[i];
            float tint = pendTint[i];

            float preBass = meanRange(histBass, idx - 220, idx - 15);
            float preEnergy = meanRange(histEnergy, idx - 220, idx - 15);
            float postBass = meanRange(histBass, idx, idx + DROP_POST_CHUNKS);
            float postEnergy = meanRange(histEnergy, idx, idx + DROP_POST_CHUNKS);

            float strength = Math.clamp((ratio - 0.8f) * 0.45f + kick * 0.48f, 0.20f, 1.0f);
            int kind = KIND_BEAT;
            boolean bassDrop = postBass > 0.34f && ratio > 1.25f
                    && postBass > preBass * 1.50f + 0.08f && postEnergy > preEnergy * 1.25f + 0.05f;
            boolean energyDrop = postEnergy > 0.52f && (postEnergy - preEnergy) > 0.20f && kick > 0.30f;
            if ((bassDrop || energyDrop) && frame - lastDropFrame >= MIN_DROP_FRAMES) {
                kind = KIND_DROP;
                strength = Math.min(1f, Math.max(strength, 0.90f));
                lastDropFrame = frame;
                lastDownbeatFrame = frame;
            } else if ((strength >= 0.62f || postBass > 0.56f) && frame - lastDownbeatFrame >= MIN_DOWNBEAT_FRAMES) {
                kind = KIND_DOWNBEAT;
                lastDownbeatFrame = frame;
            }
            addConfirmedEvent(new Event(gen, frame, strength, kind, tint));
        }
        pendCount = write;
    }

    private void addConfirmedEvent(Event event) {
        if (storedCount >= MAX_STORED_EVENTS) {
            System.arraycopy(storedEvents, 1, storedEvents, 0, MAX_STORED_EVENTS - 1);
            storedCount = MAX_STORED_EVENTS - 1;
        }
        storedEvents[storedCount++] = event;
        eventsDirty = true;
    }

    private float meanRange(float[] ring, long fromIdx, long toIdx) {
        long earliest = Math.max(0L, totalChunks - HIST_CHUNKS);
        long lo = Math.max(earliest, fromIdx);
        long hi = Math.min(totalChunks, toIdx);
        if (hi <= lo) return 0f;
        double sum = 0.0;
        for (long i = lo; i < hi; i++) sum += ring[(int) (i % HIST_CHUNKS)];
        return (float) (sum / (hi - lo));
    }

    /** Autocorrelation comb tempo estimator at native 10 ms step over up to 10 s of rolling superflux history. */
    private void estimateTempo() {
        int len = (int) Math.min(TEMPO_WINDOW, totalChunks);
        if (len < MAX_LAG * 2 + 4) return;
        float[] sig = tempoSigScratch;
        double mean = 0;
        long baseChunk = totalChunks - len;
        for (int i = 0; i < len; i++) {
            int sm = (int) ((baseChunk + Math.max(0, i - 1)) % HIST_CHUNKS);
            int s0 = (int) ((baseChunk + i) % HIST_CHUNKS);
            int sp = (int) ((baseChunk + Math.min(len - 1, i + 1)) % HIST_CHUNKS);
            float v = 0.25f * histFlux[sm] + 0.50f * histFlux[s0] + 0.25f * histFlux[sp];
            sig[i] = v;
            mean += v;
        }
        mean /= len;
        double var = 0;
        for (int i = 0; i < len; i++) {
            // Full mean-rectification isolates crisp percussive onset peaks above continuous synths/reverb
            sig[i] = Math.max(0f, sig[i] - (float) mean);
            var += sig[i] * sig[i];
        }
        if (var < 1e-3) {
            bpmConf *= 0.85f;
            return;
        }

        double[] rawScore = tempoRawScratch;
        Arrays.fill(rawScore, 0.0);
        for (int lag = MIN_LAG; lag <= MAX_LAG; lag++) {
            double acc = 0;
            int n = len - lag;
            for (int i = 0; i < n; i++) acc += sig[i] * sig[i + lag];
            rawScore[lag] = acc / Math.max(1, n);
        }

        double bestScore = 0;
        double scoreSum = 0;
        int bestLag = 48; // 125 BPM default
        for (int lag = MIN_LAG; lag <= MAX_LAG; lag++) {
            double comb = rawScore[lag];
            if (lag * 2 <= MAX_LAG) {
                comb += 0.50 * rawScore[lag * 2];
            } else if (lag * 2 < len - 10) {
                double acc2 = 0;
                int n2 = len - lag * 2;
                for (int i = 0; i < n2; i++) acc2 += sig[i] * sig[i + lag * 2];
                comb += 0.50 * (acc2 / Math.max(1, n2));
            }
            // Perceptual tempo prior favouring musical beat tempos 85..160 BPM (10 ms lags 37..70)
            double candBpm = 6000.0 / lag;
            double prior = 0.72 + 0.28 * Math.exp(-Math.pow(Math.log(candBpm / 124.0) / 0.38, 2.0));
            double weighted = comb * prior;
            scoreSum += weighted;
            if (weighted > bestScore) {
                bestScore = weighted;
                bestLag = lag;
            }
        }
        // Octave disambiguation: if a sub-97 BPM lag (bestLag >= 62) has strong energy at half-lag (2x BPM), prefer fundamental.
        if (bestLag >= 62) {
            int half = bestLag / 2;
            int bestHalf = half;
            double halfPeak = 0;
            for (int l = Math.max(MIN_LAG, half - 2); l <= Math.min(MAX_LAG, half + 2); l++) {
                if (rawScore[l] > halfPeak) {
                    halfPeak = rawScore[l];
                    bestHalf = l;
                }
            }
            if (halfPeak >= 0.70 * rawScore[bestLag]) {
                bestLag = bestHalf;
            }
        }

        double avgScore = scoreSum / (MAX_LAG - MIN_LAG + 1);
        float peakRatio = avgScore > 1e-6 ? (float) (bestScore / avgScore) : 0f;
        float conf = Math.clamp((peakRatio - 1.35f) / 1.25f, 0f, 1f);

        float refinedLag = bestLag;
        if (bestLag > MIN_LAG && bestLag < MAX_LAG) {
            double y0 = rawScore[bestLag - 1], y1 = rawScore[bestLag], y2 = rawScore[bestLag + 1];
            double denom = y0 - 2 * y1 + y2;
            if (Math.abs(denom) > 1e-9) {
                refinedLag += (float) Math.clamp(0.5 * (y0 - y2) / denom, -0.5, 0.5);
            }
        }
        float candBpm = Math.clamp(6000.0f / refinedLag, 55f, 200f);

        if (bpm <= 0f || bpmConf < 0.25f) {
            bpm = candBpm;
            bpmConf = conf;
        } else if (Math.abs(candBpm - bpm) / bpm < 0.06f) {
            bpm += (candBpm - bpm) * 0.25f;
            bpmConf += (conf - bpmConf) * 0.30f;
        } else if (conf > bpmConf + 0.15f) {
            // Real tempo change inside a long mix
            bpm = candBpm;
            bpmConf = conf * 0.8f;
        } else {
            bpmConf += (conf - bpmConf) * 0.18f;
        }
    }

    /**
     * Publishes the latest audible playback anchor and future events atomically.
     * Called once per 10 ms output chunk by {@link Audio}.
     */
    void publish(long gen, long playedFrame, long decodedFrame, long nowNs, float loudness, boolean audible) {
        if (gen != activeGen) return;
        // Prune events already behind audible playback
        int write = 0;
        for (int i = 0; i < storedCount; i++) {
            if (storedEvents[i].generation == gen && storedEvents[i].frame >= playedFrame - CHUNK) {
                storedEvents[write++] = storedEvents[i];
            }
        }
        if (write != storedCount) {
            storedCount = write;
            eventsDirty = true;
        }

        // Compute current & future smoothed energy windows from history ring
        long playChunk = playedFrame / CHUNK;
        float curE = meanRange(histEnergy, playChunk - 12, playChunk + 4);
        float fut1s = meanRange(histEnergy, playChunk + 85, playChunk + 115);
        float fut16s = meanRange(histEnergy, playChunk + 145, playChunk + 175);
        float dropScore = Math.clamp((Math.max(fut1s, fut16s) - curE) * 2.4f, 0f, 1f);
        for (int i = 0; i < storedCount; i++) {
            if (storedEvents[i].kind == KIND_DROP && storedEvents[i].frame > playedFrame) {
                dropScore = Math.max(dropScore, storedEvents[i].strength);
            }
        }

        int mode;
        if (!audible) {
            mode = STATE_PLAYING_SILENCE;
        } else if (decodedFrame - playedFrame < RATE / 5) {
            mode = STATE_BUFFERING;
        } else {
            mode = loudness < 0.004f && curE < 0.015f ? STATE_PLAYING_SILENCE : STATE_PLAYING;
        }

        if (eventsDirty) {
            cachedEvents = storedCount == 0 ? NO_EVENTS : Arrays.copyOf(storedEvents, storedCount);
            eventsDirty = false;
        }
        published = new State(mode, gen, playedFrame, Math.max(decodedFrame, decodedUpToFrame),
                nowNs, audible ? loudness : 0f, bpm, bpmConf, curE, fut1s, fut16s, dropScore,
                // A quiet passage may lead into a drop. A muted player must not trigger one.
                audible ? cachedEvents : NO_EVENTS);
    }

    /** Thread-safe lock-free read of the dominant playing voice's lookahead telemetry. */
    static double[] snapshot(long nowNs) {
        double[] out = new double[SNAPSHOT_SIZE];
        Lookahead chosen = selectDominant(nowNs);
        if (chosen == null) return out;
        State st = chosen.published;
        if (st.mode == STATE_UNAVAILABLE) return out;

        long playedNow = st.playedFrame;
        if (st.mode == STATE_PLAYING || st.mode == STATE_PLAYING_SILENCE || st.mode == STATE_BUFFERING) {
            long dtNs = Math.clamp(nowNs - st.anchorNs, 0L, 150_000_000L);
            playedNow = Math.min(st.decodedFrame, st.playedFrame + (dtNs * RATE) / 1_000_000_000L);
        }
        double horizonSec = Math.max(0.0, (st.decodedFrame - playedNow) / (double) RATE);

        out[0] = st.mode;
        out[1] = st.generation;
        out[2] = playedNow;
        out[3] = RATE;
        out[4] = horizonSec;
        out[5] = st.bpm;
        out[6] = st.bpmConf;
        out[7] = st.curEnergy;
        out[8] = st.futEnergy1s;
        out[9] = st.futEnergy16s;
        out[10] = st.dropScore;

        if (st.mode == STATE_PAUSED || st.events.length == 0) {
            out[11] = 0;
            return out;
        }

        // Collect upcoming events in [playedNow + 30ms .. decodedFrame]. If > MAX_EVENTS, always keep drops/downbeats.
        long minFrame = playedNow + (RATE * 30L / 1000L);
        var upcoming = new Event[st.events.length];
        int upCount = 0;
        for (Event e : st.events) {
            if (e.generation == st.generation && e.frame >= minFrame) {
                upcoming[upCount++] = e;
            }
        }
        if (upCount > MAX_EVENTS) {
            // Keep first 8 chronological events + any later drops/downbeats up to MAX_EVENTS
            var kept = new Event[MAX_EVENTS];
            int k = 0;
            for (int i = 0; i < upCount && k < 8; i++) kept[k++] = upcoming[i];
            for (int i = 8; i < upCount && k < MAX_EVENTS; i++) {
                if (upcoming[i].kind >= KIND_DOWNBEAT) kept[k++] = upcoming[i];
            }
            for (int i = 8; i < upCount && k < MAX_EVENTS; i++) {
                if (upcoming[i].kind < KIND_DOWNBEAT) kept[k++] = upcoming[i];
            }
            upcoming = kept;
            upCount = k;
        }

        out[11] = upCount;
        for (int i = 0; i < upCount; i++) {
            Event e = upcoming[i];
            long deltaFrames = e.frame - playedNow;
            double targetNs = nowNs + deltaFrames * (1_000_000_000.0 / RATE);
            int base = HEADER_SIZE + i * EVENT_STRIDE;
            out[base] = targetNs;
            out[base + 1] = e.strength;
            out[base + 2] = e.kind;
            out[base + 3] = e.frame;
            out[base + 4] = e.tint;
        }
        return out;
    }

    /** Dominant audible voice arbitration with 350 ms hysteresis so crossfading/overlapping voices never fight. */
    private static Lookahead selectDominant(long nowNs) {
        Lookahead best = null;
        float bestLoud = -1f;
        Lookahead pausedFallback = null;
        for (Lookahead v : VOICES) {
            State s = v.published;
            if (s.mode == STATE_UNAVAILABLE) continue;
            if (s.mode == STATE_PAUSED) {
                if (nowNs - s.anchorNs < 5_000_000_000L && pausedFallback == null) pausedFallback = v;
                continue;
            }
            if (nowNs - s.anchorNs > STALE_VOICE_NS) continue;
            if (s.loudness > bestLoud) {
                bestLoud = s.loudness;
                best = v;
            }
        }
        if (best == null) return pausedFallback;
        Lookahead prev = stickyDominant;
        if (prev != null && prev != best && VOICES.contains(prev) && nowNs < stickyUntilNs) {
            State ps = prev.published;
            if ((ps.mode == STATE_PLAYING || ps.mode == STATE_BUFFERING)
                    && nowNs - ps.anchorNs <= STALE_VOICE_NS && ps.loudness > bestLoud * 0.75f) {
                return prev;
            }
        }
        stickyDominant = best;
        stickyUntilNs = nowNs + DOMINANT_HOLD_NS;
        return best;
    }

    static long prefetchBudgetNs() {
        return PREFETCH_BUDGET_NS;
    }
}
