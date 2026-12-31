package stillwave;

import java.util.*;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.creativetab.v1.CreativeModeTabEvents;
import net.fabricmc.fabric.api.networking.v1.*;
import net.fabricmc.fabric.api.object.builder.v1.block.entity.FabricBlockEntityTypeBuilder;
import net.minecraft.core.*;
import net.minecraft.core.registries.*;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.*;
import net.minecraft.server.level.*;
import net.minecraft.world.*;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.*;
import net.minecraft.world.item.context.BlockPlaceContext;
import net.minecraft.world.level.*;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.block.entity.*;
import net.minecraft.world.level.block.sounds.BlockSoundSets;
import net.minecraft.world.level.block.state.*;
import net.minecraft.world.level.block.state.properties.*;
import net.minecraft.world.level.material.PushReaction;
import net.minecraft.world.level.redstone.Orientation;
import net.minecraft.world.phys.*;
import net.minecraft.world.phys.shapes.*;

public final class Stillwave implements ModInitializer {
    static Identifier id(String name) {
        return Identifier.fromNamespaceAndPath("stillwave", name);
    }

    static BlockEntityType<Receiver> receiverType;
    static Item playerItem;
    static Block desk, studio;

    record Signal(BlockPos pos, int link, boolean open, byte[] deck) implements CustomPacketPayload {
        static final Type<Signal> TYPE = new Type<>(id("transport"));
        @Override public Type<Signal> type() { return TYPE; }

        Signal(FriendlyByteBuf buffer) {
            this(buffer.readBlockPos(), buffer.readUnsignedByte(), buffer.readBoolean(), buffer.readByteArray(6600));
        }

        void write(FriendlyByteBuf buffer) {
            buffer.writeBlockPos(pos);
            buffer.writeByte(link);
            buffer.writeBoolean(open);
            buffer.writeByteArray(deck);
        }
    }

    /** Who can hear a speaker. Names of listeners without the file and how many speakers use each channel. Never file names. */
    record Status(BlockPos pos, long song, boolean has, int listeners, List<String> missing, byte[] channels) implements CustomPacketPayload {
        static final Type<Status> TYPE = new Type<>(id("status"));
        @Override public Type<Status> type() { return TYPE; }

        static Status read(FriendlyByteBuf buffer) {
            var pos = buffer.readBlockPos();
            long song = buffer.readLong();
            boolean has = buffer.readBoolean();
            int listeners = buffer.readUnsignedByte(), count = Math.min(16, buffer.readUnsignedByte());
            var names = new ArrayList<String>();
            for (int i = 0; i < count; i++) names.add(buffer.readUtf(64));
            return new Status(pos, song, has, listeners, names, buffer.readByteArray(17));
        }

        void write(FriendlyByteBuf buffer) {
            buffer.writeBlockPos(pos);
            buffer.writeLong(song);
            buffer.writeBoolean(has);
            buffer.writeByte(Math.min(255, listeners));
            buffer.writeByte(Math.min(16, missing.size()));
            for (String name : missing.subList(0, Math.min(16, missing.size()))) buffer.writeUtf(name, 64);
            buffer.writeByteArray(channels);
        }
    }

    @Override public void onInitialize() {
        desk = speaker("desk", false);
        studio = speaker("studio", true);
        receiverType = Registry.register(BuiltInRegistries.BLOCK_ENTITY_TYPE, id("speaker"),
            FabricBlockEntityTypeBuilder.create(Receiver::new, desk, studio).build());
        var key = ResourceKey.create(Registries.ITEM, id("player"));
        playerItem = Registry.register(BuiltInRegistries.ITEM, key, new Portable(new Item.Properties().setId(key).stacksTo(1)));
        CreativeModeTabEvents.modifyOutputEvent(CreativeModeTabs.TOOLS_AND_UTILITIES).register(output -> {
            output.accept(playerItem);
            output.accept(desk.asItem());
            output.accept(studio.asItem());
        });
        net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents.END_LEVEL_TICK.register(Broadcast::tick);
        PayloadTypeRegistry.clientboundPlay().register(Signal.TYPE, CustomPacketPayload.codec(Signal::write, Signal::new));
        PayloadTypeRegistry.serverboundPlay().register(Signal.TYPE, CustomPacketPayload.codec(Signal::write, Signal::new));
        ServerPlayNetworking.registerGlobalReceiver(Signal.TYPE, (packet, context) -> {
            var player = context.player();
            var level = player.level();
            var pos = packet.pos();
            if (packet.link() > 16 || player.isSpectator()
                    || player.distanceToSqr(Vec3.atCenterOf(pos)) > 36
                    || !level.isLoaded(pos) || !level.mayInteract(player, pos)) return;
            if (level.getBlockState(pos).is(Broadcast.HOSTS)) Broadcast.command(player, packet);
            else if (!packet.open() && level.getBlockEntity(pos) instanceof Receiver receiver) receiver.apply(packet);
        });
        PayloadTypeRegistry.clientboundPlay().register(Status.TYPE, CustomPacketPayload.codec(Status::write, Status::read));
        PayloadTypeRegistry.serverboundPlay().register(Status.TYPE, CustomPacketPayload.codec(Status::write, Status::read));
        ServerPlayNetworking.registerGlobalReceiver(Status.TYPE, (packet, context) -> {
            var player = context.player();
            var level = player.level();
            if (player.distanceToSqr(Vec3.atCenterOf(packet.pos())) > 80 * 80 || !level.isLoaded(packet.pos())) return;
            if (level.getBlockEntity(packet.pos()) instanceof Receiver receiver) receiver.report(player, packet.song(), packet.has());
        });
    }

