package stillwave;

import java.io.IOException;
import java.util.*;

/** What the operating system says other apps are playing. Metadata and transport buttons only, never their sound. */
final class Media {
    enum Source {
        LOCAL("My music"), SPOTIFY("Spotify"), YOUTUBE("YouTube"), YTMUSIC("YouTube Music"), OTHER("Other app");
        final String label;
        Source(String label) { this.label = label; }
    }

    enum Command { TOGGLE, PLAY, PAUSE, NEXT, PREVIOUS, SEEK }

    /** A single app refused a command or timed out; the bridge itself stays open. */
    static final class Refused extends IOException {
        private static final long serialVersionUID = 1;
        Refused(String message) { super(message); }
    }

    static final int PLAY = 1, PAUSE = 2, NEXT = 4, PREVIOUS = 8, SEEK = 16;

    /**
     * @param key      stable while the app runs
     * @param app      raw application identity from the system
     * @param length   milliseconds, zero for a live stream or an unknown length
     * @param position milliseconds at the local clock time given in at
     * @param art      changes whenever the cover may have changed, empty without one
     */
    record Session(String key, String app, String name, String title, String artist, String album, String url,
                   int length, int position, long at, boolean playing, int can, long pid, String art) {
        int elapsed(long now) {
            long value = position + (playing ? Math.max(0, now - at) : 0);
            return Math.clamp(value, 0, length > 0 ? length : Integer.MAX_VALUE);
        }

        boolean allows(int action) { return (can & action) != 0; }
        boolean canToggle() { return allows(playing ? PAUSE : PLAY); }
        String identity() { return key + '\n' + title + '\n' + artist + '\n' + album; }
    }

    /** All calls arrive on one worker thread. */
    interface Bridge extends AutoCloseable {
        List<Session> sessions() throws IOException;
        void send(Session session, Command command, int position) throws IOException;
        /** Encoded image bytes, or null. */
        byte[] art(Session session) throws IOException;
        @Override void close();
    }

    private static final String[] BROWSERS = {"chrome", "chromium", "msedge", "edge", "firefox", "308046b0af4a39cb",
        "brave", "opera", "vivaldi", "zen", "librewolf", "arc", "thorium", "waterfox", "epiphany", "webkit",
        "plasma-browser-integration", "f0dc299d809b9700"};

    static boolean browser(String app) {
        String name = app.toLowerCase(Locale.ROOT);
        // Firefox names itself after its install folder.
        if (name.matches("[0-9a-f]{16}")) return true;
        for (String known : BROWSERS) {
            int at = name.indexOf(known);
            // Short names must stand alone so "zen" does not match "frozen".
            if (at >= 0 && (known.length() > 4 || edge(name, at - 1) && edge(name, at + known.length()))) return true;
        }
        return false;
    }

    private static boolean edge(String text, int at) {
        return at < 0 || at >= text.length() || !Character.isLetterOrDigit(text.charAt(at));
    }

    /** Only the facts below. An unmarked browser tab stays a guess that the badge lets people correct. */
    static Source source(Session session, float artRatio) {
        String app = session.app.toLowerCase(Locale.ROOT);
        if (app.contains("spotify")) return Source.SPOTIFY;
        // Installed web apps carry their Chromium app id.
        if (app.contains("cinhimbnkkaeohfgghhklpknlkffjgod") || app.contains("youtubemusic") || app.contains("youtube-music")
                || app.contains("ytmdesktop") || app.contains("youtube music")) return Source.YTMUSIC;
        if (app.contains("agimnkijcaahngcdmfeangaknmldooml")) return Source.YOUTUBE;
        var link = Links.source(session.url);
        if (link != null) return link;
        if (!session.url.isEmpty() || !browser(session.app)) return Source.OTHER;
        if (session.artist.endsWith(" - Topic") || artRatio > 1.2f) return Source.YOUTUBE;
        if (!session.album.isBlank()) return Source.YTMUSIC;
        return Source.YOUTUBE;
    }

    /** True when source() had to guess. */
    static boolean guessed(Session session) {
        String app = session.app.toLowerCase(Locale.ROOT);
        return !app.contains("spotify") && !app.contains("cinhimbnkkaeohfgghhklpknlkffjgod")
            && !app.contains("agimnkijcaahngcdmfeangaknmldooml") && session.url.isEmpty() && browser(session.app);
    }

    static String friendly(String app) {
        String name = app.toLowerCase(Locale.ROOT);
        if (name.contains("spotify")) return "Spotify";
        if (name.matches("[0-9a-f]{16}") || name.contains("firefox")) return "Firefox";
        if (name.contains("msedge") || name.contains("microsoftedge")) return "Edge";
        if (name.contains("chromium")) return "Chromium";
        if (name.contains("chrome")) return "Chrome";
        if (name.contains("brave")) return "Brave";
        if (name.contains("opera")) return "Opera";
        if (name.contains("vivaldi")) return "Vivaldi";
        // "Company.App_8wekyb3d8bbwe!App" and "player.exe" both shorten to the app itself.
        String plain = app.contains("!") ? app.substring(app.lastIndexOf('!') + 1) : app;
        if (plain.toLowerCase(Locale.ROOT).endsWith(".exe")) plain = plain.substring(0, plain.length() - 4);
        plain = plain.substring(Math.max(plain.lastIndexOf('/'), plain.lastIndexOf('\\')) + 1);
        return plain.isBlank() ? "Music app" : plain.substring(0, 1).toUpperCase(Locale.ROOT) + plain.substring(1);
    }
}
