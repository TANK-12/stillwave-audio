package stillwave;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.textures.FilterMode;
import java.util.*;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.*;

/** Colours, pixel icons and the few shapes that the player, its panels and the HUD share. */
final class Paint {
    static final int BASE = 0xff0f1218, DOCK = 0xff11151d, CARD = 0xff141923, LIST = 0xff12161f, WELL = 0xff0c0f15, RAISED = 0xff161b26;
    static final int EDGE = 0xff282f3e, LINE = 0xff222836, RAISED_EDGE = 0xff30384b;
    static final int PAPER = 0xfff4f1ea, SOFT = 0xffb3bbca, MUTED = 0xff959fb3, DISABLED = 0xff828fa8, INK = 0xff101218;
    static final int IDLE = 0xff181e2a, IDLE_EDGE = 0xff252c3b, HOVER = 0xff202737, HOVER_EDGE = 0xff343e54;
    static final int LIVE = 0xff72e8a8, WARM = 0xfff2b866, WARM_FILL = 0xff292014, WARM_EDGE = 0xff8f6632, WARM_TEXT = 0xfff2c98a, DANGER = 0xffff7d73;
    static final int[] DEEP = {0xff7a4136, 0xff3c6e60, 0xff554580};

    enum Icon {
        LOCAL("...######", "...#....#", "...######", "...#....#", "...#....#", ".###..###", "####.####", "####.####", ".##...##."),
        SPOTIFY("....#....", "..#.#.#..", "..#.#.#..", "#.#.#.#.#", "#.#.#.#.#", "#.#.#.#.#", "..#.#.#..", "..#.#.#..", "....#...."),
        YOUTUBE(".........", ".#######.", "#.......#", "#..##...#", "#..###..#", "#..##...#", "#.......#", ".#######.", "........."),
        YTMUSIC("..#####..", ".#.....#.", "#..#....#", "#..##...#", "#..###..#", "#..##...#", "#..#....#", ".#.....#.", "..#####.."),
        OTHER(".........", "#########", "#.......#", "#########", "#.......#", "#.......#", "#.......#", "#########", "........."),
        PLAY(".#.......", ".###.....", ".#####...", ".#######.", ".########", ".#######.", ".#####...", ".###.....", ".#......."),
        PAUSE(".##...##.", ".##...##.", ".##...##.", ".##...##.", ".##...##.", ".##...##.", ".##...##.", ".##...##.", ".##...##."),
        PREVIOUS("##.....#.", "##....##.", "##...###.", "##..####.", "##.#####.", "##..####.", "##...###.", "##....##.", "##.....#."),
        NEXT(".#.....##", ".##....##", ".###...##", ".####..##", ".#####.##", ".####..##", ".###...##", ".##....##", ".#.....##"),
        SHUFFLE("........#..", "###....####", "...#..#.#..", "....##.....", "....##.....", "...#..#.#..", "###....####", "........#.."),
        REPEAT(".......#...", ".#########.", "#......#...", "#..........", "...........", "..........#", "...#......#", ".#########.", "...#......."),
        REPEAT_ONE("......#....", ".########..", "#.....#....", "#.......#..", "#......##..", "........#..", "...#....#..", ".#####..#..", "...#......."),
        LOUD("....#....", "...##..#.", ".####...#", ".####.#.#", ".####.#.#", ".####.#.#", ".####...#", "...##..#.", "....#...."),
        QUIET("....#....", "...##....", ".####....", ".####.#..", ".####.#..", ".####.#..", ".####....", "...##....", "....#...."),
        MUTE("....#....", "...##....", ".####....", ".####.#.#", ".####..#.", ".####.#.#", ".####....", "...##....", "....#...."),
        HEART(".........", ".##...##.", "#..#.#..#", "#...#...#", "#.......#", ".#.....#.", "..#...#..", "...#.#...", "....#...."),
        HEART_FULL(".........", ".##...##.", "#########", "#########", "#########", ".#######.", "..#####..", "...###...", "....#...."),
        ADD("#####....", ".........", "#####....", ".........", "###...#..", ".....###.", "###...#..", ".........", "........."),
        GRIP("##.##", ".....", "##.##", ".....", "##.##"),
        CLOSE("#.....#", ".#...#.", "..#.#..", "...#...", "..#.#..", ".#...#.", "#.....#"),
        SEARCH("..###....", ".#...#...", "#.....#..", "#.....#..", "#.....#..", ".#...##..", "..###.##.", ".......##", "........#"),
        SETTINGS("....#....", ".#.###.#.", "..#####..", ".###.###.", "###...###", ".###.###.", "..#####..", ".#.###.#.", "....#...."),
        WORLD("....#....", ".#..#..#.", "..#...#..", "....#....", "##.###.##", "....#....", "..#...#..", ".#..#..#.", "....#...."),
        EAR("..####...", ".#....#..", "#..##..#.", "#.#..#.#.", "#.#....#.", "...##.#..", "....#.#..", "..#..#...", "...##...."),
        TUNE(".........", "..##.....", "#########", "..##.....", ".........", ".....##..", "#########", ".....##..", "........."),
        SPEAKER(".#######.", "#.......#", "#..###..#", "#.#...#.#", "#.#.#.#.#", "#.#...#.#", "#..###..#", "#.......#", ".#######."),
        OPEN(".....####", ".......##", ".####.#.#", "#....#..#", "#.......#", "#.......#", "#.......#", ".#######."),
        LINK(".....###.", "....#...#", "...#.#..#", "..#...#..", ".#..#.#..", "#...#....", ".###....."),
        FOLDER(".........", ".####....", "#....###.", "#.......#", "#.......#", "#.......#", "#.......#", ".#######."),
        BACK("....#....", "...#.....", "..#......", ".########", "..#......", "...#.....", "....#...."),
        CHECK("........#", ".......#.", "......#..", ".#...#...", "..#.#....", "...#....."),
        LOCK("..###..", ".#...#.", ".#...#.", "#######", "###.###", "#######", "#######"),
        UP("...#...", "..###..", ".#####.", "#######");

