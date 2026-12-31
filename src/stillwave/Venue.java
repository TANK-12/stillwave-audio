package stillwave;

import java.util.*;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.tags.TagKey;
import net.minecraft.world.level.block.Block;

/** Optional interface for show controllers. The audio thread sees only immutable gains. */
public final class Venue {
    private static final TagKey<Block> SPEAKERS = TagKey.create(Registries.BLOCK, Stillwave.id("venue_speakers"));
    private static final Map<BlockPos, Integer> cabinets = new HashMap<>();
    private static ClientLevel world;
    private static boolean enabled() { return Client.instance.settings.venue; }
    private static int cursor;
    private static final int RADIUS = 48;
    private static final Set<BlockPos> stations = new HashSet<>();

    private static boolean linked(BlockPos host, BlockPos pos) {
        return pos.distSqr(host) <= RADIUS * RADIUS;
    }

    public static boolean open(BlockPos pos) {
        if (!host(pos) || !ClientPlayNetworking.canSend(Stillwave.Signal.TYPE)) return false;
        ClientPlayNetworking.send(new Stillwave.Signal(pos, 0, true, new byte[0]));
        return true;
    }

    static boolean host(BlockPos pos) {
        return pos != null && world != null && world.getBlockState(pos).is(Broadcast.HOSTS);
    }

    static void toggle() {
        Client.instance.settings.venue = !enabled();
        Client.instance.settings.save();
    }

    static String route(BlockPos host) {
        if (!enabled()) return "Stereo only";
        if (cabinets.isEmpty()) return "Auto · Stereo";
        int[] counts = new int[3];
        for (var entry : cabinets.entrySet()) if (linked(host, entry.getKey())) counts[entry.getValue()]++;
        if (counts[0] + counts[1] + counts[2] == 0) return "Auto · Stereo";
        return "Auto · L " + counts[0] + "   C " + counts[1] + "   R " + counts[2];
    }

    /** Positions on the front grilles, channel and measured output, for the optional light renderer. */
    public static double[] indicators() {
        if (!enabled() || cabinets.isEmpty()) return new double[0];
        var client = Client.instance;
        boolean pocket = client.settings.pocket.playing && client.settings.pocket.gain() > 0;
        if (!pocket && client.rooms.onAir.isEmpty()) return new double[0];
        double[] levels = Levels.snapshot();
        if (levels[0] + levels[1] + levels[2] < .02) return new double[0];
        double[] data = new double[5 * cabinets.size()];
        int at = 0;
        for (var entry : cabinets.entrySet()) {
            var pos = entry.getKey();
            if (!world.hasChunkAt(pos)) continue;
            boolean live = pocket && Minecraft.getInstance().player != null
                    && Minecraft.getInstance().player.distanceToSqr(pos.getX(), pos.getY(), pos.getZ()) < 56 * 56;
            if (!live && client.rooms.onAir.stream().noneMatch(host -> linked(host, pos))) continue;
            var state = world.getBlockState(pos);
            var facing = net.minecraft.world.level.block.HorizontalDirectionalBlock.FACING;
            if (!state.hasProperty(facing)) continue;
            var face = state.getValue(facing);
            int channel = entry.getValue();
            data[at++] = pos.getX() + .5 + face.getStepX() * .49;
            data[at++] = pos.getY() + .41;
            data[at++] = pos.getZ() + .5 + face.getStepZ() * .49;
            data[at++] = channel;
            data[at++] = Math.min(1, levels[0] * .55 + levels[channel] * .65);
        }
        return at == data.length ? data : Arrays.copyOf(data, at);
    }

