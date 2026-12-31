package stillwave;

import java.util.*;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.*;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.storage.*;
import net.minecraft.world.phys.Vec3;

/** Each dimension has sixteen optional link channels. Channel zero is private to a block. */
final class Receiver extends BlockEntity {
    private static final Map<ServerLevel, Map<Integer, Deck>> groups = new WeakHashMap<>();
    private int link, ticks;
    private Deck local = new Deck();
    private long lastWrite;
    private long songReported;
    /** Listeners by name, true with the file on their own computer. */
    private final Map<UUID, Map.Entry<String, Boolean>> listeners = new LinkedHashMap<>();
    private static final Map<ServerLevel, Set<Receiver>> loaded = new WeakHashMap<>();

    Receiver(BlockPos pos, BlockState state) {
        super(Stillwave.receiverType, pos, state);
    }

    private Map<Integer, Deck> channels() {
        return groups.computeIfAbsent((ServerLevel)getLevel(), level -> new HashMap<>());
    }

    Deck transport() {
        if (link > 0 && getLevel() instanceof ServerLevel)
            local = channels().computeIfAbsent(link, key -> local);
        return local;
    }

    void apply(Stillwave.Signal command) {
        if (lastWrite != 0 && Deck.now() - lastWrite < 30) return;
        var incoming = Deck.restore(command.deck());
        if (incoming == null) return;
        lastWrite = Deck.now();
        if (link != command.link()) {
            var before = transport();
            local = Deck.restore(before.snapshot());
            local.adopt(before);
            link = command.link();
            transport();
        } else {
            incoming.adopt(transport());
            local = incoming;
            if (link > 0) channels().put(link, local);
        }
        broadcast();
        tell();
    }

    void pulse() {
        transport().toggle();
        broadcast();
    }

    void report(ServerPlayer player, long song, boolean has) {
        var deck = transport();
        if (deck.song == null || deck.song.id() != song) return;
        if (songReported != song) { listeners.clear(); songReported = song; }
        if (listeners.size() >= 64 && !listeners.containsKey(player.getUUID())) return;
        var entry = Map.entry(player.getGameProfile().name(), has);
        if (entry.equals(listeners.put(player.getUUID(), entry))) return;
        tell();
    }

    private Stillwave.Status status() {
        var level = (ServerLevel)getLevel();
        var deck = transport();
        long song = deck.song == null ? 0 : deck.song.id();
        if (songReported != song) { listeners.clear(); songReported = song; }
        var center = Vec3.atCenterOf(getBlockPos());
        listeners.keySet().removeIf(id -> level.getPlayerByUUID(id) == null || level.getPlayerByUUID(id).distanceToSqr(center) > Math.pow(deck.range + 16, 2));
        var channels = new byte[17];
        var here = loaded.computeIfAbsent(level, key -> Collections.newSetFromMap(new WeakHashMap<>()));
        here.removeIf(speaker -> speaker.isRemoved() || speaker.getLevel() != level);
        for (var speaker : here) if (channels[speaker.link] < 99) channels[speaker.link]++;
        return new Stillwave.Status(getBlockPos(), song, true, listeners.size(),
            listeners.values().stream().filter(entry -> !entry.getValue()).map(Map.Entry::getKey).limit(16).toList(), channels);
    }

    private void tell() {
        var status = status();
        for (var player : ((ServerLevel)getLevel()).players())
            if (player.distanceToSqr(Vec3.atCenterOf(getBlockPos())) <= 36 && ServerPlayNetworking.canSend(player, Stillwave.Status.TYPE))
                ServerPlayNetworking.send(player, status);
    }

    void step() {
        if (ticks == 0) loaded.computeIfAbsent((ServerLevel)getLevel(), key -> Collections.newSetFromMap(new WeakHashMap<>())).add(this);
        var deck = transport();
        if (deck.playing && deck.elapsed() >= deck.song.length()) {
            deck.next(true);
            broadcast();
        } else if (deck.playing && ticks % 20 == 19) {
            notifyNearby();
        }
        ticks++;
    }

    void send(ServerPlayer player, boolean open) {
        if (ServerPlayNetworking.canSend(player, Stillwave.Signal.TYPE))
            ServerPlayNetworking.send(player, new Stillwave.Signal(getBlockPos(), link, open, transport().snapshot()));
        if (open && ServerPlayNetworking.canSend(player, Stillwave.Status.TYPE)) ServerPlayNetworking.send(player, status());
    }

    private void notifyNearby() {
        var center = Vec3.atCenterOf(getBlockPos());
        for (var player : ((ServerLevel)getLevel()).players()) {
            if (player.distanceToSqr(center) <= Math.pow(local.range + 8, 2)) send(player, false);
        }
    }

    private void broadcast() {
        setChanged();
        notifyNearby();
    }

    @Override protected void saveAdditional(ValueOutput out) {
        super.saveAdditional(out);
        out.putInt("Channel", link);
        out.putString("Set", Base64.getEncoder().encodeToString(transport().snapshot()));
    }

    @Override protected void loadAdditional(ValueInput in) {
        super.loadAdditional(in);
        link = Math.clamp(in.getIntOr("Channel", 0), 0, 16);
        String data = in.getStringOr("Set", "");
        if (data.length() > 9000) return;
        try {
            var saved = Deck.restore(Base64.getDecoder().decode(data));
            if (saved != null) local = saved;
        } catch (IllegalArgumentException corrupt) {
            local = new Deck();
        }
    }
}
