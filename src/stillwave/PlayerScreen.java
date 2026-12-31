package stillwave;

import com.mojang.blaze3d.platform.InputConstants;
import java.util.*;
import java.util.function.DoubleConsumer;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.*;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;

import stillwave.Media.Source;
import stillwave.Paint.Icon;

/** The player. One layout solver for every size, drawn in its own pixel scale. */
final class PlayerScreen extends Screen {
    static final int[] ACCENTS = {0xffff957c, 0xff92e1ca, 0xffc3acff};
    static final String[] THEMES = {"Ember", "Tide", "Dusk"};
    static final String[] HUD = {"Off", "Fade", "Always"};
    static final String[] REPEAT = {"Off", "All", "One"};
    static final String[][] KEYS = {{"Space", "Play or pause"}, {"Left / Right", "Seek 5 seconds"}, {"N / P", "Next or previous"},
        {"Up / Down", "Choose a song"}, {"Enter", "Play it"}, {"/", "Search"}, {"Q", "Add to queue"}, {"F", "Favourite"},
        {"Alt Up / Down", "Move in queue"}, {"Delete", "Take off queue"}, {"M", "Mute"}, {"S / R", "Shuffle, repeat"},
        {"- / =", "Volume"}, {"Ctrl - / =", "Player size"}, {"1 to 4", "Source"}, {"Tab", "Next list"}, {"L", "Hear other apps"}, {"Esc", "Close"}};
    enum Tab { SONGS("Songs"), GROUPS("Playlists"), FAVOURITES("Favourites"), QUEUE("Queue"); final String label; Tab(String label) { this.label = label; } }
    private enum Kind { TRACK, QUEUED, NEXT, HEADER }
    private enum Typing { NONE, SEARCH, ASK }

    record Hit(String name, int x, int y, int w, int h, Runnable action, DoubleConsumer slide) {
        boolean contains(double px, double py) { return px >= x && py >= y && px < x + w && py < y + h; }
        void drag(double px) { slide.accept(Math.clamp((px - x) / w, 0, 1)); }
    }
    private record Row(Kind kind, Library.Track track, int at, String label) {}

    final Client client;
    final Screen parent;
    final Settings prefs;
    final BlockPos speaker;
    final List<Hit> hits = new ArrayList<>();
    private Paint paint;
    int w, h, accent;
    float zoom, left, top;
    private double mx, my, pointerX, pointerY;
    Hit dragging;
    Deck deck;
    int channel;
    double seekPreview = -1;
    private long lastEdit;

    Source view = Source.LOCAL;
    Tab tab = Tab.SONGS;
    Library.Group group;
    String query = "", ask = "";
    private Typing typing = Typing.NONE;
    boolean preferences, tuning, moving, setup;
    double scroll, maxScroll, preferenceScroll, maxPreference;
    int cursor = -1;
    int grab = -1, dropAt = -1;
    private double grabY;
    private boolean lifted, shift, reveal;
    private int savedHudX, savedHudY;
    private String tip = "", tipOwner = "", toast = "";
    private long tipSince, toastUntil, lastFrame;
    private final Meter meter;
    private List<Library.Track> found = List.of();
    private String foundKey = "";
    private Object foundView;
    private List<Row> rows = List.of();
    private int listTop, listHeight;

    PlayerScreen(Client client, Screen parent, BlockPos speaker) {
        super(Component.literal("Stillwave Audio"));
        this.client = client;
        this.parent = parent;
        this.speaker = speaker;
        prefs = client.settings;
        meter = client.meter;
        sync();
        if (speaker == null) {
            var current = prefs.live ? client.remote.current() : null;
            view = current != null && !deck.playing ? client.remote.source(current) : client.lastView;
            if (view == Source.OTHER && current == null) view = Source.LOCAL;
        } else setup = !Venue.host(speaker);
        client.library.refreshIfOld();
    }

    void sync() {
        var room = speaker == null ? null : client.rooms.boxes.get(speaker);
        if (room != null) {
            deck = room.deck();
            channel = room.link();
        } else if (speaker == null) deck = prefs.pocket;
    }

    @Override public boolean isPauseScreen() { return false; }
    @Override public boolean isInputCaptured() { return typing != Typing.NONE; }
    @Override public void onClose() { minecraft.gui.setScreen(parent); }
    @Override public void removed() {
        type(Typing.NONE);
        client.lastView = speaker == null ? view : client.lastView;
        prefs.save();
    }

    @Override public void tick() {
        if (speaker == null) return;
        if (!client.rooms.boxes.containsKey(speaker) || minecraft.player == null ||
                minecraft.player.distanceToSqr(speaker.getX() + .5, speaker.getY() + .5, speaker.getZ() + .5) > 36) {
            onClose();
        } else if (dragging == null && grab < 0 && Deck.now() - lastEdit > 150) sync();
    }

    // ---------------------------------------------------------------- actions

    void changed(boolean transport, boolean fade) {
        if (speaker != null) {
            lastEdit = Deck.now();
            client.rooms.send(speaker, channel, deck);
        } else if (transport) {
            client.play(fade);
            if (deck.playing) client.focus();
        }
    }

    void say(String message) {
        toast = message;
        toastUntil = Deck.now() + 2500;
    }

    List<Library.Track> filtered() {
        var library = client.library.view;
        String key = tab + "\n" + query + "\n" + prefs.favourites.hashCode() + "\n" + (group == null ? "" : group.kind() + group.name());
        if (key.equals(foundKey) && library == foundView) return found;
        if (group != null) group = library.groups().stream().filter(next -> next.name().equals(group.name()) && next.kind().equals(group.kind())).findFirst().orElse(null);
        var base = tab == Tab.GROUPS && group != null ? group.tracks() : library.tracks().stream()
            .filter(track -> tab != Tab.FAVOURITES || prefs.favourites.contains(track.song().id())).toList();
        var list = query.isBlank() ? base : base.stream().filter(track -> track.matches(query)).toList();
        // Albums and folders count only when no song or artist fits.
        if (list.isEmpty() && !query.isBlank()) list = base.stream().filter(track -> track.belongs(query)).toList();
        found = list;
        foundKey = key;
        foundView = library;
        return list;
    }

    void select(Library.Track track) {
        deck.choose(track.song(), filtered().stream().map(Library.Track::song).toList());
        changed(true, true);
    }

    void queue(Library.Track track, boolean next) {
        if (deck.queue.size() >= Deck.LIMIT && !deck.queue.contains(track.song())) {
            say("Queue full. Remove a song first");
            return;
        }
        if (next) deck.enqueue(track.song()); else deck.enqueueLast(track.song());
        changed(false, false);
        say(next ? "Plays next: " + track.title() : "Added to queue: " + track.title());
    }

    void favourite(Library.Track track) {
        long id = track.song().id();
        if (!prefs.favourites.remove(id)) prefs.favourites.add(id);
    }

    private Media.Session seen(Source source) { return prefs.live ? client.remote.find(source) : null; }
    private Media.Session session() { return view == Source.LOCAL || speaker != null ? null : seen(view); }

    void toggle() {
        var session = session();
        if (view != Source.LOCAL && speaker == null) {
            if (session != null) client.toggle(session);
            return;
        }
        if (deck.song == null && deck.queue.isEmpty()) {
            var list = filtered();
            if (list.isEmpty()) list = client.library.view.tracks();
            if (!list.isEmpty()) select(list.getFirst());
        } else {
            deck.toggle();
            changed(true, false);
        }
    }

    void step(int direction) {
        var session = session();
        if (view != Source.LOCAL && speaker == null) {
            if (session == null) return;
            if (session.allows(direction < 0 ? Media.PREVIOUS : Media.NEXT)) client.remote.send(session, direction < 0 ? Media.Command.PREVIOUS : Media.Command.NEXT, 0);
            else say(session.name() + " has no " + (direction < 0 ? "previous" : "next") + " button now");
            return;
        }
        if (deck.song == null && deck.queue.isEmpty()) {
            var list = filtered();
            if (!list.isEmpty()) select(direction < 0 ? list.getLast() : list.get(Math.min(1, list.size() - 1)));
            return;
        }
        if (direction < 0) deck.back(); else deck.next(false);
        changed(true, true);
    }

    void seek(int position) {
        var session = session();
        if (view != Source.LOCAL && speaker == null) {
            if (session != null && session.allows(Media.SEEK)) client.remote.send(session, Media.Command.SEEK, Math.clamp(position, 0, session.length()));
            return;
        }
        if (deck.song == null) return;
        deck.seek(position);
        changed(true, false);
    }

    private int elapsed() {
        var session = session();
        return session != null ? session.elapsed(Deck.now()) : deck.elapsed();
    }

    private void cancelDrag() {
        grab = dropAt = -1;
        lifted = false;
        dragging = null;
        seekPreview = -1;
    }

    void show(Source next) {
        view = next;
        tuning = false;
        cancelDrag();
        type(Typing.NONE);
    }

    void show(Tab next) {
        tab = next;
        group = null;
        query = "";
        scroll = 0;
        cursor = -1;
        reveal = false;
        cancelDrag();
        type(Typing.NONE);
    }

    void listen(boolean on) {
        prefs.listen = on;
        if (on && !client.explained) {
            client.explained = true;
            tuning = true;
        }
    }

    void open(Source source, String words) {
        var link = Links.parse(words);
        if (link != null) view = link.source();
        var target = link != null ? link.uri() : Links.search(source, words);
        client.browse(target);
        say("Opening " + (link != null ? link.source() : source).label);
        type(Typing.NONE);
    }

    void paste() {
        var link = Links.parse(minecraft.keyboardHandler.getClipboard());
        if (link == null) say("Copy a Spotify, YouTube or YouTube Music link first");
        else open(link.source(), link.uri().toString());
    }

    static String time(long ms) {
        long seconds = Math.max(0, ms / 1000);
        String tail = (seconds % 60 < 10 ? ":0" : ":") + seconds % 60;
        return seconds < 3600 ? seconds / 60 + tail : seconds / 3600 + (seconds / 60 % 60 < 10 ? ":0" : ":") + seconds / 60 % 60 + tail;
    }

    // ---------------------------------------------------------------- building blocks

    private boolean hit(String name, int x, int y, int width, int height, Runnable action, DoubleConsumer slide) {
        var area = new Hit(name, x, y, width, height, action, slide);
        hits.add(area);
        return area.contains(mx, my);
    }

    private void tip(boolean hot, String owner, String text) {
        if (!hot || text.isEmpty()) return;
        if (!owner.equals(tipOwner)) { tipOwner = owner; tipSince = Deck.now(); }
        tip = text;
    }

    private boolean button(String name, String label, Icon icon, int x, int y, int width, int height, boolean enabled, Runnable action) {
        boolean hot = enabled && hit(name, x, y, width, height, action, null);
        paint.box(x, y, width, height, !enabled ? 0xff131720 : hot ? Paint.HOVER : Paint.IDLE, !enabled ? 0xff1d222e : hot ? Paint.HOVER_EDGE : Paint.IDLE_EDGE);
        int color = !enabled ? Paint.DISABLED : hot ? Paint.PAPER : 0xffc8cedb;
        int glyph = icon == null ? 0 : icon.width + (label.isEmpty() ? 0 : 6);
        String text = paint.fit(label, width - 10 - glyph);
        int start = x + (width - glyph - paint.width(text)) / 2;
        if (icon != null) paint.icon(icon, start, y + (height - icon.height) / 2, color);
        paint.text(text, start + glyph, y + (height - 8) / 2, color);
        return hot;
    }

    private boolean glyph(String name, String help, Icon icon, int x, int y, int size, int idle, int hover, Runnable action) {
        boolean hot = hit(name, x, y, size, size, action, null);
        if (hot) paint.tile(x, y, size, size, Paint.HOVER);
        paint.middle(icon, x, y, size, size, hot ? hover : idle);
        tip(hot, name, help);
        return hot;
    }

    private void slider(String name, int x, int y, int width, double ratio, int color, DoubleConsumer action) {
        boolean hot = hit(name, x, y - 9, width, 19, null, action) || dragging != null && dragging.name.equals(name);
        int head = (int)Math.round((width - 1) * Math.clamp(ratio, 0, 1));
        paint.rect(x, y - 1, width, 3, 0xff2a3142);
        paint.rect(x, y - 1, head, 3, color);
        int size = hot ? 9 : 7;
        paint.tile(Math.clamp(x + head - size / 2, x, x + width - size), y - size / 2, size, size, hot ? Paint.PAPER : Paint.mix(color, Paint.PAPER, .35));
    }