    /** Inspect loaded palettes in small batches, including blocks placed since chunk load. */
    static void scan(Minecraft game) {
        if (world != game.level) {
            world = game.level;
            stations.clear();
            cabinets.clear();
            cursor = 0;
        }
        if (world == null || game.player == null || !enabled()) return;
        if (!net.fabricmc.loader.api.FabricLoader.getInstance().isModLoaded("vesperglass")) return;
        var center = game.player.chunkPosition();
        stations.clear();
        for (var pos : Client.instance.rooms.boxes.keySet()) {
            if (host(pos)) stations.add(pos);
        }
        // Keep a known array while walking beyond its last cabinet. Only a loaded block can confirm removal.
        cabinets.keySet().removeIf(pos -> {
            boolean near = Math.abs((pos.getX() >> 4) - center.x()) <= 4 && Math.abs((pos.getZ() >> 4) - center.z()) <= 4;
            boolean loaded = world.hasChunkAt(pos);
            if ((!near || !loaded) && stations.stream().noneMatch(host -> linked(host, pos))) return true;
            return loaded && !world.getBlockState(pos).is(SPEAKERS);
        });
        scanRow(center.x(), center.z() + cursor % 9 - 4, 4);
        // Membership belongs to the deck. Search the far side too, even if the listener is behind the stage.
        for (var pos : stations) {
            int cx = pos.getX() >> 4, cz = pos.getZ() >> 4;
            if (Math.abs(cx - center.x()) > 1 || Math.abs(cz - center.z()) > 1)
                scanRow(cx, cz + cursor % 7 - 3, 3);
        }
        cursor = (cursor + 1) % 63;
    }

    private static void scanRow(int center, int cz, int radius) {
        for (int cx = center - radius; cx <= center + radius; cx++) {
            var chunk = world.getChunkSource().getChunkNow(cx, cz);
            if (chunk == null) continue;
            var sections = chunk.getSections();
            for (int n = 0; n < sections.length; n++) {
                var section = sections[n];
                if (section.hasOnlyAir() || !section.maybeHas(state -> state.is(SPEAKERS))) continue;
                int base = chunk.getMinY() + n * 16;
                for (int cell = 0; cell < 4096; cell++) {
                    int x = cell & 15, z = cell >> 4 & 15, y = cell >> 8;
                    var state = section.getBlockState(x, y, z);
                    if (!state.is(SPEAKERS)) continue;
                    // Property objects belong to the block's own state definition.
                    var property = state.getBlock().getStateDefinition().getProperty("channel");
                    if (property == null || !(state.getValue(property) instanceof Integer channel) || channel < 0 || channel > 2) continue;
                    var pos = new BlockPos(cx * 16 + x, base + y, cz * 16 + z);
                    if (cabinets.size() < 256 || cabinets.containsKey(pos)) cabinets.put(pos, channel);
                }
            }
        }
    }

    static Spatial.Mix mix(Minecraft game, BlockPos host, int range) {
        var camera = game.gameRenderer.mainCamera();
        var ear = camera.position();
        var result = Spatial.Mix.QUIET;
        double participation = 0;
        double nearest = range;
        if (enabled()) for (var cabinet : cabinets.entrySet()) {
            var pos = cabinet.getKey();
            double dx = pos.getX() + .5 - ear.x, dy = pos.getY() + .5 - ear.y, dz = pos.getZ() + .5 - ear.z;
            double distance = Math.sqrt(dx * dx + dy * dy + dz * dz);
            if (host != null ? !linked(host, pos) : distance >= range) continue;
            participation += host == null ? Spatial.weight(distance, range) : 1;
            nearest = Math.min(nearest, distance);
            result = result.plus(Spatial.Mix.speaker(Spatial.gain(dx, dy, dz, camera.yRot(), range, 1), cabinet.getValue()));
        }
        if (participation > 0) {
            float scale = (float) Math.min(1, 1.7 / participation);
            result = new Spatial.Mix(result.left() * scale, result.right() * scale, result.fromRight() * scale, result.fromLeft() * scale);
            // Blend the pocket player back to headphones at the edge of the cabinet field.
            if (host == null && nearest > range - 12) {
                float fade = (float) ((nearest - range + 12) / 12);
                float back = fade * fade * (3 - 2 * fade);
                return new Spatial.Mix(back + (1 - back) * result.left(), back + (1 - back) * result.right(),
                        (1 - back) * result.fromRight(), (1 - back) * result.fromLeft());
            }
            return result;
        }
        float volume = host == null ? 1 : Spatial.gain(0, Math.sqrt(ear.distanceToSqr(net.minecraft.world.phys.Vec3.atCenterOf(host))), 0, 0, range, 1).left() * 1.41421356f;
        return new Spatial.Mix(volume, volume, 0, 0);
    }
}
