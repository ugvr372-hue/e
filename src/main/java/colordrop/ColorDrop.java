package colordrop;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ClientboundSetActionBarTextPacket;
import net.minecraft.network.protocol.game.ClientboundSetSubtitleTextPacket;
import net.minecraft.network.protocol.game.ClientboundSetTitleTextPacket;
import net.minecraft.network.protocol.game.ClientboundSetTitlesAnimationPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.material.MapColor;

import java.util.*;
import java.util.function.LongConsumer;

public class ColorDrop implements ModInitializer {
    // ---------- settings you can change ----------
    private static final int AREA_RADIUS = 50;        // the one area that gets deleted
    private static final int AREA_HEIGHT = 60;        // how far up and down it reaches (falling this far kills you)
    private static final int REACH = 20;              // a safe block of the color always exists within this many blocks of you
    private static final int ROUND_TICKS = 30 * 20;   // a new round every 30 seconds
    private static final int DELETE_AT = 8 * 20;      // you get 8 seconds to reach the color
    private static final int REGEN_DELAY = 5 * 20;    // everything comes back 5 seconds after the deletion
    // ---------------------------------------------

    private static final String[] NAMES = {"RED", "ORANGE", "YELLOW", "GREEN", "BLUE", "PURPLE", "BROWN", "WHITE", "GRAY", "BLACK"};
    private static final int[] RGB = {0xFF3333, 0xFF8800, 0xFFEE00, 0x55FF33, 0x4477FF, 0xBB44FF, 0x9B6B3E, 0xFFFFFF, 0xAAAAAA, 0x444444};
    private static final int FLAGS = Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE | Block.UPDATE_SUPPRESS_DROPS;

    private static final class Job {
        final List<Long> chunks;
        final LongConsumer work;
        final Runnable done;
        int index;
        Job(List<Long> chunks, LongConsumer work, Runnable done) { this.chunks = chunks; this.work = work; this.done = done; }
    }

    private final Random random = new Random();
    private final Map<Long, Map<Long, BlockState>> saved = new HashMap<>();
    private final Map<MapColor, Integer> categoryCache = new HashMap<>();
    private final Deque<Job> jobs = new ArrayDeque<>();
    private MinecraftServer server;
    private ServerLevel level;
    private UUID playerId;
    private boolean active;
    private int t, color, ox, oz, cy, restoreAt;

    @Override
    public void onInitialize() {
        CommandRegistrationCallback.EVENT.register((dispatcher, access, env) -> dispatcher.register(
            Commands.literal("colordrop")
                .then(Commands.literal("start").executes(c -> {
                    ServerPlayer p = c.getSource().getPlayerOrException();
                    restoreNow();
                    playerId = p.getUUID();
                    t = ROUND_TICKS - 60; // first round in 3 seconds
                    return 1;
                }))
                .then(Commands.literal("stop").executes(c -> {
                    restoreNow();
                    playerId = null;
                    return 1;
                }))));
        ServerTickEvents.END_SERVER_TICK.register(this::tick);
        ServerLifecycleEvents.SERVER_STOPPING.register(s -> { restoreNow(); playerId = null; });
    }

    private void tick(MinecraftServer s) {
        server = s;
        if (playerId == null) return;
        ServerPlayer p = s.getPlayerList().getPlayer(playerId);
        if (p == null || !p.isAlive()) {
            restoreNow(); // you failed (or left): the world comes straight back
            t = 0;
            return;
        }
        pump();
        t++;
        if (!active) {
            if (t >= ROUND_TICKS) startRound(p);
            return;
        }
        if (t == DELETE_AT) {
            List<Long> chunks = chunksAround(AREA_RADIUS);
            int pcx = ox >> 4, pcz = oz >> 4; // your own chunk goes first
            chunks.sort(Comparator.comparingLong(k -> {
                long dx = (int) (k >> 32) - pcx, dz = (int) (long) k - pcz;
                return dx * dx + dz * dz;
            }));
            jobs.add(new Job(chunks, this::deleteChunk, () -> restoreAt = t + REGEN_DELAY));
        }
        if (restoreAt > 0 && t >= restoreAt) {
            restoreAt = -1;
            jobs.add(new Job(new ArrayList<>(saved.keySet()), this::restoreChunk, this::finishRound));
        }
        if (t % 20 == 0) {
            String msg = t < DELETE_AT ? "Get on a " + NAMES[color] + " block!  " + (DELETE_AT - t) / 20 + "s"
                                       : "Area deleted! Back soon...";
            p.connection.send(new ClientboundSetActionBarTextPacket(text(msg)));
        }
    }

    private void startRound(ServerPlayer p) {
        level = p.level();
        ox = p.getBlockX();
        oz = p.getBlockZ();
        cy = p.getBlockY();
        int picked = pickColor();
        if (picked < 0) { // nothing to stand on nearby, so try again soon instead of being unfair
            p.connection.send(new ClientboundSetActionBarTextPacket(Component.literal("No block to jump on nearby, retrying in 5s")));
            t = ROUND_TICKS - 100;
            return;
        }
        color = picked;
        t = 0;
        restoreAt = -1;
        active = true;
        p.connection.send(new ClientboundSetTitlesAnimationPacket(0, 50, 10));
        p.connection.send(new ClientboundSetSubtitleTextPacket(Component.literal("Stand on a block of this color!")));
        p.connection.send(new ClientboundSetTitleTextPacket(text("\u2588\u2588 " + NAMES[color] + " \u2588\u2588")));
    }

