package stillwave;

import java.io.IOException;
import java.lang.foreign.*;
import java.util.*;

import static java.lang.foreign.ValueLayout.*;

/** Windows media sessions, the same list that the volume flyout shows. */
final class Smtc implements Media.Bridge {
    private static final MemorySegment MANAGER = Com.guid("2050c4ee-11a0-57de-aed7-c97c70338245");
    private static final MemorySegment READER = Com.guid("d7527847-57da-4e15-914c-06806699a098");
    private static final MemorySegment STREAM = Com.guid("905a0fe1-bc53-11df-8c49-001e4fc686da");
    private static final MemorySegment INPUT = Com.guid("905a0fe2-bc53-11df-8c49-001e4fc686da");
    private static final long EPOCH = 11_644_473_600_000L;
    private static final int MAX_ART = 6 << 20;
    private MemorySegment manager;

    Smtc() throws IOException {
        Com.enter();
        boolean ready = false;
        try (var scope = new Com.Scope()) {
            var statics = scope.factory("Windows.Media.Control.GlobalSystemMediaTransportControlsSessionManager", MANAGER);
            manager = scope.result(scope.object("Media sessions", statics, 6), 3000);
            if (manager.address() == 0) throw new IOException("Media sessions unavailable");
            Com.keep(manager);
            ready = true;
        } finally {
            if (!ready) Com.leave();
        }
    }

    private interface Visitor { boolean accept(Com.Scope scope, MemorySegment session, String key, String app) throws IOException; }

    private void each(Visitor visitor) throws IOException {
        try (var scope = new Com.Scope()) {
            var list = scope.object("Sessions", manager, 7);
            if (list.address() == 0) return;
            int count = scope.number("Session count", list, 7);
            var seen = new HashMap<String, Integer>();
            for (int i = 0; i < Math.min(count, 12); i++) {
                try (var each = new Com.Scope()) {
                    var session = each.object("Session", list, 6, i);
                    if (session.address() == 0) continue;
                    String app = each.text(session, 6);
                    int copy = seen.merge(app, 1, Integer::sum);
                    if (!visitor.accept(each, session, copy == 1 ? app : app + "#" + copy, app)) return;
                } catch (Com.Failure | Media.Refused closing) {
                    // An app may quit or stall between listing and reading.
                }
            }
        }
    }

    @Override public List<Media.Session> sessions() throws IOException {
        var found = new ArrayList<Media.Session>();
        each((scope, session, key, app) -> {
            var info = scope.object("Playback", session, 9);
            if (info.address() == 0) return true;
            int status = scope.number("Status", info, 7);
            if (status == 0) return true;
            var controls = scope.object("Controls", info, 6);
            if (controls.address() == 0) return true;
            boolean toggle = scope.flag(controls, 16);
            int can = (toggle || scope.flag(controls, 6) ? Media.PLAY : 0) | (toggle || scope.flag(controls, 7) ? Media.PAUSE : 0)
                | (scope.flag(controls, 12) ? Media.NEXT : 0) | (scope.flag(controls, 13) ? Media.PREVIOUS : 0)
                | (scope.flag(controls, 20) ? Media.SEEK : 0);
            var line = scope.object("Timeline", session, 8);
            if (line.address() == 0) return true;
            long start = scope.wide("Start", line, 6) / 10_000, length = scope.wide("End", line, 7) / 10_000 - start;
            long position = scope.wide("Position", line, 10) / 10_000 - start;
            long updated = scope.wide("Updated", line, 11) / 10_000 - EPOCH;
            boolean playing = status == 4;
            long age = System.currentTimeMillis() - updated;
            // Some apps never stamp their timeline. Trust the plain position then.
            if (playing && updated > 0 && age > 0 && age < 86_400_000L) position += age;
            var trackOp = scope.object("Track", session, 7);
            if (trackOp.address() == 0) return true;
            var properties = scope.result(trackOp, 1500);
            if (properties.address() == 0) return true;
            String title = scope.text(properties, 6), artist = scope.text(properties, 9);
            if (artist.isBlank()) artist = scope.text(properties, 8);
            String album = scope.text(properties, 10);
            boolean art = scope.object("Cover", properties, 15).address() != 0;
            if (title.isBlank() && length <= 0) return true;
            int total = Math.clamp(length, 0, 86_400_000);
            found.add(new Media.Session(key, app, Media.friendly(app), title, artist, album, "", total,
                Math.clamp(position, 0, total > 0 ? total : 86_400_000), Deck.now(), playing,
                total > 0 ? can : can & ~Media.SEEK, 0, art ? key + title + artist + album : ""));
            return true;
        });
        return found;
    }

