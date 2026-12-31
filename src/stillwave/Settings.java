package stillwave;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;

final class Settings {
    final Path file;
    final Set<Long> favourites = new HashSet<>();
    int scale = 100, theme, hud = 1, hudX = 98, hudY = 6;
    boolean fade = true, duck = true, venue = true;
    /** Listening to other apps is always a choice, never a default. */
    boolean listen, appOnly = true, live = true, resume = true, solo = true;
    int sensitivity = 100;
    final Map<String, Media.Source> badges = new HashMap<>();
    Deck pocket = new Deck();
    String error = "";

    Settings(Path directory) {
        file = directory.resolve("stillwave.properties");
        if (!Files.exists(file)) return;
        var data = new Properties();
        try (var input = Files.newInputStream(file)) {
            data.load(input);
            scale = number(data, "scale", 100, 60, 140);
            theme = number(data, "theme", 0, 0, 2);
            hud = number(data, "hud", 1, 0, 2);
            hudX = number(data, "hudX", 98, 0, 100);
            hudY = number(data, "hudY", 6, 0, 100);
            fade = Boolean.parseBoolean(data.getProperty("crossfade", "true"));
            duck = Boolean.parseBoolean(data.getProperty("duck", "true"));
            venue = Boolean.parseBoolean(data.getProperty("venue", "true"));
            listen = Boolean.parseBoolean(data.getProperty("listen", "false"));
            appOnly = Boolean.parseBoolean(data.getProperty("listen.app", "true"));
            live = Boolean.parseBoolean(data.getProperty("live", "true"));
            resume = Boolean.parseBoolean(data.getProperty("resume", "true"));
            solo = Boolean.parseBoolean(data.getProperty("solo", "true"));
            sensitivity = number(data, "sensitivity", 100, 0, 200);
            for (String key : data.stringPropertyNames()) if (key.startsWith("badge.")) {
                try { badges.put(key.substring(6), Media.Source.valueOf(data.getProperty(key))); }
                catch (IllegalArgumentException unknown) { /* Another version's badge. */ }
            }
            for (String id : data.getProperty("favourites", "").split(",")) {
                if (!id.isBlank()) favourites.add(Long.parseLong(id));
            }
            var saved = Deck.restore(Base64.getDecoder().decode(data.getProperty("pocket", "")));
            if (saved != null) {
                saved.playing = false;
                if (!resume) saved.seek(0);
                pocket = saved;
            }
        } catch (IOException | IllegalArgumentException invalid) {
            error = "Check config/stillwave.properties";
        }
    }

    private static int number(Properties data, String name, int fallback, int min, int max) {
        return Math.clamp(Integer.parseInt(data.getProperty(name, "" + fallback)), min, max);
    }

    void save() {
        if (error.startsWith("Check")) return;
        var data = new Properties();
        data.setProperty("scale", "" + scale);
        data.setProperty("theme", "" + theme);
        data.setProperty("hud", "" + hud);
        data.setProperty("hudX", "" + hudX);
        data.setProperty("hudY", "" + hudY);
        data.setProperty("crossfade", "" + fade);
        data.setProperty("duck", "" + duck);
        data.setProperty("venue", "" + venue);
        data.setProperty("listen", "" + listen);
        data.setProperty("listen.app", "" + appOnly);
        data.setProperty("live", "" + live);
        data.setProperty("resume", "" + resume);
        data.setProperty("solo", "" + solo);
        data.setProperty("sensitivity", "" + sensitivity);
        badges.forEach((app, source) -> data.setProperty("badge." + app, source.name()));
        data.setProperty("pocket", Base64.getEncoder().encodeToString(pocket.snapshot()));
        data.setProperty("favourites", String.join(",", favourites.stream().map(String::valueOf).toList()));
        try {
            Files.createDirectories(file.getParent());
            Path next = file.resolveSibling("stillwave.properties.tmp");
            try (var output = Files.newOutputStream(next)) {
                data.store(output, "Stillwave Audio");
            }
            Files.move(next, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            error = "";
        } catch (IOException failed) {
            error = "Could not save player settings";
        }
    }
}
