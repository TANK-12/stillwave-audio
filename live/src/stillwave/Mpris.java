package stillwave;

import java.io.*;
import java.net.*;
import java.net.http.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

/** Linux media players on the session bus, the same ones that the desktop's media keys reach. */
final class Mpris implements Media.Bridge {
    private static final String ROOT = "org.mpris.MediaPlayer2", PLAYER = ROOT + ".Player", OBJECT = "/org/mpris/MediaPlayer2",
        PROPERTIES = "org.freedesktop.DBus.Properties";
    private static final int MAX_ART = 6 << 20;
    /** Covers are only fetched from the services' own picture servers. */
    private static final List<String> COVERS = List.of("i.scdn.co", ".ytimg.com", ".googleusercontent.com", ".ggpht.com", "mosaic.scdn.co");

    private record App(String identity, long pid) {}
    private final DBus bus;
    private final Map<String, App> apps = new HashMap<>();
    private final Map<String, Long> slow = new HashMap<>();
    private final Map<String, String> tracks = new HashMap<>(), covers = new HashMap<>();
    private HttpClient web;
    private final Map<URI, CompletableFuture<byte[]>> downloads = new LinkedHashMap<>();

    Mpris(String address) throws IOException { bus = new DBus(address); }

    /** A sentence for the player when a sandbox hides every other app, or an empty string. */
    static String blocked(Path info) {
        try {
            if (!Files.exists(info)) return "";
            String policy = Files.readString(info);
            return policy.contains(ROOT) || policy.contains("org.mpris.*") || policy.contains("sockets=session-bus") ? ""
                : "The launcher's sandbox hides other players";
        } catch (IOException unreadable) {
            return "";
        }
    }

    static final String UNBLOCK = "flatpak override --user --talk-name='org.mpris.MediaPlayer2.*' org.prismlauncher.PrismLauncher";

    @SuppressWarnings("unchecked")
    private Map<Object, Object> properties(String name, String type) throws IOException {
        var reply = bus.call(name, OBJECT, PROPERTIES, "GetAll", 400, type);
        return !reply.isEmpty() && reply.getFirst() instanceof Map<?, ?> map ? (Map<Object, Object>)map : Map.of();
    }

    private static String text(Map<?, ?> map, String key) {
        Object value = map.get(key);
        if (value instanceof List<?> list) return String.join(", ", list.stream().map(String::valueOf).toList());
        if (value instanceof DBus.Path path) return path.value();
        return value == null ? "" : value.toString();
    }

    private static long number(Map<?, ?> map, String key) {
        return map.get(key) instanceof Number value ? value.longValue() : 0;
    }

    private static boolean flag(Map<?, ?> map, String key) { return Boolean.TRUE.equals(map.get(key)); }

    @Override public List<Media.Session> sessions() throws IOException {
        var names = bus.call("org.freedesktop.DBus", "/org/freedesktop/DBus", "org.freedesktop.DBus", "ListNames", 1500);
        var active = new ArrayList<String>();
        if (!names.isEmpty() && names.getFirst() instanceof List<?> list)
            for (Object name : list) if (name.toString().startsWith(ROOT + ".") && active.size() < 12) active.add(name.toString());
        apps.keySet().retainAll(active);
        tracks.keySet().retainAll(active);
        covers.keySet().retainAll(active);
        var found = new ArrayList<Media.Session>();
        for (String name : active) {
            // playerctld repeats another player.
            if (name.endsWith(".playerctld") || slow.getOrDefault(name, 0L) > Deck.now()) continue;
            try {
                var session = read(name);
                if (session != null) found.add(session);
                slow.remove(name);
            } catch (SocketTimeoutException frozen) {
                slow.put(name, Deck.now() + 15_000);
            } catch (DBus.Refused gone) {
                // It closed between the list and the question.
            }
        }
        return found;
    }