    private void field(String name, Typing kind, String value, String empty, int x, int y, int width, int height, Icon icon) {
        boolean active = typing == kind, hot = hit(name, x, y, width - (value.isEmpty() ? 0 : height), height, () -> type(kind), null);
        paint.box(x, y, width, height, Paint.WELL, active ? Paint.alpha(accent, .75) : hot ? Paint.HOVER_EDGE : Paint.IDLE_EDGE);
        if (icon != null) paint.icon(icon, x + 8, y + (height - icon.height) / 2, active ? accent : Paint.MUTED);
        int start = x + (icon == null ? 9 : 24), room = x + width - start - (value.isEmpty() ? 8 : height + 2), ty = y + (height - 8) / 2;
        if (value.isEmpty() && !active) paint.text(empty, start, ty, room, Paint.MUTED);
        else {
            String shown = paint.width(value) <= room - 3 ? value : font.plainSubstrByWidth(value, room - 3, true);
            paint.text(shown, start, ty, Paint.PAPER);
            if (active && Deck.now() / 500 % 2 == 0) paint.rect(start + paint.width(shown) + 1, ty - 1, 1, 10, accent);
        }
        if (!value.isEmpty()) glyph("Clear " + name, "Clear", Icon.CLOSE, x + width - height + 2, y + 2, height - 4, Paint.MUTED, Paint.PAPER, () -> {
            if (kind == Typing.SEARCH) { query = ""; scroll = 0; } else ask = "";
        });
    }

    private void chip(String text, boolean live, Source source, int x, int y, int most) {
        int color = Paint.color(source, accent);
        String label = paint.fit(text, most - 36);
        paint.box(x, y, paint.width(label) + 36, 20, Paint.alpha(color, .13), Paint.alpha(color, .4));
        paint.pulse(x + 8, y + 8, 4, live, color);
        paint.icon(Paint.icon(source), x + 17, y + 5, color);
        paint.text(label, x + 30, y + 6, Paint.PAPER);
    }

    private boolean primaryButton(String name, String label, int x, int y, int width, int height, Runnable action) {
        boolean hot = hit(name, x, y, width, height, action, null);
        paint.tile(x, y, width, height, hot ? Paint.mix(accent, Paint.PAPER, .25) : accent);
        paint.center(label, x + width / 2, y + (height - 8) / 2, width - 10, Paint.INK);
        return hot;
    }

    // ---------------------------------------------------------------- frame

    @Override public void extractRenderState(GuiGraphicsExtractor graphics) {
        paint = new Paint(graphics);
        hits.clear();
        tip = "";
        accent = ACCENTS[prefs.theme];
        client.covers.sweep();
        client.remote.watch();
        long now = Deck.now();
        double passed = Math.clamp((now - lastFrame) / 1000.0, 0, .1);
        lastFrame = now;
        graphics.fill(0, 0, width, height, 0xb806080c);
        if (moving) {
            Hud.draw(client, graphics, true);
            graphics.centeredText(font, "Drag Now playing  ·  Enter to save  ·  Esc to cancel", width / 2, height / 2, Paint.PAPER);
            return;
        }
        if (deck == null) return;
        int gui = minecraft.getWindow().getGuiScale();
        // Keep the default pixel grid crisp at 1080p and 1440p.
        float physical = Math.max(1f, Math.round(Math.min(width * gui / 865f, height * gui / 500f) * 2) / 2f);
        float target = physical * prefs.scale / 100f;
        // Snap near-1x fractional scales (e.g. 60% at 1080p) to crisp 1:1 physical pixels so 1px bitmap stems stay intact.
        if (target > 1f && target <= 1.25f) target = 1f;
        // At subpixel sizes shrink the panel and reflow instead of dropping glyph strokes.
        zoom = Math.min(Math.min(width / 492f, height / 322f), Math.max(1f, target) / gui);
        w = Math.min(Math.max(480, Math.round(844 * Math.min(target, 1f))), (int)(width / zoom) - 12);
        h = Math.min(Math.max(310, Math.round(492 * Math.min(target, 1f))), (int)(height / zoom) - 12);
        left = (width - w * zoom) / 2;
        top = (height - h * zoom) / 2;
        pointerX = (graphics.mouseX() - left) / zoom;
        pointerY = (graphics.mouseY() - top) / zoom;
        boolean compact = compact();
        int popX = tuningX(), popY = tuningY();
        boolean covered = preferences || tuning && pointerX >= popX && pointerX < popX + tuningWidth() && pointerY >= popY && pointerY < popY + 208;
        mx = covered ? -9999 : pointerX;
        my = covered ? -9999 : pointerY;
        var pose = graphics.pose();
        pose.pushMatrix();
        pose.translate(left, top).scale(zoom);
        paint.tile(-2, 2, w + 4, h + 2, 0x70030408);
        paint.box(0, 0, w, h, Paint.BASE, Paint.EDGE);
        header(compact);
        int footer = h - (compact ? 62 : 74), body = compact ? 41 : 54, bottom = footer - (compact ? 5 : 8);
        if (compact && tuning) paint.tile(1, 35, w - 2, footer - 35, Paint.BASE);
        else if (speaker != null) speaker(compact, body, bottom - body, passed);
        else if (view == Source.LOCAL) local(compact, body, bottom - body, passed);
        else live(compact, body, bottom - body);
        footer(compact, footer);
        if (tuning && !preferences) {
            graphics.nextStratum();
            mx = pointerX;
            my = pointerY;
            paint.tile(1, compact ? 35 : 45, w - 2, h - (compact ? 36 : 46), 0x80050709);
            graphics.nextStratum();
            tune(popX, popY);
        }
        if (compact && Deck.now() < toastUntil && !preferences && !tuning) {
            paint.rect(10, footer + 39, 4, 4, accent);
            paint.text(toast, 19, footer + 37, w / 2 - 96, Paint.PAPER);
        }
        if (preferences) {
            graphics.nextStratum();
            mx = pointerX;
            my = pointerY;
            hits.clear();
            preferences(compact);
        }
        if (tip.isEmpty()) tipOwner = "";
        else if (dragging == null && !lifted && now - tipSince > 350) {
            graphics.nextStratum();
            tip = paint.fit(tip, w - 18);
            int size = paint.width(tip) + 14, x = Math.clamp((int)pointerX + 8, 2, Math.max(2, w - size - 2));
            int y = pointerY > h - 34 ? (int)pointerY - 24 : (int)pointerY + 14;
            paint.box(x, y, size, 18, Paint.RAISED, Paint.RAISED_EDGE);
            paint.text(tip, x + 7, y + 5, Paint.PAPER);
        }
        pose.popMatrix();
    }

    boolean compact() { return w < 640 || h < 390; }
    private boolean compactSpeaker(boolean compact) { return compact || h < 484; }

    private void header(boolean compact) {
        int height = compact ? 34 : 44, y = compact ? 5 : 9, tall = compact ? 24 : 28;
        paint.tile(1, 1, w - 2, height, Paint.DOCK);
        paint.rect(0, height + 1, w, 1, Paint.LINE);
        int close = w - tall - (compact ? 8 : 12), gear = close - tall - (compact ? 4 : 6);
        glyph("Done", "Close", Icon.CLOSE, close, y, tall, 0xffc8cedb, Paint.PAPER, this::onClose);
        glyph("Settings", "Settings and shortcuts", Icon.SETTINGS, gear, y, tall, 0xffc8cedb, Paint.PAPER, () -> { preferences = true; tuning = false; cancelDrag(); type(Typing.NONE); });
        int from = compact ? 8 : 12, limit = gear - 8;
        if (speaker != null) {
            if (Venue.host(speaker)) {
                int width = Math.min(130, (limit - from) / 2);
                button("Radio", "Radio", Icon.SHUFFLE, from, y, width, tall, true, () -> {
                    var list = client.library.view.tracks().stream().map(Library.Track::song).toList();
                    if (list.isEmpty()) { say("Add a local track first"); return; }
                    deck.shuffle = true;
                    deck.repeat = 1;
                    deck.choose(list.get(new Random().nextInt(list.size())), list);
                    changed(true, false);
                });
                String route = Venue.route(speaker);
                button("Output", route, Icon.SPEAKER, from + width + 6, y, limit - from - width - 6, tall, true, Venue::toggle);
                return;
            }
            boolean twoTab = compactSpeaker(compact);
            String name = channel == 0 ? "Speaker, solo" : "Speaker, channel " + channel;
            int wide = Math.min(paint.width(name) + 34, limit - from - (twoTab ? 120 : 0));
            paint.box(from, y, wide, tall, Paint.IDLE, Paint.LINE);
            paint.icon(Icon.SPEAKER, from + 10, y + (tall - 9) / 2, accent);
            paint.text(name, from + 26, y + (tall - 8) / 2, wide - 32, Paint.PAPER);
            if (twoTab) for (int i = 0; i < 2; i++) {
                boolean on = setup == (i == 0);
                int at = from + wide + 8 + i * 56;
                String word = i == 0 ? "Setup" : "Songs";
                boolean hot = hit(word, at, y, 54, tall, () -> { setup = word.equals("Setup"); type(Typing.NONE); }, null);
                if (on || hot) paint.tile(at, y, 54, tall, on ? 0xff1d2332 : Paint.IDLE);
                if (on) paint.rect(at + 3, y + tall - 2, 48, 2, accent);
                paint.center(word, at + 27, y + (tall - 8) / 2, 50, on || hot ? Paint.PAPER : Paint.SOFT);
            }
            return;
        }
        // The switch that lets the world hear everything else.
        boolean heard = hearingApps();
        var state = client.listener.state();
        String label = heard ? "Listening" : prefs.listen && state == Listener.State.PROBLEM ? "Cannot hear" : prefs.listen ? "Waiting" : "Hear apps";
        int size = Math.min(w - 302, 180);
        if (heard) {
            var active = client.remote.current();
            String source = !prefs.appOnly ? "All apps" : active == null ? client.listener.app() : client.remote.source(active).label;
            if (source.equals("YouTube Music")) source = "YT Music";
            label += "  ·  " + source;
        }
        size = Math.min(size, Math.max(paint.width("Cannot hear"), paint.width(label)) + 62);
        int x = gear - size - (compact ? 4 : 6);
        limit = x - 8;
        boolean over = hit("World", x, y, size - 34, tall, () -> tuning = !tuning, null);
        int shade = heard ? Paint.LIVE : prefs.listen ? Paint.WARM : 0;
        paint.box(x, y, size, tall, shade != 0 ? Paint.alpha(shade, over ? .2 : .13) : over ? Paint.HOVER : Paint.IDLE, shade != 0 ? Paint.alpha(shade, .45) : over ? Paint.HOVER_EDGE : Paint.IDLE_EDGE);
        if (heard) paint.pulse(x + 10, y + tall / 2 - 2, 5, true);
        else paint.icon(Icon.EAR, x + 8, y + (tall - 9) / 2, shade != 0 ? shade : over ? Paint.PAPER : Paint.SOFT);
        paint.text(label, x + 20, y + (tall - 8) / 2, size - 57, shade != 0 ? shade : over ? Paint.PAPER : 0xffc8cedb);
        if (!tuning) tip(over, "World", "What the world reacts to");
        boolean flip = hit("Listen", x + size - 32, y, 32, tall, () -> listen(!prefs.listen), null);
        paint.toggle(x + size - 31, y + (tall - 14) / 2, prefs.listen, shade != 0 ? shade : Paint.LIVE, flip);
        if (!tuning) tip(flip, "Listen", prefs.listen ? "Stop listening" : "Let the world react to Spotify, YouTube and other apps");
        var sources = new ArrayList<>(List.of(Source.LOCAL, Source.SPOTIFY, Source.YOUTUBE, Source.YTMUSIC));
        var other = seen(Source.OTHER);
        if (other != null || view == Source.OTHER) sources.add(Source.OTHER);
        int gap = compact ? 4 : 6, words = sources.stream().mapToInt(source -> paint.width(name(source, other)) + 35 + gap).sum();
        boolean icons = words > limit - from;
        for (var source : sources) {
            boolean on = source == view;
            String text = icons && !on ? "" : icons && source == Source.YTMUSIC ? "YT Music" : name(source, other);
            if (icons && on) text = paint.fit(text, limit - from - (sources.size() - sources.indexOf(source) - 1) * (26 + gap) - 35);
            int wide = text.isEmpty() ? 26 : paint.width(text) + 35, color = Paint.color(source, accent);
            boolean hot = hit(source.label, from, y, wide, tall, () -> show(source), null);
            if (on || hot) paint.box(from, y, wide, tall, on ? Paint.alpha(color, .16) : Paint.HOVER, on ? Paint.alpha(color, .55) : Paint.HOVER_EDGE);
            paint.icon(Paint.icon(source), from + (text.isEmpty() ? 8 : 10), y + (tall - 9) / 2, on || hot ? color : Paint.mix(color, Paint.PAPER, .24));
            paint.text(text, from + 25, y + (tall - 8) / 2, on ? Paint.PAPER : hot ? Paint.PAPER : Paint.SOFT);
            if (text.isEmpty()) tip(hot, source.label, name(source, other));
            var session = source == Source.LOCAL ? null : seen(source);
            boolean plays = source == Source.LOCAL ? prefs.pocket.playing : session != null && session.playing();
            if (plays || session != null) {
                paint.rect(from + wide - 8, y + 3, 6, 6, Paint.DOCK);
                paint.pulse(from + wide - 7, y + 4, 4, plays, color);
            }
            from += wide + gap;
        }
    }