        final int width, height;
        /** Horizontal runs as x, y, length. */
        final int[] runs;

        Icon(String... rows) {
            height = rows.length;
            width = Arrays.stream(rows).mapToInt(String::length).max().orElse(0);
            var out = new ArrayList<Integer>();
            for (int y = 0; y < rows.length; y++) for (int x = 0; x < rows[y].length(); x++) {
                if (rows[y].charAt(x) != '#') continue;
                int start = x;
                while (x + 1 < rows[y].length() && rows[y].charAt(x + 1) == '#') x++;
                out.addAll(List.of(start, y, x - start + 1));
            }
            runs = out.stream().mapToInt(Integer::intValue).toArray();
        }
    }

    static Icon icon(Media.Source source) {
        return switch (source) {
            case LOCAL -> Icon.LOCAL;
            case SPOTIFY -> Icon.SPOTIFY;
            case YOUTUBE -> Icon.YOUTUBE;
            case YTMUSIC -> Icon.YTMUSIC;
            case OTHER -> Icon.OTHER;
        };
    }

    static int color(Media.Source source, int accent) {
        return switch (source) {
            case LOCAL -> accent;
            case SPOTIFY -> 0xff63d991;
            case YOUTUBE -> 0xfff07178;
            case YTMUSIC -> 0xfff59a6e;
            case OTHER -> 0xff89b7e8;
        };
    }

    final GuiGraphicsExtractor canvas;
    final Font font;

    Paint(GuiGraphicsExtractor canvas) {
        this.canvas = canvas;
        font = Minecraft.getInstance().font;
    }

    static int alpha(int color, double part) { return color & 0xffffff | (int)Math.round((color >>> 24) * Math.clamp(part, 0, 1)) << 24; }

    static int mix(int a, int b, double part) {
        int out = 0;
        for (int shift = 0; shift < 32; shift += 8)
            out |= (int)Math.round((a >>> shift & 255) * (1 - part) + (b >>> shift & 255) * part) << shift;
        return out;
    }

    void rect(int x, int y, int width, int height, int color) {
        if (width > 0 && height > 0 && color >>> 24 != 0) canvas.fill(x, y, x + width, y + height, color);
    }

    void tile(int x, int y, int width, int height, int color) {
        rect(x + 1, y, width - 2, 1, color);
        rect(x, y + 1, width, height - 2, color);
        rect(x + 1, y + height - 1, width - 2, 1, color);
    }

