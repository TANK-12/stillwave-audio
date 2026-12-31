package stillwave;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.*;

final class Hud {
    static final int HEIGHT = 38;
    static int width(int window) { return Math.min(196, window - 10); }

    static void draw(Client client, GuiGraphicsExtractor graphics, boolean preview) {
        var paint = new Paint(graphics);
        client.covers.sweep();
        if (!preview) speaker(client, paint);
        var settings = client.settings;
        var deck = settings.pocket;
        int accent = PlayerScreen.ACCENTS[settings.theme];
        var session = deck.playing || !settings.live ? null : client.remote.current();
        var track = client.library.lookup(deck.song);
        long age = Deck.now() - client.changed;
        if (!preview && (settings.hud == 0 || track == null && session == null || settings.hud == 1 && age > 7000)) return;
        double strength = preview || settings.hud == 2 ? 1 : Math.clamp((7000 - age) / 700.0, 0, 1);
        if (strength < .04) return;
        var source = session == null ? Media.Source.LOCAL : client.remote.source(session);
        int color = Paint.color(source, accent), width = width(graphics.guiWidth());
        int x = 5 + (graphics.guiWidth() - width - 10) * settings.hudX / 100, y = 5 + (graphics.guiHeight() - HEIGHT - 10) * settings.hudY / 100;
        String title = session != null ? session.title() : track != null ? track.title() : "Now playing";
        String artist = session != null ? session.artist().isBlank() ? session.name() : session.artist() : track != null ? track.artist() : "Drag to position";
        if (preview) paint.frame(x - 2, y - 2, width + 4, HEIGHT + 4, Paint.alpha(accent, .85));
        paint.box(x, y, width, HEIGHT, Paint.alpha(0xe610131b, strength), Paint.alpha(0xff272d3d, strength));
        if (strength > .35) {
            int seed = Paint.seed(artist + "|" + title);
            paint.cover(session != null ? client.covers.live(session.identity()) : client.covers.of(track), true, x + 6, y + 6, 24, seed, source);
        }
        int room = width - 36 - 20;
        paint.text(title, x + 37, y + 7, room, Paint.alpha(Paint.PAPER, strength));
        paint.text(artist, x + 37, y + 20, room, Paint.alpha(Paint.SOFT, strength));
        paint.icon(Paint.icon(source), x + width - 16, y + 6, Paint.alpha(color, strength));
        if (client.listener.state() == Listener.State.LISTENING && (!settings.appOnly || client.remote.current() != null)) {
            double[] snap = Levels.stereoSnapshot();
            for (int i = 0; i < 3; i++) {
                double e = Math.max(snap[i * 2], snap[8 + i * 2]);
                int bar = Math.clamp((int)Math.round(2 + Math.pow(e, .6) * 7), 2, 9);
                paint.rect(x + width - 16 + i * 3, y + 29 - bar, 2, bar, Paint.alpha(Paint.LIVE, strength));
            }
        }
        int length = session != null ? session.length() : track != null ? track.song().length() : 0;
        long at = session != null ? session.elapsed(Deck.now()) : deck.elapsed();
        paint.rect(x + 1, y + HEIGHT - 3, width - 2, 2, Paint.alpha(0xff374054, strength));
        if (length > 0) paint.rect(x + 1, y + HEIGHT - 3, (int)((width - 2) * at / length), 2, Paint.alpha(color, strength));
    }

    /** What the speaker under the crosshair is linked to and how far it reaches. */
    private static void speaker(Client client, Paint paint) {
        var game = Minecraft.getInstance();
        if (!(game.hitResult instanceof BlockHitResult hit) || hit.getType() != HitResult.Type.BLOCK) return;
        BlockPos pos = hit.getBlockPos();
        var room = client.rooms.boxes.get(pos);
        if (room == null) return;
        var deck = room.deck();
        var track = client.library.lookup(deck.song);
        String first = (room.link() == 0 ? "Solo speaker" : "Channel " + room.link()) + "  ·  " + deck.range + " blocks";
        String second = deck.song == null ? "" : track == null ? "Song not on this PC" : track.title();
        int width = Math.min(200, Math.max(paint.width(first), paint.width(second)) + 16), x = (paint.canvas.guiWidth() - width) / 2, y = paint.canvas.guiHeight() / 2 + 14;
        paint.box(x, y, width, second.isEmpty() ? 18 : 30, 0xd010131b, 0xff272d3d);
        paint.center(first, x + width / 2, y + 5, width - 8, Paint.PAPER);
        paint.center(second, x + width / 2, y + 17, width - 8, track == null ? Paint.WARM_TEXT : Paint.SOFT);
    }
}
