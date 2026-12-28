package com.cooper.serverresethardcore;

import com.cooper.serverresethardcore.mixin.MinecraftServerAccessor;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.dimension.LevelStem;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.storage.LevelStorageSource;
import net.minecraft.world.level.storage.ServerLevelData;

import java.util.List;
import java.util.concurrent.Executor;

// These two signatures changed during 26.x. Keep references to removed methods
// out of the shared bytecode and resolve them only during dimension creation.
final class Minecraft26 {
    private Minecraft26() {}

    static BlockPos origin(ChunkGenerator generator, RandomState state) {
        try {
            try {
                // Vanilla 26.3+ chooses a chunk through the generator.
                var method = ChunkGenerator.class.getMethod("getOrigin", RandomState.class);
                return ((ChunkPos) method.invoke(generator, state)).getMiddleBlockPosition(0);
            } catch (NoSuchMethodException older) {
                Object sampler = RandomState.class.getMethod("sampler").invoke(state);
                return (BlockPos) sampler.getClass().getMethod("findSpawnPosition").invoke(sampler);
            }
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Cannot locate the natural spawn", e);
        }
    }

    static ServerLevel create(MinecraftServer server, ResourceKey<Level> key, LevelStem stem, long seed) {
        var access = (MinecraftServerAccessor) server;
        var storage = access.serverResetHardcore$getStorageSource();
        var data = server.getWorldData().overworldData();
        var executor = access.serverResetHardcore$getExecutor();
        // All custom levels share root world data. Only the root advances time.
        try {
            try {
                // 26.4 derives debug mode and the biome seed inside ServerLevel.
                return ServerLevel.class.getConstructor(MinecraftServer.class, Executor.class,
                        LevelStorageSource.LevelStorageAccess.class, ServerLevelData.class,
                        ResourceKey.class, LevelStem.class, List.class, boolean.class)
                        .newInstance(server, executor, storage, data, key, stem, List.of(), false);
            } catch (NoSuchMethodException older) {
                return ServerLevel.class.getConstructor(MinecraftServer.class, Executor.class,
                        LevelStorageSource.LevelStorageAccess.class, ServerLevelData.class,
                        ResourceKey.class, LevelStem.class, boolean.class, long.class, List.class, boolean.class)
                        .newInstance(server, executor, storage, data, key, stem,
                                server.getWorldData().isDebugWorld(), BiomeManager.obfuscateSeed(seed), List.of(), false);
            }
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Cannot construct dimension " + key, e);
        }
    }
}