    void frame(int x, int y, int width, int height, int color) {
        rect(x + 1, y, width - 2, 1, color);
        rect(x + 1, y + height - 1, width - 2, 1, color);
        rect(x, y + 1, 1, height - 2, color);
        rect(x + width - 1, y + 1, 1, height - 2, color);
    }

    void box(int x, int y, int width, int height, int fill, int edge) {
        tile(x, y, width, height, fill);
        frame(x, y, width, height, edge);
    }

    void icon(Icon icon, int x, int y, int color) {
        for (int i = 0; i < icon.runs.length; i += 3) rect(x + icon.runs[i], y + icon.runs[i + 1], icon.runs[i + 2], 1, color);
    }

    void middle(Icon icon, int x, int y, int width, int height, int color) {
        icon(icon, x + (width - icon.width) / 2, y + (height - icon.height) / 2, color);
    }

    void text(String value, int x, int y, int color) { if (!value.isEmpty()) canvas.text(font, value, x, y, color, false); }

    int width(String value) { return font.width(value); }

    /** Whole glyphs only, with an ellipsis when something had to go. */
    String fit(String value, int width) {
        if (font.width(value) <= width) return value;
        int room = width - font.width("…");
        return room <= 0 ? "" : font.plainSubstrByWidth(value, room).stripTrailing() + "…";
    }

    void text(String value, int x, int y, int width, int color) { text(fit(value, width), x, y, color); }
    void right(String value, int x, int y, int color) { text(value, x - font.width(value), y, color); }

    void center(String value, int x, int y, int width, int color) {
        String shown = fit(value, width);
        text(shown, x - font.width(shown) / 2, y, color);
    }

    void large(String value, int x, int y, int color) {
        canvas.pose().pushMatrix();
        canvas.pose().translate(x, y).scale(2);
        text(value, 0, 0, color);
        canvas.pose().popMatrix();
    }

    /** Twice the size when the whole text fits in that many lines, else plain. Gives the height used. */
    int title(String value, int x, int y, int width, int most, int color) {
        var big = lines(value, width / 2, most);
        boolean fits = !big.isEmpty() && !big.getLast().endsWith("…");
        var shown = fits ? big : lines(value, width, 3);
        for (int i = 0; i < shown.size(); i++) if (fits) large(shown.get(i), x, y + 20 * i, color); else text(shown.get(i), x, y + 12 * i, color);
        return shown.size() * (fits ? 20 : 12);
    }

    /** Up to the given number of lines, broken between words, the last one with an ellipsis. */
    List<String> lines(String value, int width, int most) {
        var out = new ArrayList<String>();
        String rest = value.strip();
        while (!rest.isEmpty() && out.size() < most) {
            if (font.width(rest) <= width || out.size() == most - 1) { out.add(fit(rest, width)); break; }
            String line = font.plainSubstrByWidth(rest, width);
            int space = line.lastIndexOf(' ');
            if (space > 0 && rest.length() > line.length() && rest.charAt(line.length()) != ' ') line = line.substring(0, space);
            if (line.isEmpty()) break;
            out.add(line.stripTrailing());
            rest = rest.substring(line.length()).stripLeading();
        }
        return out;
    }

    void pulse(int x, int y, int size, boolean live) { pulse(x, y, size, live, LIVE); }

    void pulse(int x, int y, int size, boolean live, int color) {
        double beat = .775 + .225 * Math.sin(Deck.now() * 2 * Math.PI / 1800);
        rect(x, y, size, size, live ? alpha(color, beat) : MUTED);
    }

    void toggle(int x, int y, boolean on, int color, boolean hot) {
        box(x, y, 26, 14, on ? mix(BASE, color, hot ? .55 : .45) : hot ? HOVER : WELL, on ? alpha(color, .8) : HOVER_EDGE);
        tile(on ? x + 14 : x + 2, y + 2, 10, 10, on ? mix(color, PAPER, .55) : hot ? SOFT : MUTED);
    }