    private Media.Session read(String name) throws IOException {
        var player = properties(name, PLAYER);
        String status = text(player, "PlaybackStatus");
        var data = player.get("Metadata") instanceof Map<?, ?> map ? map : Map.of();
        String title = text(data, "xesam:title"), url = text(data, "xesam:url");
        if (status.equals("Stopped") && title.isBlank() || title.isBlank() && url.isBlank()) return null;
        var app = apps.get(name);
        if (app == null) {
            String identity = text(properties(name, ROOT), "Identity");
            long pid = 0;
            try {
                var reply = bus.call("org.freedesktop.DBus", "/org/freedesktop/DBus", "org.freedesktop.DBus",
                    "GetConnectionUnixProcessID", 400, name);
                if (!reply.isEmpty() && reply.getFirst() instanceof Number number) pid = number.longValue();
            } catch (DBus.Refused hidden) { /* A sandbox may keep process ids private. */ }
            apps.put(name, app = new App(identity, pid));
        }
        if (title.isBlank()) title = url.substring(url.lastIndexOf('/') + 1);
        String id = name.substring(ROOT.length() + 1);
        tracks.put(name, text(data, "mpris:trackid"));
        String cover = text(data, "mpris:artUrl");
        covers.put(name, cover);
        long length = Math.clamp(number(data, "mpris:length") / 1000, 0L, 86_400_000L);
        boolean control = !player.containsKey("CanControl") || flag(player, "CanControl");
        int can = !control ? 0 : (flag(player, "CanPlay") ? Media.PLAY : 0) | (flag(player, "CanPause") ? Media.PAUSE : 0)
            | (flag(player, "CanGoNext") ? Media.NEXT : 0) | (flag(player, "CanGoPrevious") ? Media.PREVIOUS : 0)
            | (flag(player, "CanSeek") && length > 0 ? Media.SEEK : 0);
        String known = id + " " + app.identity;
        return new Media.Session(name, known, app.identity.isBlank() ? Media.friendly(id) : app.identity, title, text(data, "xesam:artist"),
            text(data, "xesam:album"), url.startsWith("http") ? url : "", (int)length,
            (int)Math.clamp(number(player, "Position") / 1000, 0, length > 0 ? length : 86_400_000), Deck.now(), status.equals("Playing"), can, app.pid,
            cover.isBlank() ? "" : cover);
    }

    @Override public void send(Media.Session session, Media.Command command, int position) throws IOException {
        String member = switch (command) {
            case PLAY -> "Play";
            case PAUSE -> "Pause";
            case TOGGLE -> "PlayPause";
            case NEXT -> "Next";
            case PREVIOUS -> "Previous";
            case SEEK -> "SetPosition";
        };
        if (command != Media.Command.SEEK) {
            bus.call(session.key(), OBJECT, PLAYER, member, 1500);
            return;
        }
        String track = tracks.getOrDefault(session.key(), "");
        if (track.startsWith("/")) bus.call(session.key(), OBJECT, PLAYER, member, 1500, new DBus.Path(track), position * 1000L);
        else bus.call(session.key(), OBJECT, PLAYER, "Seek", 1500, (position - session.elapsed(Deck.now())) * 1000L);
    }

    static boolean coverHost(URI uri) {
        String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
        return "https".equalsIgnoreCase(uri.getScheme()) && uri.getUserInfo() == null && uri.getPort() == -1
            && COVERS.stream().anyMatch(known -> known.startsWith(".") ? host.endsWith(known) : host.equals(known));
    }

    @Override public byte[] art(Media.Session session) throws IOException {
        String cover = covers.getOrDefault(session.key(), "");
        if (cover.startsWith("data:image/")) {
            int comma = cover.indexOf(";base64,");
            try { return comma < 0 || cover.length() > MAX_ART ? null : Base64.getDecoder().decode(cover.substring(comma + 8)); }
            catch (IllegalArgumentException broken) { return null; }
        }
        URI uri;
        try { uri = new URI(cover.replace(" ", "%20")); } catch (URISyntaxException broken) { return null; }
        if ("file".equals(uri.getScheme())) {
            if (uri.getPath() == null || uri.getRawAuthority() != null) return null;
            try {
                Path file = Path.of(uri.getPath());
                return Files.isRegularFile(file) && Files.size(file) <= MAX_ART ? Files.readAllBytes(file) : null;
            } catch (IOException | InvalidPathException broken) { return null; }
        }
        if (!coverHost(uri)) return null;
        if (web == null) web = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(4)).followRedirects(HttpClient.Redirect.NEVER).build();
        // Keep the media bus responsive during a slow image request. Remote checks
        // for late artwork again while the same song is on screen.
        var download = downloads.get(uri);
        if (download == null) {
            if (downloads.size() >= 8) {
                var oldest = downloads.keySet().iterator().next();
                downloads.remove(oldest).cancel(true);
            }
            var request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(5)).GET().build();
            var body = HttpResponse.BodyHandlers.limiting(HttpResponse.BodyHandlers.ofByteArray(), MAX_ART);
            download = web.sendAsync(request, body).orTimeout(5, TimeUnit.SECONDS)
                .thenApply(reply -> reply.statusCode() == 200 ? reply.body() : null)
                .exceptionally(failure -> null);
            downloads.put(uri, download);
        }
        if (!download.isDone()) return null;
        var bytes = download.getNow(null);
        if (bytes == null) downloads.remove(uri);
        return bytes;
    }

    @Override public void close() {
        downloads.clear();
        if (web != null) web.shutdownNow();
        bus.close();
    }
}
