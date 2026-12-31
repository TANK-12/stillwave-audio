package stillwave;

import java.util.*;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;

/** Sum the gains before decoding. A room with many linked boxes needs only one stream. */
final class Rooms {
    record Room(int link, Deck deck, long seen) {}
    private static final class Voice {
        final Audio audio = new Audio();
        long id, started;
    }

    final Set<BlockPos> onAir = new HashSet<>();
    final Map<BlockPos, Room> boxes = new HashMap<>();
    private final Map<Object, Voice> voices = new HashMap<>();
    final Map<BlockPos, Stillwave.Status> statuses = new HashMap<>();
    /** Speakers whose range is drawn in the world, with the moment it ends. */
    final Map<BlockPos, Long> rings = new HashMap<>();
    private final Map<BlockPos, String> told = new HashMap<>();
    private final Map<BlockPos, Paste> pastes = new HashMap<>();
    private int ticks;
    private final Library library;
    private ClientLevel world;

    Rooms(Library library) { this.library = library; }

    boolean receive(Stillwave.Signal packet) {
        Deck deck = Deck.restore(packet.deck());
        if (deck == null || packet.link() > 16) return false;
        int link = packet.link();
        var previous = boxes.get(packet.pos());
        if (previous == null || previous.link != link) previous = link == 0 ? null :
            boxes.values().stream().filter(room -> room.link == link).findFirst().orElse(null);
        if (previous != null) deck.adopt(previous.deck);
        if (link > 0) boxes.replaceAll((pos, box) ->
            box.link == link ? new Room(link, deck, box.seen) : box);
        var room = new Room(link, deck, Deck.now());
        boxes.put(packet.pos(), room);
        var paste = pastes.get(packet.pos());
        if (paste != null && paste.acknowledge(room)) pastes.remove(packet.pos());
        return true;
    }

    /** A link change keeps the host's deck. Wait for that deck before applying the knobs. */
    private static final class Paste {
        final Client.Preset preset;
        final boolean join;
        final java.util.function.Consumer<String> message;
        final long deadline = Deck.now() + 5000;
        long ready;
        boolean sent;

        Paste(Client.Preset preset, boolean join, java.util.function.Consumer<String> message) {
            this.preset = preset;
            this.join = join;
            this.message = message;
        }

        boolean acknowledge(Room room) {
            if (room.link != preset.channel()) return false;
            if (join || room.deck.range == preset.range() && room.deck.volume == preset.volume()) {
                message.accept(join ? "Joined channel " + room.link : "Setup pasted");
                return true;
            }
            if (!sent && ready == 0) ready = Deck.now() + 60;
            return false;
        }
    }

    void paste(BlockPos pos, Client.Preset preset, java.util.function.Consumer<String> message) {
        var room = boxes.get(pos);
        if (room == null) { message.accept("Speaker unavailable"); return; }
        boolean change = room.link != preset.channel();
        boolean join = change && preset.channel() != 0 && linked(pos, preset.channel()) > 0;
        var paste = new Paste(preset, join, message);
        pastes.put(pos, paste);
        message.accept("Waiting for speaker");
        if (change) transmit(pos, preset.channel(), room.deck);
        else paste.ready = Deck.now() + 60;
    }

    private boolean updatePaste(BlockPos pos, Paste paste, long now) {
        var room = boxes.get(pos);
        if (room == null || now >= paste.deadline) {
            paste.message.accept("No confirmation. Retry paste");
            return true;
        }
        if (paste.ready == 0 || now < paste.ready || paste.sent || room.link != paste.preset.channel()) return false;
        // Keep the displayed host state intact until its confirmation arrives.
        var copy = Deck.restore(room.deck.snapshot());
        copy.range = paste.preset.range();
        copy.volume = paste.preset.volume();
        paste.sent = true;
        transmit(pos, room.link, copy);
        return false;
    }

    void send(BlockPos pos, int channel, Deck deck) {
        pastes.remove(pos);
        // A guest may browse for minutes while the deck is paused. Give their first edit
        // a fresh response window so the timeout can't evict the room before the reply.
        boxes.computeIfPresent(pos, (key, room) -> room.deck == deck
                ? new Room(room.link, deck, Deck.now()) : room);
        transmit(pos, channel, deck);
    }

    private void transmit(BlockPos pos, int channel, Deck deck) {
        if (ClientPlayNetworking.canSend(Stillwave.Signal.TYPE))
            ClientPlayNetworking.send(new Stillwave.Signal(pos, channel, false, deck.snapshot()));
    }

    /** Tell the host whether this computer has the song, once per song. Old hosts are left alone. */
    private void tell(BlockPos pos, Deck deck) {
        if (deck.song == null || library.scanning.get() && library.lookup(deck.song) == null) return;
        boolean has = library.lookup(deck.song) != null;
        String state = deck.song.id() + ":" + has;
        if (state.equals(told.get(pos)) || !ClientPlayNetworking.canSend(Stillwave.Status.TYPE)) return;
        told.put(pos, state);
        ClientPlayNetworking.send(new Stillwave.Status(pos, deck.song.id(), has, 0, List.of(), new byte[0]));
    }