    // The covers of songs without a picture. One seed always gives the same cover.
    private static final int[][] PALETTES = {
        {0xff3a2324, 0xff181318, 0xffff957c, 0xff5c2f2d}, {0xff1a3332, 0xff11181c, 0xff92e1ca, 0xff274f4c}, {0xff2a223d, 0xff14131e, 0xffc3acff, 0xff433468},
        {0xff382c1d, 0xff181410, 0xffe8bc79, 0xff594426}, {0xff1e2a3b, 0xff11151d, 0xff89b7e8, 0xff2e425e}, {0xff223026, 0xff121714, 0xff9cd498, 0xff354c3b}};

    static int seed(String text) {
        int hash = 0x811c9dc5;
        for (byte part : text.toLowerCase(Locale.ROOT).getBytes(java.nio.charset.StandardCharsets.UTF_8)) hash = (hash ^ part & 255) * 0x01000193;
        return hash ^ hash >>> 15;
    }

    static int tint(int seed, Media.Source source) { return palette(seed, source)[2]; }

    private static int[] palette(int seed, Media.Source source) {
        return PALETTES[switch (source) {
            case SPOTIFY -> 5;
            case YOUTUBE -> 0;
            case YTMUSIC -> 3;
            case OTHER -> 4;
            case LOCAL -> Math.floorMod(seed, 6);
        }];
    }

    void fallback(int x, int y, int size, int seed, Media.Source source) {
        int[] color = palette(seed, source);
        canvas.fillGradient(x, y, x + size, y + size, color[0], color[1]);
        int motif = seed >>> 3 & 3, unit = Math.max(1, size / 24);
        switch (motif) {
            case 0 -> {
                // A record made of steps.
                for (int ring = 0; ring < 3; ring++) disc(x + size / 2, y + size / 2, size * (31 - ring * 9) / 100, ring == 1 ? mix(color[3], color[1], .45) : color[3]);
                disc(x + size / 2, y + size / 2, Math.max(2, size * 8 / 100), color[2]);
            }
            case 1 -> {
                int[] tops = {24, 46, 68};
                for (int i = 0; i < 3; i++) {
                    int width = size * (42 + (seed >>> 6 + i * 4 & 15) * 2) / 100, left = i == 1 ? size - width : 0;
                    rect(x + left, y + size * tops[i] / 100, width, Math.max(2, size * 11 / 100), i == 1 ? alpha(color[2], .85) : i == 0 ? color[3] : alpha(color[2], .38));
                }
            }
            case 2 -> {
                int line = y + size * 64 / 100;
                canvas.fillGradient(x, y, x + size, line, color[0], color[3]);
                disc(x + size * (36 + (seed >>> 6 & 7) * 4) / 100, line - size * 15 / 100, size * 13 / 100, color[2]);
                rect(x, line, size, y + size - line, color[1]);
                rect(x, line, size, unit, alpha(color[2], .8));
                for (int i = 1; i < 4; i++) rect(x + size * (10 + 9 * i) / 100, line + i * size * 8 / 100, size * (70 - 16 * i) / 100, unit, alpha(color[2], .32 - .07 * i));
            }
            default -> {
                int width = Math.max(1, size * 10 / 100), gap = Math.max(1, size * 5 / 100), left = x + (size - 5 * width - 4 * gap) / 2;
                for (int i = 0; i < 5; i++) {
                    int height = size * (28 + (seed >>> 5 + i * 3 & 7) * 7) / 100, bottom = y + size * 84 / 100;
                    rect(left + i * (width + gap), bottom - height, width, height, color[3]);
                    rect(left + i * (width + gap), bottom - height, width, Math.max(1, size * 3 / 100), color[2]);
                }
            }
        }
    }

    private void disc(int cx, int cy, int radius, int color) {
        int step = Math.max(1, radius / 9);
        for (int dy = -radius; dy < radius; dy += step) {
            double middle = dy + step * .5;
            int half = (int)Math.round(Math.sqrt(Math.max(0, radius * radius - middle * middle)) / step) * step;
            rect(cx - half, cy + dy, half * 2, Math.min(step, radius - dy), color);
        }
    }

    void cover(Covers.Cover cover, boolean thumb, int x, int y, int size, int seed, Media.Source source) {
        var view = cover == null ? null : cover.view(thumb);
        if (view == null) fallback(x, y, size, seed, source);
        else canvas.blit(view, RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR), x, y, x + size, y + size, 0, 1, 0, 1);
        if (size >= 60) rect(x, y, size, 1, 0x18ffffff);
    }
}
