package com.cooper.serverresethardcore;

import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.network.chat.Component;

import java.util.concurrent.locks.LockSupport;

public class RotationGameTest {
    @GameTest(maxTicks = 40000)
    public void consecutiveResets(GameTestHelper helper) {
        var server = helper.getLevel().getServer();
        int first = ServerResetHardcore.currentWorldNumber();
        var player = helper.makeMockServerPlayerInLevel();
        int[] next = {first};
        helper.onEachTick(() -> {
            // The accelerated GameTest clock can outrun the chunk generation workers.
            LockSupport.parkNanos(1_500_000L);
            int current = ServerResetHardcore.currentWorldNumber();
            if (current == next[0] && current < first + 2 && ServerResetHardcore.getActiveSpawnPos() != null) {
                ServerResetHardcore.onPlayerDeath(player, Component.literal("Rotation test"));
                next[0]++;
            }
            if (current != first + 2) return;
            for (var part : RotatingWorldManager.WorldPart.values()) {
                if (server.getLevel(RotatingWorldManager.keyFor(current, part)) == null) return;
                for (int retired = first; retired < current; retired++) {
                    if (server.getLevel(RotatingWorldManager.keyFor(retired, part)) != null) return;
                }
            }
            helper.succeed();
        });
    }
}
