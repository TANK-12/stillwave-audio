package stillwave;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.text.Normalizer;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

/** Read the shared directory in place. The game thread only sees immutable snapshots. */
final class Library {
    record Track(Path file, String folder, String title, String artist, String album, Deck.Song song, String find, long stamp) {
        Track(Path file, String folder, String title, String artist, String album, Deck.Song song) {
            this(file, folder, title, artist, album, song, plain(artist + " " + title), 0);
        }

        static Track read(Path root, Path path, long stamp) throws IOException {
            String relative = root.relativize(path).toString().replace('\\', '/');
            long id = UUID.nameUUIDFromBytes(relative.toLowerCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8))
                .getMostSignificantBits();
            String name = path.getFileName().toString();
            String[] parts = name.substring(0, name.lastIndexOf('.')).split(" - ", 2);
            String folder = relative.contains("/") ? relative.substring(0, relative.lastIndexOf('/')) : "Stillwave";
            long duration = Audio.duration(path);
            if (duration < 1 || duration > 86_400_000) throw new IOException("Unsupported duration");
            var tags = Tags.read(path, false);
            // "Artist - Title" names stay as they are. Tags fill in for every other name.
            String title = parts.length == 2 || tags.title().isEmpty() ? parts[parts.length - 1] : tags.title();
            String artist = parts.length == 2 ? parts[0] : tags.artist().isEmpty() ? folder : tags.artist();
            return new Track(path, folder, title, artist, tags.album(), new Deck.Song(id, (int)duration), plain(artist + " " + title), stamp);
        }

        /** Lower case without accents, so "cafe" finds "Café". */
        static String plain(String text) {
            return Normalizer.normalize(text, Normalizer.Form.NFD).replaceAll("\\p{M}+", "").toLowerCase(Locale.ROOT);
        }

        boolean matches(String query) { return all(find, plain(query)); }
        boolean belongs(String query) { return all(plain(album + " " + folder), plain(query)); }

        private static boolean all(String text, String words) {
            for (String word : words.strip().split("\\s+")) if (!text.contains(word)) return false;
            return true;
        }

        String shareName() {
            return folder.equals("Stillwave") ? file.getFileName().toString() : folder + "/" + file.getFileName();
        }

        String format() {
            String name = file.getFileName().toString();
            String type = name.substring(name.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
            return type.equals("ogg") ? "Ogg" : type.toUpperCase(Locale.ROOT);
        }
    }

    /** A folder, an .m3u list or an album that several tracks share. */
    record Group(String name, String kind, List<Track> tracks, long length) {
        Group(String name, String kind, List<Track> tracks) {
            this(name, kind, tracks, tracks.stream().mapToLong(track -> track.song().length()).sum());
        }
    }

    record Snapshot(List<Track> tracks, Map<Long, Track> byId, List<String> folders, String message, List<Group> groups) {
        Snapshot(List<Track> tracks, Map<Long, Track> byId, List<String> folders, String message) {
            this(tracks, byId, folders, message, List.of());
        }
    }
    volatile Snapshot view = new Snapshot(List.of(), Map.of(), List.of(), "");
    final Path root;
    final AtomicBoolean scanning = new AtomicBoolean();

    Library(Path game) {
        Path candidate = game.toAbsolutePath().normalize();
        for (int i = 0; candidate != null && i < 6; i++, candidate = candidate.getParent()) {
            if (Files.isDirectory(candidate.resolve("stillwave-music"))) {
                root = candidate.resolve("stillwave-music");
                return;
            }
        }
        root = game.resolve("stillwave-music");
    }

    Track lookup(Deck.Song song) {
        return song == null ? null : view.byId.get(song.id());
    }

    void refresh() {
        if (!scanning.compareAndSet(false, true)) return;
        Thread.ofPlatform().name("Stillwave index").daemon().priority(Thread.MIN_PRIORITY).start(() -> {
            try {
                scan();
            } finally {
                scanned = Deck.now();
                scanning.set(false);
            }
        });
    }

    private volatile long scanned;
    /** Files added a moment ago show up without asking. */
    void refreshIfOld() { if (Deck.now() - scanned > 20_000) refresh(); }