    /** Picks a random color that has at least one block you can actually stand on near you. */
    private int pickColor() {
        boolean[] ok = new boolean[NAMES.length];
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        for (int dx = -REACH; dx <= REACH; dx++)
            for (int dz = -REACH; dz <= REACH; dz++)
                for (int y = cy - 3; y <= cy; y++) { // up to 1 block to jump up, a few blocks of safe drop
                    pos.set(ox + dx, y, oz + dz);
                    BlockState state = level.getBlockState(pos);
                    if (state.isAir() || !state.getFluidState().isEmpty()) continue;
                    if (!state.isFaceSturdy(level, pos, Direction.UP)) continue;
                    if (!level.getBlockState(pos.above()).isAir() || !level.getBlockState(pos.above(2)).isAir()) continue;
                    ok[categoryOf(state.getMapColor(level, pos))] = true;
                }
        List<Integer> choices = new ArrayList<>();
        for (int i = 0; i < ok.length; i++) if (ok[i]) choices.add(i);
        return choices.isEmpty() ? -1 : choices.get(random.nextInt(choices.size()));
    }

    private void finishRound() {
        ServerPlayer p = server.getPlayerList().getPlayer(playerId);
        if (p != null && p.isAlive()) {
            int x = p.getBlockX(), z = p.getBlockZ();
            int y = level.getHeight(Heightmap.Types.MOTION_BLOCKING, x, z);
            p.setDeltaMovement(0, 0, 0);
            p.teleportTo(x + 0.5, y + 1, z + 0.5);
            p.resetFallDistance();
        }
        active = false;
    }

    private Component text(String s) {
        return Component.literal(s).withStyle(style -> style.withColor(RGB[color]).withBold(true));
    }

    // ---- work is split into chunks and spread over ticks so the game doesn't freeze ----
    private void pump() {
        long deadline = System.nanoTime() + 30_000_000L;
        while (!jobs.isEmpty() && System.nanoTime() < deadline) {
            Job j = jobs.peek();
            if (j.index < j.chunks.size()) {
                j.work.accept(j.chunks.get(j.index++));
            } else {
                jobs.poll();
                if (j.done != null) j.done.run();
            }
        }
    }

    private List<Long> chunksAround(int radius) {
        List<Long> list = new ArrayList<>();
        for (int cx = (ox - radius) >> 4; cx <= (ox + radius) >> 4; cx++)
            for (int cz = (oz - radius) >> 4; cz <= (oz + radius) >> 4; cz++)
                list.add(((long) cx << 32) | (cz & 0xFFFFFFFFL));
        return list;
    }

    private void deleteChunk(long key) {
        int cx = (int) (key >> 32), cz = (int) key;
        LevelChunk chunk = level.getChunkSource().getChunkNow(cx, cz);
        if (chunk == null) return;
        int y0 = Math.max(level.getMinY(), cy - AREA_HEIGHT), y1 = Math.min(level.getMaxY(), cy + AREA_HEIGHT);
        Map<Long, BlockState> store = saved.computeIfAbsent(key, k -> new HashMap<>());
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        for (int lx = 0; lx < 16; lx++)
            for (int lz = 0; lz < 16; lz++) {
                int x = (cx << 4) + lx, z = (cz << 4) + lz;
                if (Math.abs(x - ox) > AREA_RADIUS || Math.abs(z - oz) > AREA_RADIUS) continue;
                for (int y = y0; y <= y1; y++) {
                    pos.set(x, y, z);
                    BlockState state = chunk.getBlockState(pos);
                    if (state.isAir() || state.hasBlockEntity()) continue; // chests etc. are never touched
                    if (categoryOf(state.getMapColor(level, pos)) == color) continue; // the color stays
                    store.put(pos.asLong(), state);
                    level.setBlock(pos, Blocks.AIR.defaultBlockState(), FLAGS);
                }
            }
    }

    private void restoreChunk(long key) {
        Map<Long, BlockState> blocks = saved.remove(key);
        if (blocks == null) return;
        blocks.forEach((packed, state) -> {
            BlockPos pos = BlockPos.of(packed);
            if (level.getBlockState(pos) != state) level.setBlock(pos, state, FLAGS);
        });
    }

    private void restoreNow() {
        jobs.clear();
        for (Long key : new ArrayList<>(saved.keySet())) restoreChunk(key);
        saved.clear();
        active = false;
        restoreAt = -1;
    }

    // ---- which color a block counts as, based on its map color ----
    private int categoryOf(MapColor mc) {
        return categoryCache.computeIfAbsent(mc, m -> category(m.col));
    }

    private static int category(int rgb) {
        float r = ((rgb >> 16) & 255) / 255f, g = ((rgb >> 8) & 255) / 255f, b = (rgb & 255) / 255f;
        float max = Math.max(r, Math.max(g, b)), min = Math.min(r, Math.min(g, b)), d = max - min;
        if (max < 0.22f) return 9;                       // black
        if (d / max < 0.15f) return max > 0.82f ? 7 : 8; // white / gray
        float h;
        if (max == r) h = 60 * (((g - b) / d) % 6);
        else if (max == g) h = 60 * ((b - r) / d + 2);
        else h = 60 * ((r - g) / d + 4);
        if (h < 0) h += 360;
        if (h >= 10 && h < 50 && max < 0.7f) return 6;   // brown
        if (h < 15 || h >= 340) return 0;                // red
        if (h < 40) return 1;                            // orange
        if (h < 70) return 2;                            // yellow
        if (h < 170) return 3;                           // green
        if (h < 260) return 4;                           // blue
        return 5;                                        // purple
    }
}
