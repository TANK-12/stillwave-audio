package stillwave;

import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.LineUnavailableException;
import javax.sound.sampled.SourceDataLine;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Objects;

/** An independent, cancellable playback voice. Device operations never run on the game thread. */
public final class Audio implements AutoCloseable {
    public static final int FADE_MS = 1800;
    private static final int FADE = FADE_MS * Pcm.RATE / 1000;
    private static final int CHUNK = Pcm.RATE / 100;
    private record Gain(float left, float right, float fromRight, float fromLeft) {
        Gain(float left, float right) { this(left, right, 0, 0); }
        boolean audible() { return left + right + fromRight + fromLeft > 0; }
    }
    private static final Gain SILENT = new Gain(0, 0);

    private static final class Request {
        final Path file;
        final long start;
        final boolean blend;
        volatile long position;
        volatile boolean ended;
        volatile String error = "";

        Request(Path file, long start, boolean blend) {
            this.file = file;
            this.start = position = start;
            this.blend = blend;
        }
    }

    private final Output output;
    private final Lookahead lookahead = new Lookahead();
    private volatile Gain gain = new Gain(1, 1);
    private volatile Request current = new Request(null, 0, false);
    private boolean running, closed;

    public Audio() {
        this(Device::new);
    }

    Audio(Output output) {
        this.output = output;
    }

