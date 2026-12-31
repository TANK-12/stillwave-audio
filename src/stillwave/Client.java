package stillwave;

import com.mojang.blaze3d.platform.InputConstants;
import java.util.*;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.*;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.fabricmc.fabric.api.client.screen.v1.*;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.*;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.*;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.sounds.SoundSource;

public final class Client implements ClientModInitializer {
    static final String VERSION = FabricLoader.getInstance().getModContainer("stillwave").map(mod -> mod.getMetadata().getVersion().getFriendlyString()).orElse("");
    static Client instance;
    record Preset(int channel, int range, int volume) {}
    final Settings settings = new Settings(FabricLoader.getInstance().getConfigDir());
    final Library library = new Library(FabricLoader.getInstance().getGameDir());
    final Audio headphones = new Audio();
    final Rooms rooms = new Rooms(library);
    final Covers covers = new Covers();
    final Remote remote = new Remote(Remote::system, this::cover);
    final Listener listener = new Listener(Listener::system);
    final Meter meter = new Meter();
    /** Speaker setup to paste elsewhere. Kept until the game closes. */
    Preset preset;
    Media.Source lastView = Media.Source.LOCAL;
    boolean explained;
    java.util.function.Consumer<java.net.URI> browser = com.mojang.blaze3d.Blaze3D::openUri;
    private String lastLive = "";
    private boolean ducking;
    private int ticks;
    long changed = Deck.now();
    KeyMapping open;
    String error = "";

    @Override public void onInitializeClient() {
        instance = this;
        open = KeyMappingHelper.registerKeyMapping(
            new KeyMapping("key.stillwave.open", InputConstants.KEY_U, KeyMapping.Category.MISC));
        ClientPlayNetworking.registerGlobalReceiver(Stillwave.Signal.TYPE, (packet, context) -> {
            if (packet.deck().length == 0 && packet.open()) {
                if (packet.link() == 1) quickPlay();
                else show(null);
                return;
            }
            if (rooms.receive(packet) && packet.open()) show(packet.pos());
        });
        ClientPlayNetworking.registerGlobalReceiver(Stillwave.Status.TYPE, (packet, context) -> rooms.statuses.put(packet.pos(), packet));
        ScreenEvents.AFTER_INIT.register((game, screen, width, height) -> {
            if (screen instanceof TitleScreen || screen instanceof PauseScreen) addButton(screen, width, height);
        });
        HudElementRegistry.addLast(Stillwave.id("now_playing"), graphics -> {
            if (Minecraft.getInstance().gui.screen() == null) Hud.draw(this, graphics, false);
        });
        ClientTickEvents.END_CLIENT_TICK.register(this::tick);
        ClientLifecycleEvents.CLIENT_STOPPING.register(game -> {
            settings.save();
            listener.close();
            remote.close();
            covers.close();
            headphones.close();
            rooms.clear();
        });
        settings.badges.forEach(remote::correct);
        library.refresh();
    }

    private void cover(String identity, byte[] image) {
        if (image != null) covers.receive(identity, image, (track, ratio) -> remote.shape(track, ratio));
    }

    void browse(java.net.URI uri) { browser.accept(uri); }

    void openFolder() {
        try {
            java.nio.file.Files.createDirectories(library.root);
            com.mojang.blaze3d.Blaze3D.openPath(library.root);
        } catch (java.io.IOException failed) {
            error = "Could not open the music folder";
        }
    }

    /** Music started here by hand. Whatever another app plays steps aside if that is wanted. */
    void focus() {
        var other = settings.solo ? remote.current() : null;
        if (other != null && other.allows(Media.PAUSE)) remote.send(other, Media.Command.PAUSE, 0);
    }

    void toggle(Media.Session session) {
        if (!session.canToggle()) return;
        if (!session.playing() && settings.solo && settings.pocket.playing) {
            settings.pocket.toggle();
            play(false);
        }
        remote.send(session, Media.Command.TOGGLE, 0);
    }

    private void addButton(Screen screen, int width, int height) {
        var widgets = Screens.getWidgets(screen);
        for (int top = 8; top + 20 < height - 12; top += 23) {
            for (int left : new int[]{width - 76, 8}) {
                boolean clear = true;
                for (var widget : widgets) {
                    if (widget.getX() < left + 70 && widget.getRight() > left - 2
                            && widget.getY() < top + 22 && widget.getBottom() > top - 2) clear = false;
                }
                if (!clear) continue;
                widgets.add(Button.builder(Component.literal("Stillwave"), button -> show(null))
                    .bounds(left, top, 68, 20).build());
                return;
            }
        }
    }

    void show(BlockPos pos) {
        var gui = Minecraft.getInstance().gui;
        if (gui.screen() instanceof PlayerScreen) return;
        gui.setScreen(new PlayerScreen(this, gui.screen(), pos));
    }

    void quickPlay() {
        Deck deck = settings.pocket;
        var tracks = library.view.tracks();
        if (deck.song == null && deck.queue.isEmpty()) {
            if (tracks.isEmpty()) { show(null); return; }
            deck.choose(tracks.getFirst().song(), tracks.stream().map(Library.Track::song).toList());
        } else deck.toggle();
        // This request arrives from the server. Only a local button can control other apps.
        play(false);
    }

    void play(boolean blend) {
        var deck = settings.pocket;
        var track = library.lookup(deck.song);
        error = "";
        changed = Deck.now();
        if (track == null || !deck.playing) {
            if (track == null && deck.playing) error = "Track unavailable here";
            deck.playing = false;
            headphones.pause();
        } else {
            Venue.mix(Minecraft.getInstance(), null, 56).apply(headphones, deck.gain());
            headphones.play(track.file(), deck.elapsed(), blend && settings.fade);
        }
    }

    private void tick(Minecraft game) {
        Venue.scan(game);
        remote.enable(settings.live || settings.listen);
        Levels.sensitivity(settings.sensitivity / 100f);
        var other = remote.current();
        listener.update(settings.listen, settings.appOnly, other);
        if (settings.live && other != null && !other.identity().equals(lastLive)) { lastLive = other.identity(); if (!settings.pocket.playing) changed = Deck.now(); }
        while (open.consumeClick()) if (game.gui.screen() == null) show(null);
        var pocket = settings.pocket;
        if (pocket.playing && pocket.song != null) {
            Venue.mix(game, null, 56).apply(headphones, pocket.gain());
            pocket.seek((int)headphones.position());
            if (!headphones.error().isEmpty()) {
                error = headphones.error();
                pocket.playing = false;
                changed = Deck.now();
            } else if (headphones.ended() || (settings.fade && pocket.song.length() > 2 * Audio.FADE_MS
                    && pocket.canAdvance() && pocket.elapsed() >= pocket.song.length() - Audio.FADE_MS)) {
                pocket.next(true);
                play(true);
            }
        }
        boolean roomPlaying = rooms.tick(game);
        if (pocket.playing && !rooms.onAir.isEmpty()) {
            pocket.playing = false;
            play(false);
        }
        boolean audible = roomPlaying || (pocket.playing && pocket.gain() > 0) || settings.live && other != null;
        boolean quiet = settings.duck && audible;
        if (quiet != ducking || (++ticks % 10 == 0 && quiet)) {
            for (var source : List.of(SoundSource.MUSIC, SoundSource.RECORDS)) {
                game.getSoundManager().updateCategoryVolume(source, quiet ? 0f : game.options.getSoundSourceVolume(source));
            }
            ducking = quiet;
        }
    }
}