    void scan() {
        var files = new ArrayList<Track>();
        var lists = new ArrayList<Path>();
        var known = new HashMap<Path, Track>();
        // Unchanged files keep their entry, so a second scan is quick.
        for (var track : view.tracks) known.put(track.file, track);
        int bad = 0;
        try {
            // The music folder itself may be a link to another drive. Links inside it stay unread.
            Path top = Files.isDirectory(root) ? root.toRealPath() : root;
            for (Path path : files(top)) {
                if (path.toString().matches("(?i).*\\.m3u8?$")) { lists.add(path); continue; }
                try {
                    long stamp = Files.getLastModifiedTime(path).toMillis() * 31 + Files.size(path);
                    var before = known.get(path);
                    files.add(before != null && before.stamp == stamp ? before : Track.read(top, path, stamp));
                    if (known.isEmpty() && (files.size() == 1 || files.size() % 4 == 0)) publish(files, List.of(), "");
                } catch (IOException unreadable) {
                    bad++;
                }
            }
            publish(files, lists, bad == 0 ? "" : "Skipped " + bad + (bad == 1 ? " unreadable file" : " unreadable files"));
        } catch (IOException | UncheckedIOException missing) {
            publish(files, lists, Files.isDirectory(root) ? "Check the stillwave-music folder" : "");
        }
    }

    private static List<Path> files(Path top) throws IOException {
        try (Stream<Path> paths = Files.walk(top, 8)) {
            return paths.filter(p -> Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS))
                .filter(p -> p.toString().matches("(?i).*\\.(mp3|ogg|wav|flac|m3u8?)$"))
                .sorted(Comparator.comparing(Path::toString, String.CASE_INSENSITIVE_ORDER)).toList();
        }
    }

    private void publish(List<Track> tracks, List<Path> lists, String message) {
        Map<Long, Track> byId = new HashMap<>();
        var folders = new LinkedHashSet<String>();
        var paths = new HashMap<Path, Track>();
        for (var track : tracks) {
            byId.put(track.song.id(), track);
            folders.add(track.folder);
            paths.put(track.file.normalize(), track);
        }
        var groups = new ArrayList<Group>();
        for (Path list : lists) {
            var entries = playlist(list, paths);
            String name = list.getFileName().toString();
            if (!entries.isEmpty()) groups.add(new Group(name.substring(0, name.lastIndexOf('.')), "Playlist", entries));
        }
        if (folders.size() > 1) for (String folder : folders)
            groups.add(new Group(folder.equals("Stillwave") ? "Music folder" : folder, "Folder", tracks.stream().filter(track -> track.folder.equals(folder)).toList()));
        var albums = new TreeMap<String, List<Track>>(String.CASE_INSENSITIVE_ORDER);
        for (var track : tracks) if (!track.album.isBlank()) albums.computeIfAbsent(track.album, name -> new ArrayList<>()).add(track);
        // One entry is enough for an album in its own folder.
        groups.removeIf(group -> group.kind.equals("Folder") && albums.values().stream().anyMatch(entries -> entries.size() > 1 && new HashSet<>(entries).equals(new HashSet<>(group.tracks))));
        albums.forEach((name, entries) -> { if (entries.size() > 1) groups.add(new Group(name, "Album", List.copyOf(entries))); });
        view = new Snapshot(List.copyOf(tracks), Map.copyOf(byId), List.copyOf(folders), message, List.copyOf(groups));
    }

    private static List<Track> playlist(Path list, Map<Path, Track> known) {
        try {
            if (Files.size(list) > 1 << 20) return List.of();
            var found = new ArrayList<Track>();
            for (String line : new String(Files.readAllBytes(list), StandardCharsets.UTF_8).split("\\R")) {
                String entry = line.replace("\ufeff", "").strip();
                if (entry.isEmpty() || entry.startsWith("#") || entry.contains("://")) continue;
                try {
                    var track = known.get(list.resolveSibling(entry.replace('\\', '/')).normalize());
                    if (track != null) found.add(track);
                } catch (InvalidPathException foreign) { /* A path from another system names nothing here. */ }
            }
            return List.copyOf(found);
        } catch (IOException unreadable) {
            return List.of();
        }
    }
}