    private boolean hearingApps() {
        return prefs.listen && client.listener.state() == Listener.State.LISTENING && (!prefs.appOnly || client.remote.current() != null);
    }

    private String name(Source source, Media.Session other) {
        return source == Source.OTHER ? paint.fit(other == null ? "Other app" : other.name(), 70) : source.label;
    }

    // ---------------------------------------------------------------- local music

    private Library.Track now() {
        var track = client.library.lookup(deck.song);
        if (track == null && deck.song == null && !client.library.view.tracks().isEmpty()) return client.library.view.tracks().getFirst();
        return track;
    }

    private static int seed(Library.Track track) { return Paint.seed(track == null ? "Stillwave" : track.artist() + "|" + track.title()); }

    private void local(boolean compact, int y, int height, double passed) {
        if (compact) {
            strip(8, y, w - 16, 36);
            library(8, y + 41, w - 16, height - 41, true, passed);
            return;
        }
        int deckWidth = w >= 740 ? 248 : 216;
        card(12, y, deckWidth, height - 108);
        dock(12, y + height - 100, deckWidth, 100);
        library(12 + deckWidth + 12, y, w - deckWidth - 36, height, false, passed);
    }

    private void heart(Library.Track track, int x, int y, int size, boolean faint) {
        boolean saved = prefs.favourites.contains(track.song().id());
        glyph("Favourite", saved ? "Remove favourite" : "Save favourite", saved ? Icon.HEART_FULL : Icon.HEART, x, y, size,
            saved ? accent : faint ? Paint.MUTED : Paint.SOFT, accent, () -> favourite(track));
    }

    private String headline(Library.Track track) {
        return track != null ? track.title() : deck.song == null ? "Your music" : "Song not on this PC";
    }

    private String byline(Library.Track track) {
        if (track != null) return track.artist();
        if (deck.song != null) return "Missing from your library";
        return client.library.view.tracks().isEmpty() ? "No songs loaded" : "Pick a song to start";
    }

    private void strip(int x, int y, int width, int height) {
        var track = now();
        paint.box(x, y, width, height, Paint.CARD, Paint.LINE);
        paint.cover(client.covers.of(track), true, x + 5, y + 5, height - 10, seed(track), Source.LOCAL);
        int start = x + height + 3, topLine = height <= 30 ? y + 5 : y + 8;
        paint.text(headline(track), start, topLine, width - height - 34, Paint.PAPER);
        paint.text(byline(track), start, topLine + (height <= 30 ? 11 : 12), width - height - 34, Paint.SOFT);
        if (track != null) heart(track, x + width - 27, y + (height - 22) / 2, 22, true);
    }

    private void card(int x, int y, int width, int height) {
        var track = now();
        int titleRoom = width - (track == null ? 24 : 48);
        String title = headline(track);
        boolean big = paint.width(title) * 2 <= titleRoom;
        int seed = seed(track), art = Math.clamp(height - (big ? 86 : 76), 40, Math.min(172, width - 44)), ax = x + (width - art) / 2;
        var cover = client.covers.of(track);
        int tint = cover != null && cover.tint != 0 ? cover.tint : Paint.tint(seed, Source.LOCAL);
        paint.box(x, y, width, height, Paint.CARD, Paint.LINE);
        paint.canvas.fillGradient(x + 1, y + 1, x + width - 1, y + art + 22, Paint.alpha(tint, deck.playing ? .20 : .11), Paint.alpha(tint, 0));
        paint.tile(ax - 2, y + 13, art + 4, art + 3, 0x60050709);
        paint.cover(cover, false, ax, y + 12, art, seed, Source.LOCAL);
        int line = y + 12 + art + 10;
        if (big) paint.large(title, x + 12, line, Paint.PAPER);
        else paint.text(title, x + 12, line, titleRoom, Paint.PAPER);
        tip(mx >= x + 12 && mx < x + 12 + titleRoom && my >= line - 2 && my < line + 10 && paint.width(title) > titleRoom, "Title", title);
        if (track != null) heart(track, x + width - 32, line - (big ? 3 : 7), 22, false);
        line += big ? 23 : 15;
        paint.text(byline(track), x + 12, line, width - 24, Paint.SOFT);
        if (track != null) {
            String detail = track.format();
            if (!track.album().isBlank() && !track.album().equalsIgnoreCase(title)) detail += "  ·  " + track.album();
            paint.text(detail, x + 12, line + 15, width - 24, Paint.MUTED);
        }
    }

    private String reactStatus() {
        var listener = client.listener;
        if (prefs.listen) {
            if (hearingApps()) return (listener.scope() == Tap.Scope.APP ? "Hearing " + listener.app() : listener.scope().label) + (listener.hearing() ? "" : ", quiet now");
            if (listener.state() == Listener.State.PROBLEM) return listener.note();
            return prefs.appOnly ? "Waiting for a music app to play" : "Starting";
        }
        if (view != Source.LOCAL && speaker == null) return "Turn on Hear apps for " + (view == Source.OTHER ? "other apps" : view.label);
        return meter.energy() > .01 ? "Reacting to My music" : "Follows My music";
    }

    private void dock(int x, int y, int width, int height) {
        boolean heard = hearingApps();
        paint.box(x, y, width, height, Paint.CARD, heard ? Paint.alpha(Paint.LIVE, .4) : Paint.LINE);
        react(x + 10, y + 5, width - 20);
        paint.box(x + 10, y + 43, width - 20, height - 53, Paint.WELL, 0xff1f2533);
        meter.draw(paint, x + 14, y + 48, width - 28, height - 63, accent);
    }

    private void react(int x, int y, int width) {
        boolean heard = hearingApps();
        paint.icon(Icon.WORLD, x, y + 6, heard ? Paint.LIVE : Paint.SOFT);
        paint.text("World reacts", x + 15, y + 6, Paint.PAPER);
        String gain = prefs.sensitivity + "%";
        int slider = x + width - 21;
        boolean hot = hit("Tune", slider - paint.width(gain) - 7, y, paint.width(gain) + 28, 20, () -> tuning = !tuning, null);
        if (hot) paint.tile(slider - paint.width(gain) - 7, y, paint.width(gain) + 28, 20, Paint.HOVER);
        paint.right(gain, slider - 2, y + 6, hot ? Paint.PAPER : Paint.SOFT);
        paint.middle(Icon.TUNE, slider, y, 20, 20, hot ? Paint.PAPER : Paint.SOFT);
        tip(hot, "Tune", "Adjust sensitivity and choose which apps to hear");
        int color = heard ? Paint.LIVE : prefs.listen ? Paint.WARM_TEXT : Paint.MUTED;
        if (heard) paint.pulse(x + 2, y + 25, 5, true);
        paint.text(reactStatus(), x + (heard ? 15 : 0), y + 24, width - (heard ? 15 : 0), color);
    }

    // ---------------------------------------------------------------- lists

    private void library(int x, int y, int width, int height, boolean compact, double passed) {
        int tall = compact ? 24 : 28, at = x;
        for (var next : Tab.values()) {
            String label = next == Tab.QUEUE && !deck.queue.isEmpty() ? "Queue " + deck.queue.size() : next.label;
            int size = paint.width(label) + (compact ? 14 : 20);
            boolean on = tab == next, hot = hit(next.label, at, y, size, tall, () -> show(next), null);
            if (on || hot) paint.tile(at, y, size, tall, on ? 0xff1d2332 : Paint.IDLE);
            if (on) paint.rect(at + 3, y + tall - 2, size - 6, 2, accent);
            paint.text(label, at + (size - paint.width(label)) / 2, y + (tall - 8) / 2, on || hot ? Paint.PAPER : Paint.SOFT);
            at += size + (compact ? 2 : 4);
        }
        int slot = Math.min(232, x + width - at - 8), sx = x + width - slot, tallSlot = tall - 2;
        if (tab == Tab.QUEUE) {
            if (!deck.queue.isEmpty()) {
                long length = deck.queue.stream().mapToLong(Deck.Song::length).sum();
                button("Clear queue", "Clear", null, x + width - 50, y + 1, 50, tallSlot, true, () -> { deck.queue.clear(); changed(false, false); });
                paint.right(paint.fit(time(length) + " up next", slot - 60), x + width - 60, y + (tall - 8) / 2, Paint.MUTED);
            }
        } else field("Search", Typing.SEARCH, query, tab == Tab.GROUPS && group == null ? "Search playlists" : "Search", sx, y + 1, slot, tallSlot, Icon.SEARCH);
        y += tall + (compact ? 4 : 8);
        height -= tall + (compact ? 4 : 8);
        if (tab == Tab.GROUPS && group != null) {
            int size = compact ? 22 : 26;
            button("Back", "", Icon.BACK, x, y, size, size, true, () -> { group = null; scroll = 0; query = ""; });
            var tracks = group.tracks();
            var list = group;
            button("Play all", compact ? "" : "Play all", Icon.PLAY, x + width - (compact ? size : 82), y, compact ? size : 82, size, true, () -> {
                deck.choose(tracks.getFirst().song(), tracks.stream().map(Library.Track::song).toList());
                changed(true, true);
            });
            String count = list.tracks().size() + " songs, " + time(list.length());
            int room = width - size - (compact ? size : 82) - 24;
            String title = paint.fit(list.name(), room - paint.width(count) - 12);
            paint.text(title, x + size + 10, y + (size - 8) / 2, Paint.PAPER);
            paint.text(count, x + size + 22 + paint.width(title), y + (size - 8) / 2, Paint.MUTED);
            y += size + 6;
            height -= size + 6;
        }
        paint.box(x, y, width, height, Paint.LIST, Paint.LINE);
        listTop = y + 1;
        listHeight = height - 2;
        if (tab == Tab.GROUPS && group == null) { groups(x + 1, y + 1, width - 2, height - 2, compact); return; }
        rows = rows();
        if (rows.isEmpty()) { empty(x, y, width, height); return; }
        list(x + 1, y + 1, width - 2, height - 2, compact, passed);
    }

    private List<Row> rows() {
        var out = new ArrayList<Row>();
        if (tab != Tab.QUEUE) {
            for (var track : filtered()) out.add(new Row(Kind.TRACK, track, out.size(), ""));
            return out;
        }
        int at = 0;
        for (var song : deck.queue) out.add(new Row(Kind.QUEUED, client.library.lookup(song), at++, ""));
        var next = deck.following(40).stream().map(client.library::lookup).filter(Objects::nonNull).toList();
        if (!next.isEmpty()) {
            out.add(new Row(Kind.HEADER, null, 0, "Then from your list"));
            for (var track : next) out.add(new Row(Kind.NEXT, track, 0, ""));
        } else if (deck.shuffle && deck.song != null && deck.playlist.size() > 1) out.add(new Row(Kind.HEADER, null, 0, "Then shuffled from " + deck.playlist.size() + " songs"));
        return out;
    }

    private void empty(int x, int y, int width, int height) {
        String head, help;
        boolean scanning = client.library.scanning.get(), none = client.library.view.tracks().isEmpty();
        if (tab == Tab.QUEUE) { head = "Your queue is clear"; help = "Use the plus on any song to line it up"; }
        else if (none && scanning) { head = "Reading your music"; help = "Songs appear here as they are found"; }
        else if (none) { head = "No music files found yet"; help = "Put MP3, Ogg, FLAC or WAV files in stillwave-music"; }
        else if (!query.isEmpty()) { head = "No songs match \"" + query + "\""; help = "Try an artist or another word"; }
        else { head = "No favourites yet"; help = "The heart on any song keeps it here"; }
        int middle = x + width / 2, line = y + height / 2 - (none && !scanning || !query.isEmpty() ? 28 : 12);
        paint.center(head, middle, line, width - 24, Paint.PAPER);
        paint.center(help, middle, line + 15, width - 24, Paint.MUTED);
        if (tab == Tab.QUEUE) return;
        if (none && !scanning) {
            button("Open folder", "Open music folder", Icon.FOLDER, middle - 130, line + 34, 136, 24, true, client::openFolder);
            button("Scan", "Scan again", null, middle + 14, line + 34, 100, 24, true, client.library::refresh);
        } else if (!query.isEmpty()) button("Clear search", "Clear search", null, middle - 50, line + 34, 100, 24, true, () -> query = "");
    }