    private static Block speaker(String name, boolean tall) {
        var key = ResourceKey.create(Registries.BLOCK, id(name));
        var settings = BlockBehaviour.Properties.of().setId(key).noOcclusion().dynamicShape()
            .strength(1.5f).sound(BlockSoundSets.METAL).pushReaction(PushReaction.IMMOVEABLE);
        var block = Registry.register(BuiltInRegistries.BLOCK, key, new Speaker(settings, tall));
        var itemKey = ResourceKey.create(Registries.ITEM, id(name));
        Registry.register(BuiltInRegistries.ITEM, itemKey,
            new BlockItem(block, new Item.Properties().setId(itemKey).useBlockDescriptionPrefix()));
        return block;
    }

    static final class Portable extends Item {
        Portable(Properties settings) { super(settings); }

        @Override public InteractionResult use(Level level, Player player, InteractionHand hand) {
            if (player instanceof ServerPlayer serverPlayer && ServerPlayNetworking.canSend(serverPlayer, Signal.TYPE)) {
                ServerPlayNetworking.send(serverPlayer, new Signal(BlockPos.ZERO, player.isShiftKeyDown() ? 1 : 0, true, new byte[0]));
            }
            return InteractionResult.SUCCESS;
        }
    }

    static final class Speaker extends Block implements EntityBlock {
        static final EnumProperty<Direction> FACING = BlockStateProperties.HORIZONTAL_FACING;
        static final BooleanProperty POWERED = BlockStateProperties.POWERED;
        final boolean tall;

        Speaker(Properties settings, boolean tall) {
            super(settings);
            this.tall = tall;
            registerDefaultState(defaultBlockState().setValue(FACING, Direction.NORTH).setValue(POWERED, false));
        }

        @Override protected void createBlockStateDefinition(StateDefinition.Builder<Block, BlockState> builder) {
            builder.add(FACING, POWERED);
        }

        @Override protected VoxelShape getShape(BlockState state, BlockGetter level, BlockPos pos, CollisionContext context) {
            if (tall) return box(4, 0, 4, 12, 16, 12);
            return state.getValue(FACING).getAxis() == Direction.Axis.Z
                ? box(2, 0, 3, 14, 11, 13) : box(3, 0, 2, 13, 11, 14);
        }

        @Override public BlockState getStateForPlacement(BlockPlaceContext context) {
            return defaultBlockState().setValue(FACING, context.getHorizontalDirection().getOpposite())
                .setValue(POWERED, context.getLevel().hasNeighborSignal(context.getClickedPos()));
        }

        @Override protected BlockState rotate(BlockState state, Rotation rotation) {
            return state.setValue(FACING, rotation.rotate(state.getValue(FACING)));
        }

        @Override protected BlockState mirror(BlockState state, Mirror mirror) {
            return rotate(state, mirror.getRotation(state.getValue(FACING)));
        }

        @Override protected InteractionResult useWithoutItem(BlockState state, Level level, BlockPos pos,
                                                             Player player, BlockHitResult hit) {
            if (player instanceof ServerPlayer server && level.getBlockEntity(pos) instanceof Receiver receiver)
                receiver.send(server, true);
            return InteractionResult.SUCCESS;
        }

        @Override protected void neighborChanged(BlockState state, Level level, BlockPos pos, Block source,
                                                  Orientation orientation, boolean moving) {
            if (level.isClientSide()) return;
            boolean powered = level.hasNeighborSignal(pos);
            if (powered == state.getValue(POWERED)) return;
            level.setBlock(pos, state.setValue(POWERED, powered), Block.UPDATE_CLIENTS);
            if (powered && level.getBlockEntity(pos) instanceof Receiver receiver) receiver.pulse();
        }

        @Override public BlockEntity newBlockEntity(BlockPos pos, BlockState state) { return new Receiver(pos, state); }

        @Override public <T extends BlockEntity> BlockEntityTicker<T> getTicker(Level level, BlockState state, BlockEntityType<T> type) {
            return level.isClientSide() || type != receiverType ? null :
                (world, pos, block, entity) -> ((Receiver)entity).step();
        }
    }
}
