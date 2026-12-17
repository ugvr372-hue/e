package colordrop;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ClientboundSetActionBarTextPacket;
import net.minecraft.network.protocol.game.ClientboundSetSubtitleTextPacket;
import net.minecraft.network.protocol.game.ClientboundSetTitleTextPacket;
import net.minecraft.network.protocol.game.ClientboundSetTitlesAnimationPacket;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;

import java.util.*;

public class ColorDrop implements ModInitializer {
    private static final String[] IDS = {"red", "orange", "yellow", "lime", "blue", "purple", "white", "black"};
    private static final int[] RGB = {0xFF3333, 0xFF8800, 0xFFEE00, 0x66FF33, 0x3355FF, 0xAA33FF, 0xFFFFFF, 0x555555};
    private static final int FLAGS = Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE | Block.UPDATE_SUPPRESS_DROPS;
    private static final int ROUND = 30 * 20, ESCAPE = 5 * 20, HOLE = 50;

    private enum Phase { WAITING, RUNNING, HOLE }

    private final Random random = new Random();
    private final Map<BlockPos, BlockState> saved = new LinkedHashMap<>();
    private UUID playerId;
    private ServerLevel level;
    private Block target;
    private Phase phase;
    private int ticks, sinceRound, color;

    @Override
    public void onInitialize() {
        CommandRegistrationCallback.EVENT.register((dispatcher, access, env) -> dispatcher.register(
            Commands.literal("colordrop")
                .then(Commands.literal("start").executes(c -> {
                    ServerPlayer p = c.getSource().getPlayerOrException();
                    restore();
                    playerId = p.getUUID();
                    phase = Phase.WAITING;
                    sinceRound = ROUND - 60; // first round in 3 seconds
                    return 1;
                }))
                .then(Commands.literal("stop").executes(c -> {
                    restore();
                    playerId = null;
                    return 1;
                }))));
        ServerTickEvents.END_SERVER_TICK.register(this::tick);
        ServerLifecycleEvents.SERVER_STOPPING.register(server -> { restore(); playerId = null; });
    }

    private void tick(MinecraftServer server) {
        if (playerId == null) return;
        ServerPlayer p = server.getPlayerList().getPlayer(playerId);
        if (p == null || !p.isAlive()) {
            restore();
            phase = Phase.WAITING;
            sinceRound = 0;
            return;
        }
        sinceRound++;
        if (phase == Phase.WAITING) {
            if (sinceRound >= ROUND) startRound(p);
            return;
        }
        ticks--;
        if (phase == Phase.RUNNING) {
            if (ticks % 20 == 0 && ticks > 0) {
                p.connection.send(new ClientboundSetActionBarTextPacket(text("Get on " + IDS[color].toUpperCase() + "!  " + ticks / 20)));
            }
            if (ticks <= 0) {
                deleteChunk();
                phase = Phase.HOLE;
                ticks = HOLE;
            }
        } else if (ticks <= 0) {
            restore();
            int x = p.getBlockX(), z = p.getBlockZ();
            int y = p.level().getHeight(Heightmap.Types.MOTION_BLOCKING, x, z);
            p.setDeltaMovement(0, 0, 0);
            p.teleportTo(x + 0.5, y + 1, z + 0.5);
            p.resetFallDistance();
            phase = Phase.WAITING;
        }
    }

    private Component text(String s) {
        return Component.literal(s).withStyle(style -> style.withColor(RGB[color]).withBold(true));
    }

    private void startRound(ServerPlayer p) {
        level = p.level();
        int baseX = p.getBlockX() & ~15, baseZ = p.getBlockZ() & ~15;

        // Back up the chunk before changing anything. Chests, furnaces etc. are left alone.
        for (int x = baseX; x < baseX + 16; x++)
            for (int z = baseZ; z < baseZ + 16; z++)
                for (int y = level.getMinY(); y <= level.getMaxY(); y++) {
                    BlockPos pos = new BlockPos(x, y, z);
                    BlockState state = level.getBlockState(pos);
                    if (!state.hasBlockEntity()) saved.put(pos, state);
                }

        // Scatter one 2x2 pad of each color on the surface.
        List<Integer> cells = new ArrayList<>();
        for (int i = 0; i < 16; i++) cells.add(i);
        Collections.shuffle(cells, random);
        for (int i = 0; i < IDS.length; i++) {
            Block block = concrete(i);
            for (int dx = 1; dx <= 2; dx++)
                for (int dz = 1; dz <= 2; dz++) {
                    int x = baseX + (cells.get(i) % 4) * 4 + dx;
                    int z = baseZ + (cells.get(i) / 4) * 4 + dz;
                    BlockPos pos = new BlockPos(x, level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z), z);
                    if (saved.containsKey(pos)) level.setBlock(pos, block.defaultBlockState(), FLAGS);
                }
        }

        color = random.nextInt(IDS.length);
        target = concrete(color);
        p.connection.send(new ClientboundSetTitlesAnimationPacket(0, 40, 10));
        p.connection.send(new ClientboundSetSubtitleTextPacket(Component.literal("Stand on this color!")));
        p.connection.send(new ClientboundSetTitleTextPacket(text("\u2588\u2588 " + IDS[color].toUpperCase() + " \u2588\u2588")));
        phase = Phase.RUNNING;
        ticks = ESCAPE;
        sinceRound = 0;
    }

    private static Block concrete(int i) {
        return BuiltInRegistries.BLOCK.getValue(Identifier.withDefaultNamespace(IDS[i] + "_concrete"));
    }

    private void deleteChunk() {
        for (BlockPos pos : saved.keySet()) {
            BlockState now = level.getBlockState(pos);
            if (!now.isAir() && now.getBlock() != target) level.setBlock(pos, Blocks.AIR.defaultBlockState(), FLAGS);
        }
    }

    private void restore() {
        saved.forEach((pos, state) -> {
            if (level.getBlockState(pos) != state) level.setBlock(pos, state, FLAGS);
        });
        saved.clear();
    }
}