    private void rail(int x, int y, int height, double shown, double all) {
        maxScroll = Math.max(0, all - shown);
        scroll = Math.clamp(scroll, 0, maxScroll);
        if (maxScroll <= 0) return;
        int size = Math.max(18, (int)(height * shown / all));
        boolean hot = hit("Scroll", x - 3, y, 10, height, null, ignored -> scroll = Math.clamp((pointerY - y - size * .5) * maxScroll / Math.max(1, height - size), 0, maxScroll));
        paint.rect(x, y, 4, height, Paint.WELL);
        paint.rect(x, y + (int)((height - size) * scroll / maxScroll), 4, size, hot || dragging != null && dragging.name.equals("Scroll") ? 0xffa4acb9 : 0xff66728b);
    }

    /** A hit area cut to the visible part of the list. */
    private boolean part(String name, int x, int y, int width, int height, Runnable action) {
        int from = Math.max(y, listTop), to = Math.min(y + height, listTop + listHeight);
        return to - from >= 6 && hit(name, x, from, width, to - from, action, null);
    }

    private int rowHeight(Row row, boolean compact) { return row.kind == Kind.HEADER ? 24 : compact ? 28 : listHeight < 306 ? 32 : 34; }

    private void list(int x, int y, int width, int height, boolean compact, double passed) {
        int all = rows.stream().mapToInt(row -> rowHeight(row, compact)).sum(), wide = width - 8;
        if (reveal) {
            reveal = false;
            if (cursor >= 0 && cursor < rows.size()) {
                int to = 0;
                for (int i = 0; i < cursor; i++) to += rowHeight(rows.get(i), compact);
                int bottom = to + rowHeight(rows.get(cursor), compact) - height;
                scroll = Math.clamp(scroll, Math.min(bottom, to), Math.max(bottom, to));
            }
        }
        if (lifted) {
            if (pointerY < y + 24) scroll -= 160 * passed;
            if (pointerY > y + height - 24) scroll += 160 * passed;
        }
        rail(x + width - 5, y + 2, height - 4, height, all);
        paint.canvas.enableScissor(x, y, x + width, y + height);
        int at = y - (int)Math.round(scroll), size = compact ? 20 : 24, drop = -1, dropLine = 0;
        for (int i = 0; i < rows.size(); i++) {
            var row = rows.get(i);
            int tall = rowHeight(row, compact);
            if (row.kind == Kind.QUEUED && lifted) {
                if (pointerY >= at + tall / 2.0 || i == 0) { drop = pointerY >= at + tall / 2.0 ? i + 1 : 0; dropLine = drop == 0 ? at : at + tall; }
            }
            // Do not leave a clickable sliver of a clipped song at either edge.
            if (at >= y - 3 && at + tall <= y + height + 3) row(row, i, x, at, wide, tall, size, compact);
            at += tall;
        }
        if (lifted) {
            dropAt = drop;
            paint.rect(x + 20, dropLine - 1, wide - 36, 2, accent);
            paint.rect(x + 17, dropLine - 2, 4, 4, accent);
            paint.rect(x + wide - 17, dropLine - 2, 4, 4, accent);
        }
        if (scroll > 1) paint.canvas.fillGradient(x, y, x + wide, y + 10, Paint.LIST, Paint.alpha(Paint.LIST, 0));
        if (scroll < maxScroll - 1) paint.canvas.fillGradient(x, y + height - 16, x + wide, y + height, Paint.alpha(Paint.LIST, 0), Paint.LIST);
        paint.canvas.disableScissor();
        if (lifted && grab < rows.size() && rows.get(grab).track != null) {
            var track = rows.get(grab).track;
            int gx = x + 20, gw = wide - 36;
            int gy = dropLine - 38 >= y + 2 ? Math.min(dropLine - 38, (int)pointerY - 24) : Math.max(dropLine + 6, (int)pointerY - 6);
            gy = Math.clamp(gy, y + 2, y + height - 34);
            paint.canvas.nextStratum();
            paint.tile(gx - 3, gy + 3, gw + 6, 32, 0x9004060a);
            paint.box(gx, gy, gw, 32, Paint.RAISED, accent);
            paint.cover(client.covers.of(track), true, gx + 4, gy + 4, 24, seed(track), Source.LOCAL);
            String dur = time(track.song().length());
            paint.right(dur, gx + gw - 8, gy + 12, Paint.SOFT);
            int textRoom = gw - 48 - paint.width(dur);
            paint.text(track.title(), gx + 34, gy + (track.artist().isEmpty() ? 12 : 6), textRoom, Paint.PAPER);
            paint.text(track.artist(), gx + 34, gy + 18, textRoom, Paint.SOFT);
        }
    }

    private void row(Row row, int index, int x, int y, int width, int tall, int size, boolean compact) {
        if (row.kind == Kind.HEADER) {
            paint.rect(x + 8, y + 3, width - 16, 1, Paint.LINE);
            paint.text(row.label, x + 10, y + 11, width - 20, Paint.MUTED);
            return;
        }
        var track = row.track;
        boolean queued = row.kind == Kind.QUEUED, moved = queued && lifted && row.at == grab;
        boolean playing = !queued && track != null && track.song().equals(deck.song) && row.kind == Kind.TRACK;
        boolean preloaded = !queued && deck.song == null && track != null && track.equals(now()) && row.kind == Kind.TRACK && tab == Tab.SONGS;
        boolean inside = pointerInside(x, y, width, tall), chosen = cursor == index;
        if (playing) paint.rect(x, y, width, tall, Paint.alpha(accent, .11));
        else if (preloaded) paint.rect(x, y, width, tall, Paint.alpha(accent, .06));
        if (inside && !lifted) paint.rect(x, y, width, tall, playing ? Paint.alpha(accent, .08) : Paint.HOVER);
        if (playing) paint.rect(x, y, 2, tall, accent);
        else if (preloaded) paint.rect(x, y, 2, tall, Paint.alpha(accent, .45));
        if (chosen) paint.frame(x + 1, y, width - 2, tall, Paint.alpha(accent, .6));
        int start = x + 8;
        // Buttons come first, because the first matching area takes the click.
        int right = x + width - 8;
        if (queued) {
            part("Grip " + row.at, x, y, 20, tall, () -> { });
            paint.icon(Icon.GRIP, x + 8, y + tall / 2 - 2, inside ? 0xffc8cedb : Paint.MUTED);
            start = x + 20;
            boolean hot = part("Remove " + row.at, right - 16, y + (tall - 20) / 2, 20, 20, () -> { deck.remove(row.at); changed(false, false); });
            if (hot) paint.tile(right - 16, y + (tall - 20) / 2, 20, 20, Paint.HOVER_EDGE);
            if (!lifted) paint.middle(Icon.CLOSE, right - 16, y + (tall - 20) / 2, 20, 20, hot ? Paint.DANGER : Paint.MUTED);
            tip(hot, "Remove " + row.at, "Take off the queue");
            right -= 24;
        }
        String length = track == null ? "" : time(track.song().length());
        paint.right(length, right, y + (tall - 8) / 2, moved ? Paint.DISABLED : Paint.MUTED);
        right -= Math.max(30, paint.width(length) + 6);
        if (track != null && row.kind == Kind.TRACK) {
            boolean inQueue = deck.queue.contains(track.song()), saved = prefs.favourites.contains(track.song().id());
            int by = y + (tall - 20) / 2;
            if (inside || inQueue) {
                boolean hot = part("Queue " + index, right - 20, by, 20, 20, () -> {
                    if (deck.queue.remove(track.song())) changed(false, false); else queue(track, shift);
                });
                if (hot) paint.tile(right - 20, by, 20, 20, Paint.HOVER_EDGE);
                paint.middle(inQueue ? Icon.CHECK : Icon.ADD, right - 20, by, 20, 20, inQueue ? Paint.LIVE : hot ? Paint.PAPER : Paint.SOFT);
                tip(hot, "Queue " + index, inQueue ? "Take off the queue" : "Add to queue. Shift plays it next");
            }
            if (inside || saved) {
                boolean hot = part("Heart " + index, right - 42, by, 20, 20, () -> favourite(track));
                if (hot) paint.tile(right - 42, by, 20, 20, Paint.HOVER_EDGE);
                paint.middle(saved ? Icon.HEART_FULL : Icon.HEART, right - 42, by, 20, 20, saved || hot ? accent : Paint.SOFT);
                tip(hot, "Heart " + index, saved ? "Remove favourite" : "Save favourite");
            }
            right -= 46;
        }
        boolean hot = part((queued ? "Queued " : row.kind == Kind.NEXT ? "Next " : "Track ") + (queued ? row.at : index), x, y, width, tall, () -> {
            cursor = index;
            if (track == null) say("This song is not on this PC");
            else if (queued) { deck.remove(row.at); deck.start(track.song()); changed(true, true); }
            else if (row.kind == Kind.NEXT) { deck.jump(track.song()); changed(true, true); }
            else if (playing) toggle();
            else select(track);
        });
        int cy = y + (tall - size) / 2;
        paint.cover(track == null ? null : client.covers.of(track), true, start, cy, size, seed(track), Source.LOCAL);
        if (row.kind == Kind.NEXT || moved) paint.rect(start, cy, size, size, Paint.alpha(Paint.LIST, moved ? .7 : .4));
        if (playing) {
            paint.rect(start, cy, size, size, 0xa00c0f15);
            for (int i = 0; i < 3; i++) {
                int level = deck.playing ? 3 + (int)(7 * Math.abs(Math.sin(Deck.now() * .005 + i * 1.7))) : 3;
                paint.rect(start + size / 2 - 5 + i * 4, cy + size / 2 + 5 - level, 2, level, accent);
            }
        } else if (hot && !lifted && track != null) {
            paint.rect(start, cy, size, size, 0xa00c0f15);
            paint.middle(Icon.PLAY, start, cy, size, size, Paint.PAPER);
        }
        start += size + 8;
        int room = right - start - 4;
        String title = track == null ? "Song not on this PC" : track.title(), artist = track == null ? "" : track.artist();
        int bright = moved ? Paint.DISABLED : playing ? accent : row.kind == Kind.NEXT || track == null ? Paint.SOFT : Paint.PAPER;
        if (compact) {
            String shown = paint.fit(title, room);
            paint.text(shown, start, y + (tall - 8) / 2, bright);
            int used = paint.width(shown);
            if (!artist.isEmpty() && room - used > 40) paint.text("·  " + artist, start + used + 6, y + (tall - 8) / 2, room - used - 6, moved ? Paint.DISABLED : Paint.MUTED);
        } else {
            paint.text(title, start, y + 7, room, bright);
            paint.text(artist, start, y + 19, room, moved ? Paint.DISABLED : Paint.MUTED);
        }
        tip(hot && paint.width(title) > room, "Row " + index, title);
    }

    private boolean pointerInside(int x, int y, int width, int height) {
        return mx >= x && mx < x + width && my >= Math.max(y, listTop) && my < Math.min(y + height, listTop + listHeight);
    }

    private void groups(int x, int y, int width, int height, boolean compact) {
        var list = client.library.view.groups().stream().filter(next -> query.isBlank() || Library.Track.plain(next.name()).contains(Library.Track.plain(query.strip()))).toList();
        if (list.isEmpty()) {
            paint.center(query.isEmpty() ? "No playlists yet" : "No playlists match", x + width / 2, y + height / 2 - 12, width - 20, Paint.PAPER);
            paint.center("Subfolders, albums and .m3u files in stillwave-music show up here", x + width / 2, y + height / 2 + 4, width - 20, Paint.MUTED);
            return;
        }
        int columns = compact ? 1 : 2, tall = compact ? 40 : 54, gap = compact ? 2 : 8, pad = compact ? 2 : 8, wide = (width - 8 - pad * 2 - gap * (columns - 1)) / columns;
        int all = (list.size() + columns - 1) / columns * (tall + gap) - gap + pad * 2;
        rail(x + width - 5, y + 2, height - 4, height, all);
        paint.canvas.enableScissor(x, y, x + width, y + height);
        for (int i = 0; i < list.size(); i++) {
            var next = list.get(i);
            int gx = x + pad + i % columns * (wide + gap), gy = y + pad + i / columns * (tall + gap) - (int)Math.round(scroll);
            if (gy + tall <= y || gy >= y + height) continue;
            boolean hot = part("Group " + i, gx, gy, wide, tall, () -> { group = next; scroll = 0; query = ""; cursor = -1; type(Typing.NONE); });
            paint.box(gx, gy, wide, tall, hot ? Paint.HOVER : Paint.CARD, hot ? Paint.HOVER_EDGE : Paint.LINE);
            int size = tall - 14;
            var lead = next.tracks().getFirst();
            var shown = next.tracks().stream().limit(4).filter(track -> { var cover = client.covers.of(track); return cover != null && cover.view(true) != null; }).findFirst().orElse(lead);
            paint.cover(client.covers.of(shown), true, gx + 7, gy + 7, size, Paint.seed(next.name()), Source.LOCAL);
            paint.text(next.name(), gx + size + 16, gy + tall / 2 - 11, wide - size - 24, Paint.PAPER);
            paint.text(next.kind() + "  ·  " + next.tracks().size() + " songs  ·  " + time(next.length()), gx + size + 16, gy + tall / 2 + 3, wide - size - 24, Paint.MUTED);
            tip(hot && paint.width(next.name()) > wide - size - 24, "Group " + i, next.name());
        }
        if (scroll > 1) paint.canvas.fillGradient(x, y, x + width - 8, y + 10, Paint.LIST, Paint.alpha(Paint.LIST, 0));
        if (scroll < maxScroll - 1) paint.canvas.fillGradient(x, y + height - 16, x + width - 8, y + height, Paint.alpha(Paint.LIST, 0), Paint.LIST);
        paint.canvas.disableScissor();
    }

