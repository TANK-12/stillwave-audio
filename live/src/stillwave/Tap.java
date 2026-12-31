package stillwave;

import java.io.IOException;

/** A live look at sound that already plays on this computer. Bytes go to the meter and are overwritten at once. */
interface Tap extends AutoCloseable {
    int FRAME = 4, CHUNK = 480 * FRAME;

    enum Scope {
        APP("Music app only"), OTHERS("All but Minecraft");
        final String label;
        Scope(String label) { this.label = label; }
    }

    /** Fill with signed 16 bit little endian stereo at 48 kHz. Zero means nothing is ready yet. */
    int read(byte[] pcm) throws IOException;

    /** The approved playback scope. Never fall back to a wider input. */
    Scope scope();

    /** A connected server alone does not mean a playback stream is open. */
    default boolean active() { return true; }

    @Override void close();
}
