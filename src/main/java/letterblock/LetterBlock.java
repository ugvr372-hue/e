package letterblock;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.ChatFormatting;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ClientboundSetSubtitleTextPacket;
import net.minecraft.network.protocol.game.ClientboundSetTitleTextPacket;
import net.minecraft.network.protocol.game.ClientboundSetTitlesAnimationPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.state.BlockState;

import java.util.Random;

public class LetterBlock implements ModInitializer {
    // Settings (20 ticks = 1 second)
    private static final int INTERVAL = 20 * 60;
    private static final int TIME_LIMIT = 20 * 10;
    private static final float DAMAGE = 10.0f; // 5 hearts
    // Only letters with reasonably findable blocks
    private static final String LETTERS = "ABCDGLMNOPRSTW";

    private final Random random = new Random();
    private int ticks = 0;
    private char letter = 0; // 0 = no round running

    @Override
    public void onInitialize() {
        ServerLifecycleEvents.SERVER_STARTING.register(server -> {
            ticks = 0;
            letter = 0;
        });
        ServerTickEvents.END_SERVER_TICK.register(this::tick);
    }

    private void tick(MinecraftServer server) {
        if (server.getPlayerList().getPlayers().isEmpty()) return;
        ticks++;

        // A new letter every 60 seconds
        if (ticks >= INTERVAL) {
            ticks = 0;
            letter = LETTERS.charAt(random.nextInt(LETTERS.length()));
            for (ServerPlayer p : server.getPlayerList().getPlayers()) {
                title(p, Component.literal(String.valueOf(letter)).withStyle(ChatFormatting.YELLOW, ChatFormatting.BOLD),
                        Component.literal("Stand on a block starting with " + letter + "!"));
            }
        }

        if (letter == 0) return;

        // Countdown above the hotbar
        if (ticks < TIME_LIMIT) {
            if (ticks % 20 == 0) {
                int left = (TIME_LIMIT - ticks) / 20;
                for (ServerPlayer p : server.getPlayerList().getPlayers()) {
                    p.displayClientMessage(Component.literal("Letter " + letter + " - " + left + "s")
                            .withStyle(left <= 3 ? ChatFormatting.RED : ChatFormatting.WHITE), true);
                }
            }
            return;
        }

        // Time's up
        for (ServerPlayer p : server.getPlayerList().getPlayers()) {
            if (p.isSpectator() || !p.isAlive()) continue;
            BlockState state = p.serverLevel().getBlockState(p.getOnPos());
            String name = BuiltInRegistries.BLOCK.getKey(state.getBlock()).getPath();
            boolean passed = !state.isAir() && Character.toUpperCase(name.charAt(0)) == letter;
            String standing = state.isAir() ? "nothing" : state.getBlock().getName().getString();

            title(p, Component.literal(passed ? "SAFE!" : "FAILED!")
                            .withStyle(passed ? ChatFormatting.GREEN : ChatFormatting.RED),
                    Component.literal("You were on: " + standing));
            if (!passed) p.hurt(p.damageSources().generic(), DAMAGE);
        }
        letter = 0;
    }

    private void title(ServerPlayer p, Component main, Component sub) {
        p.connection.send(new ClientboundSetTitlesAnimationPacket(5, 40, 10));
        p.connection.send(new ClientboundSetSubtitleTextPacket(sub));
        p.connection.send(new ClientboundSetTitleTextPacket(main));
    }
}