    // ---------------------------------------------------------------- other apps

    private void live(boolean compact, int y, int height) {
        int x = compact ? 8 : 12, width = w - 2 * x, color = Paint.color(view, accent);
        paint.box(x, y, width, height, 0xff131720, Paint.LINE);
        var session = session();
        var cover = session == null ? null : client.covers.live(session.identity());
        int tint = cover != null && cover.tint != 0 ? Paint.mix(color, cover.tint, .6) : color;
        paint.canvas.fillGradient(x + 1, y + 1, x + width - 1, y + height * 2 / 3, Paint.alpha(tint, session == null ? .08 : .17), Paint.alpha(tint, 0));
        if (session == null) { idle(compact, x, y, width, height, color); return; }
        int seed = Paint.seed(session.artist() + "|" + session.title());
        String app = session.name(), badge = (session.playing() ? "Playing" : "Paused") + " in " + app;
        if (compact) {
            int art = 104;
            paint.cover(cover, false, x + 10, y + 10, art, seed, view);
            int start = x + art + 22, room = width - art - 32;
            chip(badge, session.playing(), view, start, y + 10, room);
            correction(session, start, y + 10, badge, room);
            paint.text(session.title(), start, y + 38, room, Paint.PAPER);
            paint.text(session.artist().isBlank() ? view.label : session.artist(), start, y + 52, room, Paint.SOFT);
            paint.text(session.album(), start, y + 65, room, Paint.MUTED);
            links(start, y + 90, Math.min(room, 220), 24);
            int below = y + art + 22, boxH = Math.max(44, height - art - 30);
            paint.rect(x + 10, below - 6, width - 20, 1, Paint.LINE);
            react(x + 10, below + Math.max(0, (boxH - 36) / 2), 192);
            paint.box(x + 212, below, width - 222, boxH, Paint.WELL, 0xff1f2533);
            meter.draw(paint, x + 216, below + 5, width - 230, boxH - 10, color);
            return;
        }
        int art = Math.clamp(height - 72, 120, 288), wide = Math.min(width - 72, art + 28 + 430), start = x + (width - wide) / 2, line = y + (height - art) / 2;
        paint.tile(start - 3, line - 1, art + 6, art + 6, 0x60050709);
        paint.cover(cover, false, start, line, art, seed, view);
        paint.frame(start, line, art, art, Paint.alpha(color, .35));
        int text = start + art + 28, room = wide - art - 28, strip = Math.clamp(art * 40L / 100, 74, 104), below = line + art - strip;
        chip(badge, session.playing(), view, text, line, room);
        correction(session, text, line, badge, room);
        int ty = line + 34;
        ty += paint.title(session.title(), text, ty, room, art > 250 ? 3 : 2, Paint.PAPER) + 4;
        paint.text(session.artist().isBlank() ? view.label : session.artist(), text, ty, room, 0xffc4cad6);
        if (!session.album().isBlank()) paint.text(session.album(), text, ty + 14, room, Paint.MUTED);
        if (below - 48 > ty + 20) links(text, below - 48, Math.min(room, 270), 26);
        paint.rect(text, below - 11, room, 1, Paint.LINE);
        react(text, below, room);
        paint.box(text, below + 40, room, strip - 40, Paint.WELL, 0xff1f2533);
        meter.draw(paint, text + 6, below + 45, room - 12, strip - 50, color);
    }

    /** A plain browser tab does not say which site it is. The badge can be put right with a click. */
    private void correction(Media.Session session, int x, int y, String badge, int room) {
        if (!Media.guessed(session)) return;
        int start = x + paint.width(paint.fit(badge, room - 36)) + 42;
        Source next = switch (view) {
            case YOUTUBE -> Source.YTMUSIC;
            case YTMUSIC -> Source.SPOTIFY;
            case SPOTIFY -> Source.OTHER;
            default -> Source.YOUTUBE;
        };
        String label = "Change source";
        int width = paint.width(label) + 14;
        if (start + width > x + room) return;
        boolean hot = hit("Correct", start, y, width, 20, () -> {
            prefs.badges.put(session.app(), next);
            client.remote.correct(session.app(), next);
            view = next;
            say("Browser set to " + next.label + ". Click again to cycle");
        }, null);
        paint.box(start, y, width, 20, hot ? Paint.HOVER : Paint.IDLE, hot ? Paint.SOFT : Paint.RAISED_EDGE);
        paint.text(label, start + 7, y + 6, hot ? Paint.PAPER : Paint.SOFT);
        tip(hot, "Correct", "Show this browser under " + next.label);
    }

    private void links(int x, int y, int width, int height) {
        int first = view == Source.OTHER ? 0 : (width - 8) * 56 / 100;
        if (first > 0) button("Open app", "Open " + (view == Source.YTMUSIC ? "YT Music" : view.label), Icon.OPEN, x, y, first, height, true, () -> open(view, ""));
        boolean hot = button("Paste link", "Paste link", Icon.LINK, x + (first > 0 ? first + 8 : 0), y, first > 0 ? width - first - 8 : width / 2, height, true, this::paste);
        tip(hot, "Paste link", "Opens a copied Spotify or YouTube link");
    }

    private void idle(boolean compact, int x, int y, int width, int height, int color) {
        int middle = x + width / 2, wide = Math.min(width - 24, 440), start = middle - wide / 2;
        String problem = client.remote.problem();
        boolean blocked = !problem.isEmpty() || !prefs.live;
        int line = y + Math.max(8, (height - (compact ? 178 : 226)) / 2);
        if (!compact) {
            paint.box(middle - 22, line, 44, 44, Paint.alpha(color, .14), Paint.alpha(color, .4));
            paint.canvas.pose().pushMatrix();
            paint.canvas.pose().translate(middle - 13, line + 9).scale(3);
            paint.icon(Paint.icon(view), 0, 0, color);
            paint.canvas.pose().popMatrix();
            line += 58;
        }
        String name = view == Source.OTHER ? "Nothing else" : view.label;
        paint.center(!prefs.live ? "Other apps are hidden" : blocked ? "Cannot reach this PC's media controls" : view == Source.OTHER ? "Nothing else is playing" : name + " is not playing right now", middle, line, wide, Paint.PAPER);
        paint.center(!prefs.live ? "Turn on Show other apps in Settings to control them here." : blocked ? problem : view == Source.SPOTIFY ? "Start a song in the Spotify app or its web player. It shows up here."
            : "Start something in your browser. It shows up here.", middle, line + 16, wide, Paint.SOFT);
        line += 36;
        if (blocked) {
            boolean sandbox = problem.contains("sandbox");
            primaryButton("Retry", !prefs.live ? "Show other apps" : sandbox ? "Copy the fix" : "Try again", middle - 72, line, 144, 26, () -> {
                if (!prefs.live) prefs.live = true;
                else if (sandbox) { minecraft.keyboardHandler.setClipboard(Mpris.UNBLOCK); say("Copied. Run it in a terminal, then restart the launcher"); }
                else { client.remote.enable(false); client.remote.enable(true); }
            });
            line += 36;
        }
        if (view != Source.OTHER) {
            boolean link = Links.parse(ask) != null;
            String verb = link ? "Open link" : "Search " + (view == Source.YTMUSIC ? "YT Music" : view.label);
            field("Ask", Typing.ASK, ask, "Search or paste a link", start, line, wide - 128, 26, Icon.SEARCH);
            button("Go", verb, null, start + wide - 122, line, 122, 26, !ask.isBlank(), () -> open(view, ask));
            line += 34;
            links(middle - 135, line, 270, 26);
            line += 40;
        }
        if (line + 10 < y + height) paint.center("Songs always play in the official app. The mod only shows, controls and hears them.", middle, line, width - 20, Paint.MUTED);
    }

    // ---------------------------------------------------------------- speaker

    private void speaker(boolean compact, int y, int height, double passed) {
        if (Venue.host(speaker)) {
            int pad = compact ? 8 : 12;
            library(pad, y, w - 2 * pad, height, compact, passed);
        } else if (!compactSpeaker(compact)) {
            setup(12, y, 276, height);
            library(300, y, w - 312, height, false, passed);
        } else if (setup) {
            int pad = compact ? 8 : 12;
            strip(pad, y, w - 2 * pad, 30);
            grid(pad, y + 35, w / 2 - pad - 4, height - 35);
            range(w / 2 + 4, y + 35, w / 2 - pad - 4, height - 35);
        } else library(compact ? 8 : 12, y, w - (compact ? 16 : 24), height, compact, passed);
    }

    private void setup(int x, int y, int width, int height) {
        paint.box(x, y, width, height, Paint.CARD, Paint.LINE);
        var track = now();
        paint.cover(client.covers.of(track), true, x + 10, y + 8, 34, seed(track), Source.LOCAL);
        paint.text(headline(track), x + 53, y + 13, width - 90, Paint.PAPER);
        paint.text(byline(track), x + 53, y + 27, width - 90, Paint.SOFT);
        if (track != null) heart(track, x + width - 32, y + 14, 22, true);
        paint.rect(x + 1, y + 50, width - 2, 1, Paint.LINE);
        channels(x + 10, y + 58, width - 20);
        paint.rect(x + 1, y + 158, width - 2, 1, Paint.LINE);
        distance(x + 10, y + 166, width - 20);
        presets(x + 10, y + height - 80, width - 20);
        missing(x + 10, y + height - 46, width - 20);
    }

    private void grid(int x, int y, int width, int height) {
        paint.box(x, y, width, height, Paint.CARD, Paint.LINE);
        channels(x + 8, y + 8, width - 16);
        missing(x + 8, y + height - 44, width - 16);
    }

    private void range(int x, int y, int width, int height) {
        paint.box(x, y, width, height, Paint.CARD, Paint.LINE);
        distance(x + 8, y + 8, width - 16);
        presets(x + 8, y + height - 34, width - 16);
    }

    private void channels(int x, int y, int width) {
        int peers = channel == 0 ? 0 : client.rooms.linked(speaker, channel);
        paint.text("Link channel", x, y, Paint.PAPER);
        paint.right(channel == 0 ? "Plays alone" : peers < 2 ? "No other speaker yet" : peers + " speakers in sync", x + width, y, channel == 0 || peers < 2 ? Paint.MUTED : Paint.LIVE);
        cell("Solo, this speaker only", "Solo", 0, x, y + 14, width, 20);
        int size = (width + 3) / 8;
        for (int i = 1; i <= 16; i++) cell("" + i, "Channel " + i, i, x + (i - 1) % 8 * size, y + 38 + (i - 1) / 8 * 27, size - 3, 24);
    }

    private void cell(String label, String name, int number, int x, int y, int width, int height) {
        boolean on = channel == number, hot = hit(name, x, y, width, height, () -> link(number), null);
        int used = number == 0 ? 0 : client.rooms.linked(speaker, number) - (on ? 1 : 0);
        paint.box(x, y, width, height, on ? Paint.alpha(accent, .22) : hot ? Paint.HOVER : used > 0 ? 0xff1a202d : 0xff141821, on ? accent : hot ? Paint.HOVER_EDGE : used > 0 ? 0xff384156 : Paint.LINE);
        paint.center(label, x + width / 2, y + (height - 8) / 2, width, on || hot ? Paint.PAPER : used > 0 ? 0xffd6dce8 : Paint.MUTED);
        if (used > 0) paint.rect(x + width - 6, y + 3, 3, 3, Paint.LIVE);
        if (number > 0) tip(hot, name, used == 0 ? "Channel " + number + " is free" : used == 1 ? "1 other speaker on channel " + number : used + " other speakers on channel " + number);
    }

    void link(int number) {
        if (channel == number) return;
        channel = number;
        changed(false, false);
        say(number == 0 ? "This speaker plays alone" : "Linked to channel " + number);
    }