    @Override public void send(Media.Session target, Media.Command command, int position) throws IOException {
        boolean[] done = {false};
        each((scope, session, key, app) -> {
            if (!key.equals(target.key())) return true;
            var action = command;
            if (command == Media.Command.PLAY || command == Media.Command.PAUSE) {
                var info = scope.object("Playback", session, 9);
                if (info.address() == 0) return false;
                var controls = scope.object("Controls", info, 6);
                boolean play = command == Media.Command.PLAY;
                if (controls.address() == 0) return false;
                if (!scope.flag(controls, play ? 6 : 7) && scope.flag(controls, 16)) {
                    if ((scope.number("Status", info, 7) == 4) == play) { done[0] = true; return false; }
                    action = Media.Command.TOGGLE;
                }
            }
            var operation = switch (action) {
                case PLAY -> scope.object("Play", session, 10);
                case PAUSE -> scope.object("Pause", session, 11);
                case NEXT -> scope.object("Next", session, 16);
                case PREVIOUS -> scope.object("Previous", session, 17);
                case TOGGLE -> scope.object("Play or pause", session, 20);
                case SEEK -> {
                    var line = scope.object("Timeline", session, 8);
                    yield line.address() == 0 ? MemorySegment.NULL
                        : scope.object("Seek", session, 24, scope.wide("Start", line, 6) + position * 10_000L);
                }
            };
            if (operation.address() == 0) return false;
            scope.await(operation, 1500);
            scope.out.set(JAVA_LONG, 0, 0);
            Com.call("Answer", operation, 8, scope.out);
            done[0] = scope.out.get(JAVA_BYTE, 0) != 0;
            return false;
        });
        if (!done[0]) throw new Media.Refused(target.name() + " did not accept that");
    }

    @Override public byte[] art(Media.Session target) throws IOException {
        var result = new byte[1][];
        each((scope, session, key, app) -> {
            if (!key.equals(target.key())) return true;
            var trackOp = scope.object("Track", session, 7);
            if (trackOp.address() == 0) return false;
            var properties = scope.result(trackOp, 1500);
            if (properties.address() == 0) return false;
            // The track may have moved on since the list was read.
            if (!scope.text(properties, 6).equals(target.title())) return false;
            var reference = scope.object("Cover", properties, 15);
            if (reference.address() == 0) return false;
            var openOp = scope.object("Open cover", reference, 6);
            if (openOp.address() == 0) return false;
            var content = scope.result(openOp, 2500);
            if (content.address() == 0) return false;
            var stream = scope.cast(content, STREAM);
            if (stream.address() == 0) return false;
            long size = scope.wide("Cover size", stream, 6);
            if (size <= 0 || size > MAX_ART) return false;
            var reader = scope.object("Reader", scope.factory("Windows.Storage.Streams.DataReader", READER), 6,
                scope.cast(content, INPUT));
            if (reader.address() == 0) return false;
            var load = scope.object("Load cover", reader, 29, (int)size);
            if (load.address() == 0) return false;
            scope.await(load, 2500);
            scope.out.set(JAVA_LONG, 0, 0);
            Com.call("Cover length", load, 8, scope.out);
            int count = scope.out.get(JAVA_INT, 0);
            if (count <= 0 || count > size) return false;
            var bytes = scope.arena.allocate(count);
            Com.call("Read cover", reader, 14, count, bytes);
            result[0] = bytes.toArray(JAVA_BYTE);
            return false;
        });
        return result[0];
    }

    @Override public void close() {
        Com.release(manager);
        manager = null;
        Com.leave();
    }
}
