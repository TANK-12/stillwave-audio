package stillwave;

import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Official pages only, opened in the person's own app or browser. Nothing is fetched from them. */
final class Links {
    record Link(Media.Source source, URI uri, String kind) {}

    private static final Map<String, Media.Source> HOSTS = Map.of(
        "open.spotify.com", Media.Source.SPOTIFY, "spotify.link", Media.Source.SPOTIFY,
        "youtube.com", Media.Source.YOUTUBE, "www.youtube.com", Media.Source.YOUTUBE, "m.youtube.com", Media.Source.YOUTUBE,
        "youtu.be", Media.Source.YOUTUBE, "music.youtube.com", Media.Source.YTMUSIC);

    static Media.Source source(String url) {
        try {
            String host = url.isBlank() ? null : URI.create(url.trim()).getHost();
            return host == null ? null : HOSTS.get(host.toLowerCase(Locale.ROOT));
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }

    /** Null unless the text is one plain link to a page of these services. */
    static Link parse(String text) {
        if (text == null) return null;
        String value = text.strip();
        if (value.isEmpty() || value.length() > 600 || value.chars().anyMatch(c -> c <= ' ' || c == '\\' || c == '"' || c > 126)) return null;
        if (value.matches("spotify:(track|album|playlist|artist|episode|show):[A-Za-z0-9]{8,40}")) {
            String[] parts = value.split(":");
            value = "https://open.spotify.com/" + parts[1] + "/" + parts[2];
        }
        if (value.regionMatches(true, 0, "http://", 0, 7)) value = value.substring(7);
        if (!value.regionMatches(true, 0, "https://", 0, 8)) {
            if (value.contains("://")) return null;
            value = "https://" + value;
        }
        try {
            var uri = new URI(value);
            var found = source(value);
            if (found == null || uri.getRawUserInfo() != null || uri.getPort() != -1) return null;
            var clean = new URI("https://" + uri.getHost().toLowerCase(Locale.ROOT) + (uri.getRawPath() == null ? "" : uri.getRawPath())
                + (uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery()));
            return new Link(found, clean, kind(clean));
        } catch (URISyntaxException | IllegalArgumentException invalid) {
            return null;
        }
    }

    private static String kind(URI uri) {
        String path = uri.getPath();
        for (String word : List.of("track", "album", "playlist", "artist", "episode", "show"))
            if (path.contains("/" + word + "/")) return word;
        if (path.startsWith("/playlist")) return "playlist";
        if (path.startsWith("/watch") || path.startsWith("/shorts/") || path.startsWith("/live/") || "youtu.be".equals(uri.getHost()))
            return "music.youtube.com".equals(uri.getHost()) ? "track" : "video";
        return "page";
    }

    static URI home(Media.Source source) {
        return URI.create(switch (source) {
            case SPOTIFY -> "https://open.spotify.com/";
            case YTMUSIC -> "https://music.youtube.com/";
            default -> "https://www.youtube.com/";
        });
    }

    static URI search(Media.Source source, String query) {
        String words = URLEncoder.encode(query.strip(), StandardCharsets.UTF_8).replace("+", "%20");
        if (words.isEmpty()) return home(source);
        return URI.create(switch (source) {
            case SPOTIFY -> "https://open.spotify.com/search/" + words;
            case YTMUSIC -> "https://music.youtube.com/search?q=" + words;
            default -> "https://www.youtube.com/results?search_query=" + words;
        });
    }
}