    private void distance(int x, int y, int width) {
        paint.text("Range", x, y, Paint.PAPER);
        paint.right(deck.range + " blocks", x + width, y, Paint.PAPER);
        slider("Range", x, y + 20, width, (deck.range - 4) / 60.0, accent, value -> deck.range = 4 + (int)Math.round(value * 60));
        int py = y + 33, axis = py + 28, from = x + 14, span = width - 26, edge = from + deck.range * span / 64;
        paint.box(x, py, width, 44, Paint.WELL, 0xff202634);
        double away = minecraft.player == null ? 0 : Math.sqrt(minecraft.player.distanceToSqr(speaker.getX() + .5, speaker.getY() + .5, speaker.getZ() + .5));
        boolean inside = away <= deck.range;
        // Fades the way the sound does.
        for (int i = 0; i < 24; i++) {
            int a = from + (edge - from) * i / 24, b = from + (edge - from) * (i + 1) / 24;
            double part = i / 24.0;
            paint.rect(a, axis - 9, b - a, 18, Paint.alpha(accent, .42 * (1 - part * part * (3 - 2 * part)) + .04));
        }
        paint.rect(from, axis, span, 1, 0xff343d52);
        paint.rect(edge, axis - 9, 1, 18, accent);
        paint.icon(Icon.SPEAKER, x + 5, axis - 4, Paint.PAPER);
        int me = Math.clamp(from + (int)(away * span / 64), from + 6, from + span - 3);
        paint.tile(me - 3, axis - 3, 7, 7, inside ? Paint.LIVE : Paint.DANGER);
        paint.text("You are " + Math.round(away) + (Math.round(away) == 1 ? " block" : " blocks") + " away, " + (inside ? "in range" : "out of range"), x + 6, py + 5, width - 12, inside ? Paint.LIVE : Paint.DANGER);
        boolean shown = client.rooms.rings.containsKey(speaker);
        boolean hot = hit("Show range", x, py + 48, width, 20, () -> {
            if (client.rooms.rings.remove(speaker) == null) { client.rooms.rings.put(speaker, Deck.now() + 45_000); say("Close the player to see the ring"); }
        }, null);
        paint.text("Show the range in the world", x, py + 54, width - 34, hot ? Paint.PAPER : Paint.SOFT);
        paint.toggle(x + width - 27, py + 51, shown, accent, hot);
    }

    private void presets(int x, int y, int width) {
        int half = (width - 8) / 2;
        boolean hot = button("Copy setup", "Copy setup", null, x, y, half, 26, true, () -> {
            client.preset = new Client.Preset(channel, deck.range, deck.volume);
            say("Copied. Open another speaker and paste");
        });
        tip(hot, "Copy setup", "Channel, range and volume for another speaker");
        var preset = client.preset;
        hot = button("Paste setup", "Paste setup", null, x + half + 8, y, half, 26, preset != null, () -> apply(preset));
        if (preset != null) tip(hot, "Paste setup", (preset.channel() == 0 ? "Solo" : "Channel " + preset.channel()) + ", " + preset.range() + " blocks, " + preset.volume() + "%");
    }

    private void apply(Client.Preset preset) {
        client.rooms.paste(speaker, preset, this::say);
    }

    private void missing(int x, int y, int width) {
        if (deck.song == null) return;
        var status = client.rooms.statuses.get(speaker);
        var absent = status == null || status.song() != deck.song.id() ? List.<String>of() : status.missing();
        String head = "", help = "";
        var track = client.library.lookup(deck.song);
        if (track == null) {
            head = "Ask the host for the song filename";
            help = "Match its folder in stillwave-music";
        } else if (!absent.isEmpty()) {
            head = "Silent for " + (absent.size() > 2 ? absent.size() + " players" : String.join(" and ", absent));
            help = track.shareName();
        }
        if (head.isEmpty()) {
            if (status != null && status.listeners() > 1) {
                paint.icon(Icon.CHECK, x, y + 12, Paint.LIVE);
                paint.text("All " + status.listeners() + " listeners have this song", x + 15, y + 11, width - 15, Paint.SOFT);
            }
            return;
        }
        paint.box(x, y, width, 38, Paint.WARM_FILL, Paint.WARM_EDGE);
        paint.rect(x + 9, y + 11, 5, 5, Paint.WARM);
        int space = width - (track == null ? 28 : 74);
        paint.text(head, x + 21, y + 9, space, Paint.WARM_TEXT);
        paint.text(help, x + 21, y + 22, space, Paint.mix(Paint.WARM_TEXT, Paint.WARM_FILL, .2));
        if (track != null) {
            boolean hot = hit("Copy filename", x, y, width, 38, () -> {
                minecraft.keyboardHandler.setClipboard(track.shareName());
                say("Filename copied");
            }, null);
            paint.box(x + width - 46, y + 8, 38, 22, hot ? Paint.WARM : Paint.WARM_FILL, Paint.WARM);
            paint.center("Copy", x + width - 27, y + 15, 36, hot ? Paint.INK : Paint.WARM_TEXT);
            tip(hot, "Missing", "Copy filename  ·  " + track.shareName());
        }
    }

    // ---------------------------------------------------------------- transport

    private void transport(String name, String help, Icon icon, int x, int y, int size, boolean enabled, boolean on, Runnable action) {
        boolean hot = enabled && hit(name, x, y, size, size, action, null);
        if (hot) paint.tile(x, y, size, size, Paint.HOVER);
        paint.middle(icon, x, y, size, size, !enabled ? Paint.DISABLED : on ? accent : hot ? Paint.PAPER : 0xffc8cedb);
        if (on) paint.rect(x + size / 2 - 2, y + size - 3, 4, 2, accent);
        tip(hot, name, help);
    }

    private void footer(boolean compact, int y) {
        paint.tile(1, y, w - 2, h - y - 1, Paint.DOCK);
        paint.rect(0, y, w, 1, Paint.LINE);
        var session = session();
        boolean other = view != Source.LOCAL && speaker == null;
        var track = now();
        int color = Paint.color(other ? view : Source.LOCAL, accent);
        int total = other ? session == null ? 0 : session.length() : deck.song != null ? deck.song.length() : track == null ? 0 : track.song().length();
        int at = seekPreview >= 0 ? (int)(seekPreview * total) : other ? session == null ? 0 : session.elapsed(Deck.now()) : deck.elapsed();
        int side = compact ? 48 : 62, line = y + (compact ? 13 : 17), wide = w - 2 * side;
        boolean known = total > 0;
        if (other ? session != null : known) {
            paint.right(time(at), side - 10, line - 4, Paint.SOFT);
            paint.text(known ? time(total) : "Live", w - side + 10, line - 4, Paint.MUTED);
        }
        seekbar(side, line, wide, compact ? 8 : 10, total, at, color, other, session, track);
        int middle = w / 2, big = compact ? 28 : 34, small = compact ? 24 : 28, row = y + (compact ? 27 : 32), mini = row + (big - small) / 2;
        boolean playing = other ? session != null && session.playing() : deck.playing;
        boolean able = other ? session != null && session.canToggle() : deck.song != null || !client.library.view.tracks().isEmpty();
        boolean hot = able && hit("Play", middle - big / 2, row, big, big, this::toggle, null);
        paint.tile(middle - big / 2, row, big, big, !able ? 0xff1a1f2a : hot ? Paint.mix(color, Paint.PAPER, .3) : color);
        paint.middle(playing ? Icon.PAUSE : Icon.PLAY, middle - big / 2 + (playing ? 0 : 1), row, big, big, able ? Paint.INK : Paint.DISABLED);
        tip(hot, "Play", playing ? "Pause" : "Play");
        int gap = compact ? 6 : 8;
        transport("Previous", "Previous", Icon.PREVIOUS, middle - big / 2 - gap - small, mini, small, other ? session != null && session.allows(Media.PREVIOUS) : able, false, () -> step(-1));
        transport("Next", "Next", Icon.NEXT, middle + big / 2 + gap, mini, small, other ? session != null && session.allows(Media.NEXT) : able, false, () -> step(1));
        int text = row + (big - 8) / 2;
        if (other) {
            String from = view == Source.OTHER ? session == null ? "the app" : session.name() : view.label;
            if (session != null) {
                paint.right(paint.fit("Volume stays in " + from, w / 2 - 110), w - 16, text, Paint.MUTED);
                if (!compact && Deck.now() < toastUntil && !preferences) {
                    paint.rect(16, text + 2, 4, 4, color);
                    paint.text(toast, 25, text, w / 2 - 140, Paint.PAPER);
                } else if (!compact || Deck.now() >= toastUntil) paint.text(client.remote.refusal(), compact ? 10 : 16, text, w / 2 - (compact ? 90 : 130), Paint.WARM_TEXT);
            } else if (!compact && Deck.now() < toastUntil && !preferences) {
                paint.rect(16, text + 2, 4, 4, color);
                paint.text(toast, 25, text, w / 2 - 140, Paint.PAPER);
            }
            return;
        }
        transport("Shuffle", deck.shuffle ? "Shuffle is on" : "Shuffle", Icon.SHUFFLE, middle - big / 2 - 2 * gap - 2 * small, mini, small, able, deck.shuffle, () -> { deck.shuffle = !deck.shuffle; changed(false, false); });
        transport("Repeat", deck.repeat == 0 ? "Repeat is off" : deck.repeat == 1 ? "Repeats the list" : "Repeats this song", deck.repeat == 2 ? Icon.REPEAT_ONE : Icon.REPEAT,
            middle + big / 2 + 2 * gap + small, mini, small, able, deck.repeat != 0, () -> { deck.repeat = (deck.repeat + 1) % 3; changed(false, false); });
        int volume = compact ? 64 : 86, end = w - (compact ? 10 : 16);
        paint.right(deck.volume + "%", end, text, deck.muted ? Paint.DISABLED : Paint.SOFT);
        slider("Volume", end - 32 - volume, text + 4, volume, deck.muted ? 0 : deck.volume / 100.0, deck.muted ? Paint.DISABLED : accent, value -> { deck.volume = (int)Math.round(value * 100); deck.muted = false; });
        transport("Mute", deck.muted ? "Sound on" : "Mute", deck.muted ? Icon.MUTE : deck.volume < 40 ? Icon.QUIET : Icon.LOUD, end - 38 - volume - small, mini, small, true, false, () -> { deck.muted = !deck.muted; changed(false, false); });
        String message = !prefs.error.isEmpty() ? prefs.error : speaker == null && !client.error.isEmpty() ? client.error : client.library.view.message();
        if (message.isEmpty() && client.library.scanning.get()) message = "Reading your music";
        String quiet = Venue.host(speaker) ? "Venue radio" : speaker != null ? channel == 0 ? "This speaker only" : "Channel " + channel : deck.playing || !able ? "" : deck.song == null ? "Ready to play" : "Paused";
        if (!compact && Deck.now() < toastUntil && !preferences) {
            paint.rect(16, text + 2, 4, 4, accent);
            paint.text(toast, 25, text, middle - 2 * small - 3 * gap - 50, Paint.PAPER);
        } else if (!compact) paint.text(message.isEmpty() ? quiet : message, 16, text, middle - 2 * small - 3 * gap - 40, message.isEmpty() ? Paint.MUTED : Paint.WARM_TEXT);
        else if (!message.isEmpty() && Deck.now() >= toastUntil) paint.text(message, 10, text, middle - 2 * small - 3 * gap - 30, Paint.WARM_TEXT);
    }

    private void seekbar(int x, int y, int width, int reach, int total, int at, int color, boolean other, Media.Session session, Library.Track track) {
        boolean able = total > 0 && (!other || session != null && session.allows(Media.SEEK));
        boolean hot = able && (hit("Seek", x, y - reach, width, reach * 2, null, value -> seekPreview = value) || seekPreview >= 0);
        double ratio = total <= 0 ? 0 : Math.clamp(at / (double)total, 0, 1);
        int head = (int)Math.round(width * ratio);
        float[] outline = other || deck.song == null && track == null ? new float[0] : client.covers.outline(track);
        double over = hot ? seekPreview >= 0 ? seekPreview : Math.clamp((mx - x) / width, 0, 1) : -1;
        if (outline != null && outline.length == 0) {
            paint.rect(x, y - 1, width, 3, 0xff242a38);
            paint.rect(x, y - 1, head, 3, color);
            if (hot) paint.tile(Math.clamp(x + head - 4, x, x + width - 9), y - 4, 9, 9, Paint.PAPER);
        } else {
            int bars = width / 5, deep = Paint.DEEP[prefs.theme], most = reach * 2 - 2;
            double sweep = Deck.now() % 1400 / 1400.0;
            for (int i = 0; i < bars; i++) {
                double from = i / (double)bars, part = (i + .5) / bars;
                int tall = 3;
                if (outline != null) {
                    float top = 0;
                    for (int k = (int)(from * outline.length); k <= Math.min(outline.length - 1, (int)((i + 1.0) / bars * outline.length)); k++) top = Math.max(top, outline[k]);
                    tall = Math.max(2, Math.round(top * most));
                }
                int bx = x + i * 5, by = y - tall / 2;
                if (part <= ratio) {
                    int bright = Math.max(1, tall * 6 / 10);
                    paint.rect(bx, by, 3, bright, color);
                    paint.rect(bx, by + bright, 3, tall - bright, Paint.mix(deep, color, .25));
                } else paint.rect(bx, by, 3, tall, over >= 0 && part <= over ? 0xff566180
                    : outline == null ? Paint.mix(0xff282f3f, color, Math.max(0, .35 - 2 * Math.abs(part - sweep))) : 0xff343c50);
            }
            paint.rect(Math.min(x + head, x + width - 2), y - reach, 2, reach * 2, Paint.PAPER);
        }
        if (over >= 0) {
            String label = time((long)(over * total));
            int size = paint.width(label) + 10, px = Math.clamp(x + (int)(over * width) - size / 2, x, x + width - size);
            paint.canvas.nextStratum();
            paint.box(px, y - reach - 17, size, 15, Paint.RAISED, Paint.RAISED_EDGE);
            paint.text(label, px + 5, y - reach - 13, Paint.PAPER);
        }
        if (other && session != null && total > 0 && !able) tip(mx >= x && mx < x + width && my >= y - reach && my < y + reach, "No seek", session.name() + " does not allow seeking");
    }