    public static long duration(Path file) throws IOException {
        try {
            if (file.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".mp3")) {
                return Mp3.index(file).millis();
            }
            try (Pcm source = Pcm.open(file, 0)) {
                return source.duration;
            }
        } catch (IllegalArgumentException | LinkageError failure) {
            throw new IOException("Decoder unavailable", failure);
        }
    }

    public synchronized void play(Path file, long offsetMs, boolean crossfade) {
        if (closed) return;
        current = new Request(Objects.requireNonNull(file), Math.max(0, offsetMs), crossfade);
        if (!running) {
            running = true;
            Thread.ofPlatform().name("Stillwave audio").daemon().start(this::run);
        }
    }

    public synchronized void pause() {
        current = new Request(null, position(), false);
    }

    /** Diagonal gains followed by the other input's contribution at each ear. */
    public void matrix(float left, float right, float fromRight, float fromLeft) {
        float peak = Math.max(1, Math.max(left + fromRight, right + fromLeft));
        gain = new Gain(left / peak, right / peak, fromRight / peak, fromLeft / peak);
    }

    public void gain(float left, float right) {
        gain = new Gain(Math.clamp(left, 0f, 1f), Math.clamp(right, 0f, 1f));
    }

    public long position() { return current.position; }
    public boolean ended() { return current.ended; }
    public String error() { return current.error; }

    @Override public synchronized void close() {
        closed = true;
        pause();
        lookahead.close();
    }

    private void run() {
        while (true) {
            Request request = current;
            if (request.file != null) {
                try (Sink sink = output.open(); Mixer mixer = new Mixer()) {
                    while (true) {
                        request = current;
                        if (!mixer.render(request, sink)) {
                            if (current == request) sink.drain();
                            if (request.file != null) {
                                request.position = request.start + mixer.sent * 1000 / Pcm.RATE;
                                request.ended = true;
                                lookahead.clear();
                            } else if (!closed) {
                                lookahead.markPaused(mixer.lastPlayedFrame, System.nanoTime());
                            }
                            break;
                        }
                    }
                } catch (LineUnavailableException | IllegalArgumentException | IllegalStateException failure) {
                    request.error = "Audio output unavailable";
                    lookahead.clear();
                } catch (IOException | LinkageError failure) {
                    request.error = "Cannot play this file";
                    lookahead.clear();
                }
            }
            synchronized (this) {
                if (current == request || current.file == null) {
                    running = false;
                    return;
                }
            }
        }
    }

    private final class Mixer implements AutoCloseable {
        final Levels levels = new Levels();
        final short[] samples = new short[CHUNK * 2];
        final short[] tail = new short[CHUNK * 2];
        final byte[] pcm = new byte[CHUNK * 4];
        Lookahead.Stream now, previous;
        Request active;
        long sent;
        long generation;
        long lastPlayedFrame;
        int overlap, fadeLength, release;
        float left, right, fromLeft, fromRight;

        boolean render(Request request, Sink sink) throws IOException {
            boolean stopping = request.file == null;
            if (stopping && (now == null || (left + right + fromLeft + fromRight == 0))) return false;
            if (!stopping && active != request) {
                if (previous != null) previous.close();
                previous = null;
                if (now != null) {
                    if (request.blend && (left + right + fromLeft + fromRight > 0)) {
                        previous = now;
                        // Account for audio already queued at the device when the client ticked.
                        long available = (now.duration - active.start) * Pcm.RATE / 1000 - sent;
                        overlap = fadeLength = Math.clamp(available, 1, FADE);
                    } else {
                        now.close();
                        sink.flush();
                        levels.reset();
                        left = right = fromLeft = fromRight = 0;
                    }
                }
                now = null;
                if (request != current) return true;
                generation = lookahead.startGeneration();
                now = new Lookahead.Stream(Pcm.open(request.file, request.start), lookahead, generation);
                active = request;
                sent = 0;
                lastPlayedFrame = 0;
            }
            int frames = now.pull(samples);
            if (frames == 0) return false;
            int oldFrames = previous == null ? 0 : previous.pull(tail);
            Gain target = stopping ? SILENT : gain;
            // Let pause and mute finish at zero, even if the last sample was a loud transient.
            if (target.audible()) release = 0;
            else if (release == 0) release = stopping ? 3 * CHUNK : 10 * CHUNK;
            int ramp = Math.max(frames, release);
            for (int i = 0; i < frames; i++) {
                float progress = (i + 1f) / ramp;
                float outgoing = i < oldFrames ? Math.max(0, overlap - i) / (float) fadeLength : 0;
                for (int channel = 0; channel < 2; channel++) {
                    int n = i * 2 + channel;
                    float volume = channel == 0 ? left + (target.left - left) * progress
                                                : right + (target.right - right) * progress;
                    float sample = samples[n] * (1 - outgoing) + tail[n] * outgoing;
                    float cross = channel == 0 ? fromRight + (target.fromRight - fromRight) * progress
                                               : fromLeft + (target.fromLeft - fromLeft) * progress;
                    float other = samples[n ^ 1] * (1 - outgoing) + tail[n ^ 1] * outgoing;
                    int value = Math.round(sample * volume + other * cross);
                    pcm[2 * n] = (byte) value;
                    pcm[2 * n + 1] = (byte) (value >>> 8);
                }
            }
            if (release > frames) {
                left *= 1f - frames / (float) release;
                right *= 1f - frames / (float) release;
                fromLeft *= 1f - frames / (float) release;
                fromRight *= 1f - frames / (float) release;
                release -= frames;
            } else {
                left = target.left;
                right = target.right;
                fromLeft = target.fromLeft;
                fromRight = target.fromRight;
                release = 0;
            }
            if (previous != null && ((overlap -= frames) <= 0 || oldFrames < frames)) {
                previous.close();
                previous = null;
            }
            if (request == current) {
                sink.write(pcm, frames * 4);
                sent += frames;
                int queued = sink.queued();
                long nowNs = System.nanoTime();
                levels.measure(pcm, frames, queued, nowNs);
                long playedFrame = Math.max(0L, sent - queued);
                lastPlayedFrame = playedFrame;
                if (!stopping) {
                    request.position = request.start + playedFrame * 1000 / Pcm.RATE;
                    // Refill lookahead ring AFTER writing audio so sink output always has strict priority.
                    now.prefetch(Lookahead.prefetchBudgetNs());
                    boolean audible = target.audible() || left + right + fromLeft + fromRight > 0;
                    lookahead.publish(generation, playedFrame, now.decodedFrames(), System.nanoTime(),
                            levels.lastLoudness(), audible);
                } else {
                    lookahead.markPaused(playedFrame, nowNs);
                }
            }
            return true;
        }

        @Override public void close() throws IOException {
            try {
                levels.close();
                if (now != null) now.close();
            } finally {
                if (previous != null) previous.close();
            }
        }
    }

    interface Output {
        Sink open() throws LineUnavailableException;
    }

    interface Sink extends AutoCloseable {
        void write(byte[] pcm, int length) throws IOException;
        default int queued() { return 0; }
        default void drain() {}
        default void flush() {}
        @Override default void close() {}
    }

    private static final class Device implements Sink {
        private static final boolean PACE = Boolean.getBoolean("stillwave.pace");
        private final SourceDataLine line;
        private long nextPaceAt;

        Device() throws LineUnavailableException {
            var format = new AudioFormat(Pcm.RATE, 16, 2, true, false);
            line = AudioSystem.getSourceDataLine(format);
            try {
                line.open(format, CHUNK * 4 * 5);
                line.start();
            } catch (IllegalStateException | IllegalArgumentException | LineUnavailableException unavailable) {
                line.close();
                throw unavailable;
            }
        }

        @Override public void write(byte[] bytes, int size) throws IOException {
            if (line.write(bytes, 0, size) != size) throw new IOException("Output interrupted");
            if (PACE) {
                long stepNs = (size / 4L) * 1_000_000_000L / Pcm.RATE;
                long now = System.nanoTime();
                if (nextPaceAt == 0 || now - nextPaceAt > 200_000_000L) nextPaceAt = now;
                nextPaceAt += stepNs;
                long wait = nextPaceAt - now;
                if (wait > 0) java.util.concurrent.locks.LockSupport.parkNanos(wait);
            }
        }

        @Override public int queued() { return (line.getBufferSize() - line.available()) / 4; }
        @Override public void drain() { line.drain(); }
        @Override public void flush() { nextPaceAt = 0; line.flush(); }
        @Override public void close() {
            line.stop();
            line.flush();
            line.close();
        }
    }
}