    /** Speakers on a channel, as far as the host or this client knows. */
    int linked(BlockPos pos, int channel) {
        var status = statuses.get(pos);
        if (status != null && status.channels().length == 17) return status.channels()[channel];
        return (int)boxes.values().stream().filter(room -> room.link == channel).count();
    }

    private void ring(Minecraft game, BlockPos pos, int range, int color) {
        int points = Math.clamp(range * 5, 40, 160);
        for (int i = ticks / 4 % 4; i < points; i += 4) {
            double angle = 2 * Math.PI * i / points, x = pos.getX() + .5 + range * Math.cos(angle), z = pos.getZ() + .5 + range * Math.sin(angle);
            world.addParticle(i % 8 == 0 ? net.minecraft.core.particles.ParticleTypes.END_ROD : net.minecraft.core.particles.ParticleTypes.GLOW,
                true, true, x, pos.getY() + .65, z, 0, .006, 0);
        }
    }

    void clear() {
        pastes.clear();
        statuses.clear();
        rings.clear();
        told.clear();
        voices.values().forEach(voice -> voice.audio.close());
        voices.clear();
        boxes.clear();
        onAir.clear();
    }

    boolean tick(Minecraft game) {
        if (world != game.level) {
            clear();
            world = game.level;
        }
        if (world == null || game.player == null || boxes.isEmpty() && voices.isEmpty()) return false;
        if (++ticks % 4 == 0) {
            rings.entrySet().removeIf(ring -> Deck.now() > ring.getValue() || !boxes.containsKey(ring.getKey()));
            for (var pos : rings.keySet()) ring(game, pos, boxes.get(pos).deck.range, PlayerScreen.ACCENTS[Client.instance.settings.theme]);
        }
        var camera = game.gameRenderer.mainCamera();
        var ear = camera.position();
        long now = Deck.now();
        var gains = new HashMap<Object, Spatial.Mix>();
        var decks = new HashMap<Object, Deck>();
        boxes.entrySet().removeIf(entry -> {
            var pos = entry.getKey();
            var room = entry.getValue();
            var deck = room.deck;
            boolean fresh = now - room.seen <= 3000;
            var state = world.getBlockState(pos);
            boolean venue = state.is(Broadcast.HOSTS);
            if (!fresh && deck.playing || !venue && !(state.getBlock() instanceof Stillwave.Speaker)) return true;
            double distance = game.player.distanceToSqr(pos.getX()+.5, pos.getY()+.5, pos.getZ()+.5);
            if (!venue && fresh && distance <= Math.pow(deck.range + 8, 2)) tell(pos, deck);
            if (!deck.playing) return !rings.containsKey(pos) && distance > 100;
            if (library.lookup(deck.song) == null) return false;
            var pan = Spatial.gain(pos.getX()+.5-ear.x, pos.getY()+.5-ear.y, pos.getZ()+.5-ear.z,
                camera.yRot(), deck.range, 1);
            var gain = venue ? Venue.mix(game, pos, deck.range) : new Spatial.Mix(pan.left(), pan.right(), 0, 0);
            if (gain.peak() * deck.gain() > .001f) {
                Object key = room.link == 0 ? pos : Integer.valueOf(room.link);
                gains.merge(key, gain, Spatial.Mix::plus);
                decks.put(key, deck);
            }
            return false;
        });
        pastes.entrySet().removeIf(entry -> updatePaste(entry.getKey(), entry.getValue(), now));
        told.keySet().retainAll(boxes.keySet());
        statuses.keySet().retainAll(boxes.keySet());
        var active = gains.keySet().stream().sorted(Comparator.comparingDouble(key -> -gains.get(key).peak()))
            .limit(8).toList();
        voices.entrySet().removeIf(entry -> {
            if (active.contains(entry.getKey())) return false;
            entry.getValue().audio.close();
            return true;
        });
        onAir.clear();
        boolean audible = false;
        for (var key : active) {
            var voice = voices.computeIfAbsent(key, ignored -> new Voice());
            var deck = decks.get(key);
            var gain = gains.get(key);
            gain.apply(voice.audio, deck.gain());
            if (voice.id != deck.song.id() || (now - voice.started > 1200 &&
                    Math.abs(voice.audio.position() - deck.elapsed()) > 300 && voice.audio.error().isEmpty())) {
                voice.id = deck.song.id();
                voice.started = now;
                voice.audio.play(library.lookup(deck.song).file(), deck.elapsed(), false);
            }
            if (voice.audio.error().isEmpty()) {
                audible = true;
                if (key instanceof BlockPos pos && Venue.host(pos)) onAir.add(pos);
            }
        }
        return audible;
    }
}