    // ---------------------------------------------------------------- panels

    private int tuningWidth() { return compact() ? w - 16 : 324; }
    private int tuningX() { return compact() ? 8 : w - 336; }
    private int tuningY() { return compact() ? 36 + (h - 310) / 2 : 48; }

    private void tune(int x, int y) {
        int width = tuningWidth(), height = 208;
        // Clicks inside the panel stop here, and it goes first so nothing below can take them.
        var below = new ArrayList<>(hits);
        hits.clear();
        var listener = client.listener;
        boolean heard = hearingApps();
        var liveNow = client.remote.current();
        int meterColor = heard && liveNow != null ? Paint.color(client.remote.source(liveNow), accent) : heard ? Paint.LIVE : accent;
        paint.tile(x - 2, y + 2, width + 4, height + 2, 0x88050709);
        paint.box(x, y, width, height, Paint.RAISED, 0xff505c72);
        int in = x + 12, room = width - 24;
        paint.icon(Icon.WORLD, in, y + 12, heard ? Paint.LIVE : Paint.SOFT);
        paint.text("World reaction", in + 15, y + 12, Paint.PAPER);
        glyph("Close tuning", "Close", Icon.CLOSE, x + width - 30, y + 5, 22, Paint.SOFT, Paint.PAPER, () -> tuning = false);
        paint.box(in, y + 32, room, 40, Paint.WELL, 0xff1f2533);
        if (listener.state() == Listener.State.PROBLEM && prefs.listen) {
            paint.box(in, y + 32, room, 40, Paint.WARM_FILL, Paint.WARM_EDGE);
            paint.center(listener.note(), in + room / 2, y + 41, room - 16, Paint.WARM_TEXT);
            paint.center("My music still moves the world", in + room / 2, y + 54, room - 16, Paint.WARM_TEXT);
        } else meter.draw(paint, in + 4, y + 36, room - 8, 32, meterColor);
        paint.text("Sensitivity", in, y + 84, Paint.PAPER);
        paint.right(prefs.sensitivity + "%", in + room, y + 84, Paint.PAPER);
        int sx = in + 74, wide = room - 74 - 42;
        paint.rect(sx + wide / 2, y + 81, 1, 14, 0xff566180);
        slider("Sensitivity", sx, y + 88, wide, prefs.sensitivity / 200.0, meterColor, value -> {
            int next = (int)Math.round(value * 40) * 5;
            prefs.sensitivity = Math.abs(next - 100) <= 5 ? 100 : next;
        });
        paint.text("Hears", in, y + 108, Paint.PAPER);
        int first = room * 35 / 100, second = room - first - 6;
        choice("Music app only", prefs.appOnly, meterColor, in, y + 123, first, () -> prefs.appOnly = true);
        choice("Every app except Minecraft", !prefs.appOnly, meterColor, in + first + 6, y + 123, second, () -> prefs.appOnly = false);
        paint.text(reactStatus(), in, y + 157, room, heard ? Paint.LIVE : prefs.listen ? Paint.WARM_TEXT : Paint.MUTED);
        paint.rect(in, y + 175, room, 1, Paint.LINE);
        paint.icon(Icon.LOCK, in, y + 185, Paint.SOFT);
        paint.text("Heard live on this PC. Never recorded or sent.", in + 13, y + 185, room - 13, Paint.SOFT);
        hit("Panel", x, y, width, height, () -> { }, null);
        hits.addAll(below);
    }

    private void choice(String label, boolean on, int tone, int x, int y, int width, Runnable action) {
        boolean hot = hit(label, x, y, width, 24, action, null);
        paint.box(x, y, width, 24, on ? Paint.alpha(tone, .18) : hot ? Paint.HOVER : Paint.IDLE, on ? Paint.alpha(tone, .65) : hot ? Paint.HOVER_EDGE : Paint.IDLE_EDGE);
        paint.center(label, x + width / 2, y + 8, width - 8, on || hot ? Paint.PAPER : Paint.SOFT);
    }

    private int line;
    private void option(String label, String help, boolean on, int x, int width, Runnable action) {
        if (line < listTop + 6 || line + 26 > listTop + listHeight) { line += 31; return; }
        paint.text(label, x, line + 1, width - 40, Paint.PAPER);
        paint.text(help, x, line + 13, width - 40, Paint.MUTED);
        boolean hot = part(label, x + width - 32, line, 32, 22, action);
        paint.toggle(x + width - 27, line + 4, on, accent, hot);
        line += 31;
    }

    private void section(String label, int x) {
        paint.text(label, x, line + 4, accent);
        line += 19;
    }

    private void preferences(boolean compact) {
        paint.tile(0, 0, w, h, 0xb805070a);
        hit("Outside", 0, 0, 0, 0, () -> { }, null);
        int width = Math.min(472, w - 16), height = compact ? h - 14 : Math.min(h - 24, 468), x = (w - width) / 2, y = (h - height) / 2;
        paint.tile(x - 2, y + 2, width + 4, height + 2, 0x88050709);
        paint.box(x, y, width, height, Paint.RAISED, Paint.RAISED_EDGE);
        paint.text("Settings", x + 16, y + 14, Paint.PAPER);
        glyph("Back", "Back", Icon.CLOSE, x + width - 32, y + 6, 24, 0xffc8cedb, Paint.PAPER, () -> preferences = false);
        paint.rect(x + 1, y + 36, width - 2, 1, Paint.LINE);
        listTop = y + 37;
        listHeight = height - 38;
        paint.canvas.enableScissor(x + 1, listTop, x + width - 1, listTop + listHeight);
        int in = x + 16, room = width - 40;
        int start = listTop + 10 - (int)Math.round(preferenceScroll);
        line = start;
        section("Look", in);
        paint.text("Accent", in, line + 7, Paint.PAPER);
        for (int i = 0; i < 3; i++) {
            int theme = i, size = 66, at = in + room - 3 * size - 8 + i * (size + 4);
            boolean on = prefs.theme == i, hot = part(THEMES[i], at, line, size, 22, () -> prefs.theme = theme);
            paint.box(at, line, size, 22, on ? Paint.alpha(ACCENTS[i], .2) : hot ? Paint.HOVER : Paint.IDLE, on ? ACCENTS[i] : Paint.IDLE_EDGE);
            paint.tile(at + 8, line + 7, 8, 8, ACCENTS[i]);
            paint.text(THEMES[i], at + 22, line + 7, on || hot ? Paint.PAPER : Paint.SOFT);
        }
        line += 30;
        paint.text("Player size", in, line + 7, Paint.PAPER);
        stepper(in + room - 112, "Smaller", "Larger", prefs.scale + "%", () -> resize(-10), () -> resize(10));
        line += 34;
        section("Playing", in);
        option("Resume where I left off", "Opens the last song at its last position", prefs.resume, in, room, () -> prefs.resume = !prefs.resume);
        option("Festival speakers", "Route nearby music through cabinets. Off keeps stereo.", prefs.venue, in, room, Venue::toggle);
        option("Crossfade", "Blends pocket songs over 1.8 seconds", prefs.fade, in, room, () -> prefs.fade = !prefs.fade);
        option("Quiet game music", "Minecraft's own music steps back while yours plays", prefs.duck, in, room, () -> prefs.duck = !prefs.duck);
        line += 4;
        section("Other apps", in);
        option("Show other apps", "Spotify, YouTube and others from this PC's media controls", prefs.live, in, room, () -> prefs.live = !prefs.live);
        option("One player at a time", "Playing here pauses the other app, and the other way round", prefs.solo, in, room, () -> prefs.solo = !prefs.solo);
        line += 4;
        section("On screen while you play", in);
        paint.text("Now playing", in, line + 7, Paint.PAPER);
        for (int i = 0; i < 3; i++) {
            int mode = i, size = 56, at = in + room - 3 * size - 8 + i * (size + 4);
            boolean on = prefs.hud == i, hot = part("HUD " + HUD[i], at, line, size, 22, () -> prefs.hud = mode);
            paint.box(at, line, size, 22, on ? Paint.alpha(accent, .18) : hot ? Paint.HOVER : Paint.IDLE, on ? Paint.alpha(accent, .65) : Paint.IDLE_EDGE);
            paint.center(HUD[i], at + size / 2, line + 7, size, on || hot ? Paint.PAPER : Paint.SOFT);
        }
        line += 28;
        clipped("Place it", "Place it", in + room - 112, 112, () -> { if (prefs.hud == 0) prefs.hud = 1; savedHudX = prefs.hudX; savedHudY = prefs.hudY; moving = true; });
        paint.text("Position", in, line + 7, Paint.PAPER);
        line += 34;
        section("Music folder", in);
        clipped("Scan", "Scan", in + room - 54, 54, () -> { client.library.refresh(); say("Reading your music"); });
        clipped("Open folder", "Open folder", in + room - 146, 86, client::openFolder);
        paint.text(client.library.view.tracks().size() + " songs", in, line + 7, room - 154, Paint.PAPER);
        line += 34;
        section("Keys", in);
        int half = room / (compact ? 1 : 2);
        for (int i = 0; i < KEYS.length; i++) {
            int column = compact ? 0 : i % 2, kx = in + column * half;
            int keyWidth = Math.clamp(paint.width(KEYS[i][0]) + 10, 18, 96);
            paint.box(kx, line - 2, keyWidth, 12, Paint.WELL, Paint.RAISED_EDGE);
            paint.center(KEYS[i][0], kx + keyWidth / 2, line, keyWidth - 4, Paint.PAPER);
            paint.text(KEYS[i][1], kx + 104, line, half - 110, Paint.SOFT);
            if (compact || column == 1 || i == KEYS.length - 1) line += 14;
        }
        line += 10;
        paint.text("Stillwave Audio " + Client.VERSION + ".  MP3, Ogg Vorbis, FLAC and WAV.", in, line, room, Paint.MUTED);
        line += 20;
        int all = line - start + 10;
        maxPreference = Math.max(0, all - listHeight);
        preferenceScroll = Math.clamp(preferenceScroll, 0, maxPreference);
        if (preferenceScroll > 1) {
            paint.rect(x + 1, listTop, width - 11, 5, Paint.RAISED);
            paint.canvas.fillGradient(x + 1, listTop + 5, x + width - 10, listTop + 20, Paint.RAISED, Paint.alpha(Paint.RAISED, 0));
        }
        if (preferenceScroll < maxPreference - 1) {
            paint.canvas.fillGradient(x + 1, listTop + listHeight - 20, x + width - 10, listTop + listHeight - 5, Paint.alpha(Paint.RAISED, 0), Paint.RAISED);
            paint.rect(x + 1, listTop + listHeight - 5, width - 11, 5, Paint.RAISED);
        }
        paint.canvas.disableScissor();
        if (maxPreference > 0) {
            int tall = listHeight - 8, size = Math.max(18, tall * listHeight / all), rx = x + width - 8, ry = listTop + 4;
            hit("Scroll settings", rx - 3, ry, 10, tall, null, ignored -> preferenceScroll = Math.clamp((pointerY - ry - size * .5) * maxPreference / Math.max(1, tall - size), 0, maxPreference));
            paint.rect(rx, ry, 4, tall, Paint.WELL);
            paint.rect(rx, ry + (int)((tall - size) * preferenceScroll / maxPreference), 4, size, 0xff97a5be);
        }
    }

    private void clipped(String name, String label, int x, int width, Runnable action) {
        boolean hot = part(name, x, line, width, 22, action);
        paint.box(x, line, width, 22, hot ? Paint.HOVER : Paint.IDLE, hot ? Paint.HOVER_EDGE : Paint.IDLE_EDGE);
        paint.center(label, x + width / 2, line + 7, width - 6, hot ? Paint.PAPER : 0xffc8cedb);
    }

