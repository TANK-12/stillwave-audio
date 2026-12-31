package stillwave;

import java.util.*;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.level.*;
import net.minecraft.tags.TagKey;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.phys.Vec3;

/** Session decks for opt-in controllers. Only song fingerprints and transport state travel. */
final class Broadcast {
    static final TagKey<Block> HOSTS = TagKey.create(Registries.BLOCK, Stillwave.id("music_hosts"));
    private static final Map<ServerLevel, Map<BlockPos, Broadcast>> stations = new WeakHashMap<>();
    private Deck deck = new Deck();
    private long last;

    private Broadcast() { deck.range = 64; }

    static void command(ServerPlayer player, Stillwave.Signal packet) {
        if (packet.link() != 0) return;
        var level = player.level();
        var pos = packet.pos();
        var local = stations.computeIfAbsent(level, key -> new HashMap<>());
        if (packet.open()) {
            var station = local.getOrDefault(pos, new Broadcast());
            if (ServerPlayNetworking.canSend(player, Stillwave.Signal.TYPE))
                ServerPlayNetworking.send(player, new Stillwave.Signal(pos, 0, true, station.deck.snapshot()));
            return;
        }
        var next = Deck.restore(packet.deck());
        if (next == null || !local.containsKey(pos) && local.size() >= 128) return;
        var station = local.computeIfAbsent(pos, key -> new Broadcast());
        if (Deck.now() - station.last < 30) return;
        station.last = Deck.now();
        next.adopt(station.deck);
        next.range = 64;
        station.deck = next;
        station.send(level, pos);
    }

    static void tick(ServerLevel level) {
        var local = stations.get(level);
        if (local == null) return;
        local.entrySet().removeIf(entry -> {
            var pos = entry.getKey();
            var station = entry.getValue();
            if (!level.isLoaded(pos) || !level.getBlockState(pos).is(HOSTS)) return true;
            var deck = station.deck;
            if (!deck.playing) return Deck.now() - station.last > 3600000;
            if (deck.elapsed() >= deck.song.length()) {
                deck.next(true);
                station.send(level, pos);
            } else if (level.getGameTime() % 20 == 0) station.send(level, pos);
            return false;
        });
    }

    private void send(ServerLevel level, BlockPos pos) {
        var message = new Stillwave.Signal(pos, 0, false, deck.snapshot());
        for (var player : level.players())
            if (player.distanceToSqr(Vec3.atCenterOf(pos)) <= 112 * 112 && ServerPlayNetworking.canSend(player, Stillwave.Signal.TYPE))
                ServerPlayNetworking.send(player, message);
    }
}
