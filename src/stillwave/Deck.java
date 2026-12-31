package stillwave;

import java.io.*;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** No audio or file paths on the server. A linked group shares one transport clock. */
final class Deck {
    static final int LIMIT = 256;
    record Song(long id, int length) {
        Song {
            if (id == 0 || length <= 0 || length > 86_400_000)
                throw new IllegalArgumentException("Invalid track");
        }
    }

    final List<Song> playlist = new ArrayList<>();
    final Deque<Song> queue = new ArrayDeque<>();
    final Deque<Song> history = new ArrayDeque<>();
    Song song;
    int index, repeat, volume = 65, range = 24;
    boolean shuffle, playing, muted;
    /** Heard since the list was last full. Local only, never on the wire. */
    private final Set<Song> played = new HashSet<>();
    private int position;
    private long since = now();

    static long now() {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime());
    }

    int elapsed() {
        return song == null ? 0 : Math.clamp(position + (playing ? now() - since : 0), 0, song.length);
    }

    void seek(int ms) {
        position = song == null ? 0 : Math.clamp(ms, 0, song.length);
        since = now();
    }

    void toggle() {
        if (song == null) {
            if (!queue.isEmpty()) start(queue.removeFirst());
            return;
        }
        int at = elapsed();
        seek(at == song.length ? 0 : at);
        playing = !playing;
    }

    void choose(Song selected, List<Song> list) {
        played.clear();
        playlist.clear();
        int offset = Math.max(0, list.indexOf(selected) - LIMIT + 1);
        playlist.addAll(list.subList(offset, Math.min(list.size(), offset + LIMIT)));
        index = playlist.indexOf(selected);
        if (index < 0) {
            playlist.clear();
            playlist.add(selected);
            index = 0;
        }
        start(selected);
    }

    void enqueue(Song next) {
        queue.remove(next);
        if (queue.size() < LIMIT) queue.addFirst(next);
    }

    void enqueueLast(Song next) {
        queue.remove(next);
        if (queue.size() < LIMIT) queue.addLast(next);
    }

    /** Drop one queue entry in front of the entry now at the target place. The size as a target means last. */
    boolean move(int from, int to) {
        if (from < 0 || from >= queue.size() || to < 0 || to > queue.size() || to == from || to == from + 1) return false;
        var order = new ArrayList<>(queue);
        var entry = order.remove(from);
        order.add(to > from ? to - 1 : to, entry);
        queue.clear();
        queue.addAll(order);
        return true;
    }

    boolean remove(int at) {
        if (at < 0 || at >= queue.size()) return false;
        var order = new ArrayList<>(queue);
        order.remove(at);
        queue.clear();
        queue.addAll(order);
        return true;
    }

    /** What the list plays after the queue. Empty while shuffling, because that order is not decided yet. */
    List<Song> following(int most) {
        if (shuffle || playlist.isEmpty() || song == null) return List.of();
        var next = new ArrayList<Song>();
        for (int i = 1; i <= playlist.size() && next.size() < most; i++) {
            int at = index + i;
            if (at >= playlist.size() && repeat != 1) break;
            next.add(playlist.get(at % playlist.size()));
        }
        return next;
    }

    /** Play an entry of the running list without changing that list. */
    void jump(Song target) {
        int at = playlist.indexOf(target);
        if (at < 0) return;
        index = at;
        start(target);
    }

    /** Keep the shuffle memory when a fresh copy of the same list arrives. */
    void adopt(Deck before) {
        if (before == this || !playlist.equals(before.playlist)) return;
        // A wire snapshot contains only twelve history entries, possibly from the last shuffle.
        played.clear();
        if (before.played.size() < playlist.size() || Objects.equals(song, before.song)) played.addAll(before.played);
        if (song != null && playlist.contains(song)) played.add(song);
    }

    /** A second press soon after the start goes back a song. Later it restarts this one. */
    void back() {
        if (song != null && elapsed() > 3000) {
            seek(0);
            playing = true;
        } else previous();
    }

    void start(Song next) {
        if (song != null && !song.equals(next)) {
            if (history.size() == 12) history.removeFirst();
            history.addLast(song);
        }
        song = next;
        if (playlist.contains(next)) played.add(next);
        seek(0);
        playing = true;
    }

    void previous() {
        if (!history.isEmpty()) {
            song = history.removeLast();
            if (playlist.contains(song)) index = playlist.indexOf(song);
        } else if (!playlist.isEmpty()) {
            index = Math.floorMod(index - 1, playlist.size());
            song = playlist.get(index);
        }
        seek(0);
        playing = song != null;
    }

    boolean canAdvance() {
        return !queue.isEmpty() || (song != null && (repeat != 0 || shuffle || index + 1 < playlist.size()));
    }

    void next(boolean automatic) {
        if (automatic && repeat == 2 && song != null) start(song);
        else if (!queue.isEmpty()) start(queue.removeFirst());
        else if (playlist.isEmpty() || (automatic && !canAdvance())) {
            playing = false;
            seek(0);
        } else {
            int count = playlist.size();
            index = shuffle && count > 1 ? draw() : (index + 1) % count;
            start(playlist.get(index));
        }
    }

    /** Every song once before any song twice. */
    private int draw() {
        for (int round = 0; round < 2; round++) {
            var open = new ArrayList<Integer>();
            for (int i = 0; i < playlist.size(); i++) {
                var entry = playlist.get(i);
                if (!entry.equals(song) && !played.contains(entry)) open.add(i);
            }
            if (!open.isEmpty()) return open.get(new Random().nextInt(open.size()));
            played.clear();
        }
        return (index + 1) % playlist.size();
    }

    float gain() {
        return muted ? 0 : volume / 100f;
    }

    // Restrict the wire format to fixed-width identifiers and bounded counts.
    byte[] snapshot() {
        var bytes = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(bytes)) {
            out.writeByte(1);
            out.writeByte(volume);
            out.writeByte(range);
            out.writeByte(repeat);
            out.writeBoolean(shuffle);
            out.writeBoolean(muted);
            out.writeBoolean(playing);
            out.writeByte(index);
            out.writeInt(elapsed());
            write(out, song == null ? List.of() : List.of(song));
            write(out, playlist);
            write(out, queue);
            write(out, history);
        } catch (IOException impossible) {
            throw new AssertionError(impossible);
        }
        return bytes.toByteArray();
    }

    private static void write(DataOutputStream out, Collection<Song> songs) throws IOException {
        out.writeShort(songs.size());
        for (var entry : songs) {
            out.writeLong(entry.id);
            out.writeInt(entry.length);
        }
    }

    private static void read(DataInputStream in, Collection<Song> songs, int max) throws IOException {
        int count = in.readUnsignedShort();
        if (count > max) throw new IOException("Playlist too large");
        for (int i = 0; i < count; i++) songs.add(new Song(in.readLong(), in.readInt()));
    }

    static Deck restore(byte[] data) {
        var deck = new Deck();
        try (var in = new DataInputStream(new ByteArrayInputStream(data))) {
            if (in.readUnsignedByte() != 1) return null;
            deck.volume = Math.min(100, in.readUnsignedByte());
            deck.range = Math.clamp(in.readUnsignedByte(), 4, 64);
            deck.repeat = in.readUnsignedByte() % 3;
            deck.shuffle = in.readBoolean();
            deck.muted = in.readBoolean();
            deck.playing = in.readBoolean();
            deck.index = in.readUnsignedByte();
            int at = in.readInt();
            var current = new ArrayList<Song>();
            read(in, current, 1);
            if (!current.isEmpty()) deck.song = current.getFirst();
            read(in, deck.playlist, LIMIT);
            read(in, deck.queue, LIMIT);
            read(in, deck.history, 12);
            if (in.available() != 0 || deck.index >= Math.max(1, deck.playlist.size())) return null;
            if (deck.song == null) deck.playing = false;
            else deck.played.add(deck.song);
            deck.played.addAll(deck.history);
            deck.seek(at);
            return deck;
        } catch (IOException | IllegalArgumentException invalid) {
            return null;
        }
    }
}