    private void stepper(int x, String less, String more, String value, Runnable down, Runnable up) {
        clipped(less, "-", x, 26, down);
        paint.center(value, x + 56, line + 7, 56, Paint.PAPER);
        clipped(more, "+", x + 86, 26, up);
    }

    private void resize(int step) { prefs.scale = Math.clamp(prefs.scale + step, 60, 140); }

    // ---------------------------------------------------------------- input

    @Override public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
        // Minecraft 26.4 uses SDL numbering. The left button is 1 instead of 0.
        if (!event.isLeftMouse()) return false;
        if (moving) { move(event.x(), event.y()); return true; }
        double x = (event.x() - left) / zoom;
        my = pointerY = (event.y() - top) / zoom;
        mx = pointerX = x;
        shift = event.hasShiftDown();
        type(Typing.NONE);
        var area = hits.stream().filter(next -> next.contains(x, my)).findFirst().orElse(null);
        if (tuning && (area == null || !area.name.equals("World") && !area.name.equals("Tune") && !panel(area))) tuning = false;
        if (area == null) return true;
        if (area.name.startsWith("Grip ")) {
            grab = Integer.parseInt(area.name.substring(5));
            grabY = my;
            lifted = false;
        } else if (area.slide != null) { dragging = area; area.drag(x); }
        else area.action.run();
        return true;
    }

    private boolean panel(Hit area) {
        int popX = tuningX(), popY = tuningY();
        return area.x >= popX && area.x + area.w <= popX + tuningWidth() && area.y >= popY && area.y + area.h <= popY + 208;
    }

    /** SDL sends typed characters only while a listener has asked for text input. */
    private void type(Typing next) {
        boolean before = typing != Typing.NONE, after = next != Typing.NONE;
        typing = next;
        if (before != after) minecraft.onTextInputFocusChange(this, after);
    }

    private void move(double x, double y) {
        int pill = Hud.width(width);
        prefs.hudX = Math.clamp((int)Math.round((x - 5 - pill * .5) * 100 / Math.max(1, width - pill - 10)), 0, 100);
        prefs.hudY = Math.clamp((int)Math.round((y - 5 - Hud.HEIGHT * .5) * 100 / Math.max(1, height - Hud.HEIGHT - 10)), 0, 100);
    }

    @Override public boolean mouseDragged(MouseButtonEvent event, double dx, double dy) {
        if (!event.isLeftMouse()) return false;
        if (moving) { move(event.x(), event.y()); return true; }
        pointerX = (event.x() - left) / zoom;
        my = pointerY = (event.y() - top) / zoom;
        if (grab >= 0 && Math.abs(pointerY - grabY) >= 4) lifted = true;
        if (dragging != null) dragging.drag(pointerX);
        return true;
    }

    @Override public boolean mouseReleased(MouseButtonEvent event) {
        if (!event.isLeftMouse()) return false;
        if (grab >= 0) {
            if (lifted && dropAt >= 0 && deck.move(grab, dropAt)) changed(false, false);
            grab = dropAt = -1;
            lifted = false;
        }
        if (dragging == null) return true;
        String name = dragging.name;
        dragging = null;
        if (name.equals("Seek") && seekPreview >= 0) {
            boolean other = view != Source.LOCAL && speaker == null;
            if (!other && deck.song == null) {
                var list = client.library.view.tracks();
                if (!list.isEmpty()) {
                    deck.choose(list.getFirst().song(), list.stream().map(Library.Track::song).toList());
                    deck.playing = false;
                }
            }
            var session = session();
            int total = other ? session == null ? 0 : session.length() : deck.song == null ? 0 : deck.song.length();
            if (total > 0) seek((int)(total * seekPreview));
        } else if (name.equals("Volume") || name.equals("Range")) changed(false, false);
        seekPreview = -1;
        return true;
    }

    @Override public boolean mouseScrolled(double x, double y, double dx, double dy) {
        if (moving) return true;
        if (preferences) preferenceScroll = Math.clamp(preferenceScroll - dy * 28, 0, maxPreference);
        else if (tuning && panel(new Hit("", (int)pointerX, (int)pointerY, 1, 1, null, null))) prefs.sensitivity = Math.clamp(prefs.sensitivity + (int)Math.signum(dy) * 5, 0, 200);
        else scroll = Math.clamp(scroll - dy * 42, 0, maxScroll);
        return true;
    }

    @Override public boolean charTyped(CharacterEvent event) {
        if (typing == Typing.NONE || Character.isISOControl(event.codepoint())) return false;
        insert(event.codepointAsString());
        return true;
    }

    private void insert(String text) {
        String clean = text.replaceAll("[\\p{Cntrl}\\u00a7]+", " ");
        if (typing == Typing.SEARCH) { query = cut(query + clean, 80); scroll = 0; cursor = -1; }
        else if (typing == Typing.ASK) ask = cut(ask + clean, 400);
    }

    private static String cut(String text, int most) { return text.length() > most ? text.substring(0, most) : text; }

    private static String shorter(String text, boolean word) {
        if (text.isEmpty()) return text;
        if (word) return text.stripTrailing().contains(" ") ? text.stripTrailing().substring(0, text.stripTrailing().lastIndexOf(' ') + 1) : "";
        return text.substring(0, text.offsetByCodePoints(text.length(), -1));
    }

    private boolean writing(KeyEvent event) {
        int key = event.key();
        boolean search = typing == Typing.SEARCH;
        if (key == InputConstants.KEY_ESCAPE) {
            if (search && !query.isEmpty()) query = ""; else type(Typing.NONE);
        } else if (key == InputConstants.KEY_BACKSPACE) {
            if (search) { query = shorter(query, event.hasControlDown()); scroll = 0; cursor = -1; } else ask = shorter(ask, event.hasControlDown());
        } else if (event.isPaste()) insert(minecraft.keyboardHandler.getClipboard());
        else if (key == InputConstants.KEY_RETURN || key == InputConstants.KEY_NUMPADENTER) {
            if (!search) { if (!ask.isBlank()) open(view, ask); return true; }
            type(Typing.NONE);
            if (!query.isBlank() && !filtered().isEmpty() && !(tab == Tab.GROUPS && group == null)) select(filtered().get(Math.clamp(cursor, 0, filtered().size() - 1)));
        } else if (search && key == InputConstants.KEY_DOWN) { type(Typing.NONE); choose(1); }
        return true;
    }

    private void choose(int step) {
        if (rows.isEmpty() || tab == Tab.GROUPS && group == null) { scroll = Math.clamp(scroll + step * 42.0, 0, maxScroll); return; }
        int next = cursor < 0 ? step > 0 ? 0 : rows.size() - 1 : Math.clamp(cursor + step, 0, rows.size() - 1);
        if (rows.get(next).kind == Kind.HEADER) next = Math.clamp(next + Integer.signum(step), 0, rows.size() - 1);
        cursor = next;
        reveal = true;
    }

    private Row chosen() { return cursor >= 0 && cursor < rows.size() ? rows.get(cursor) : null; }

    @Override public boolean keyPressed(KeyEvent event) {
        int key = event.key();
        boolean enter = key == InputConstants.KEY_RETURN || key == InputConstants.KEY_NUMPADENTER;
        if (moving) {
            if (key == InputConstants.KEY_ESCAPE) { prefs.hudX = savedHudX; prefs.hudY = savedHudY; moving = false; }
            else if (enter) moving = false;
            return true;
        }
        if (typing != Typing.NONE) return writing(event);
        if (key == InputConstants.KEY_ESCAPE && (preferences || tuning)) { preferences = tuning = false; return true; }
        if (event.hasControlDown() && (key == InputConstants.KEY_MINUS || key == InputConstants.KEY_EQUALS)) { resize(key == InputConstants.KEY_MINUS ? -10 : 10); return true; }
        if (event.hasControlDown() && key == InputConstants.KEY_F) { find(); return true; }
        if (preferences) {
            if (key == InputConstants.KEY_DOWN || key == InputConstants.KEY_UP) { preferenceScroll = Math.clamp(preferenceScroll + (key == InputConstants.KEY_DOWN ? 28 : -28), 0, maxPreference); return true; }
            if (client.open.matches(event)) { onClose(); return true; }
            return super.keyPressed(event);
        }
        boolean lists = view == Source.LOCAL || speaker != null;
        if (speaker == null && key == InputConstants.KEY_L && !event.repeat()) { listen(!prefs.listen); return true; }
        if (speaker == null && key >= InputConstants.KEY_1 && key <= InputConstants.KEY_4) {
            show(List.of(Source.LOCAL, Source.SPOTIFY, Source.YOUTUBE, Source.YTMUSIC).get(key - InputConstants.KEY_1));
            return true;
        }
        if (transportKey(event)) return true;
        if (lists && listKey(event, enter)) return true;
        if (client.open.matches(event)) { onClose(); return true; }
        return super.keyPressed(event);
    }

    private void find() {
        if (view == Source.LOCAL || speaker != null) {
            if (tab == Tab.QUEUE) show(Tab.SONGS);
            if (speaker != null && compactSpeaker(compact())) setup = false;
            type(Typing.SEARCH);
        } else if (session() == null) type(Typing.ASK);
    }

    private boolean transportKey(KeyEvent event) {
        boolean local = view == Source.LOCAL || speaker != null;
        switch (event.key()) {
            case InputConstants.KEY_SPACE -> { if (!event.repeat()) toggle(); }
            case InputConstants.KEY_LEFT, InputConstants.KEY_RIGHT -> {
                int way = event.key() == InputConstants.KEY_LEFT ? -1 : 1;
                if (event.hasShiftDown()) { if (!event.repeat()) step(way); } else seek(elapsed() + way * 5000);
            }
            case InputConstants.KEY_N -> { if (!event.repeat()) step(1); }
            case InputConstants.KEY_P -> { if (!event.repeat()) step(-1); }
            case InputConstants.KEY_SLASH -> find();
            case InputConstants.KEY_M -> { if (!local) return false; deck.muted = !deck.muted; changed(false, false); }
            case InputConstants.KEY_S -> { if (!local) return false; deck.shuffle = !deck.shuffle; changed(false, false); say(deck.shuffle ? "Shuffle on" : "Shuffle off"); }
            case InputConstants.KEY_R -> { if (!local) return false; deck.repeat = (deck.repeat + 1) % 3; changed(false, false); say("Repeat " + REPEAT[deck.repeat].toLowerCase(Locale.ROOT)); }
            case InputConstants.KEY_MINUS, InputConstants.KEY_EQUALS -> {
                if (!local) return false;
                deck.volume = Math.clamp(deck.volume + (event.key() == InputConstants.KEY_MINUS ? -5 : 5), 0, 100);
                deck.muted = false;
                changed(false, false);
            }
            default -> { return false; }
        }
        return true;
    }

    private boolean listKey(KeyEvent event, boolean enter) {
        int key = event.key();
        var row = chosen();
        if (key == InputConstants.KEY_DOWN || key == InputConstants.KEY_UP) {
            int way = key == InputConstants.KEY_DOWN ? 1 : -1;
            if (event.hasAltDown() && row != null && row.kind == Kind.QUEUED) {
                if (deck.move(row.at, way > 0 ? row.at + 2 : row.at - 1)) { cursor += way; reveal = true; changed(false, false); }
            } else choose(way);
        } else if (key == InputConstants.KEY_PAGEDOWN || key == InputConstants.KEY_PAGEUP) choose(key == InputConstants.KEY_PAGEDOWN ? 8 : -8);
        else if (key == InputConstants.KEY_HOME || key == InputConstants.KEY_END) { cursor = -1; choose(key == InputConstants.KEY_HOME ? 1 : -1); }
        else if (key == InputConstants.KEY_TAB) show(Tab.values()[(tab.ordinal() + (event.hasShiftDown() ? 3 : 1)) % 4]);
        else if (key == InputConstants.KEY_BACKSPACE && group != null) { group = null; scroll = 0; }
        else if (key == InputConstants.KEY_F5) { client.library.refresh(); say("Reading your music"); }
        else if (row == null || row.track == null) return false;
        else if (enter) {
            if (row.kind == Kind.QUEUED) { deck.remove(row.at); deck.start(row.track.song()); changed(true, true); }
            else if (row.kind == Kind.NEXT) { deck.jump(row.track.song()); changed(true, true); }
            else select(row.track);
        } else if (key == InputConstants.KEY_Q) queue(row.track, event.hasShiftDown());
        else if (key == InputConstants.KEY_F) favourite(row.track);
        else if (key == InputConstants.KEY_DELETE && row.kind == Kind.QUEUED) { deck.remove(row.at); changed(false, false); }
        else return false;
        return true;
    }
}
