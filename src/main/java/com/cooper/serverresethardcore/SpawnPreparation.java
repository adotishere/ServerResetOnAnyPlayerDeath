package com.cooper.serverresethardcore;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ChunkResult;
import net.minecraft.server.level.PlayerSpawnFinder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.util.Util;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.levelgen.Heightmap;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

// Driven exclusively by END_SERVER_TICK. No world access from completion callbacks.
final class SpawnPreparation implements AutoCloseable {
    private static TicketType loadTicket;
    private CompletableFuture<BlockPos> naturalSpawn;

    static void registerTicket() {
        loadTicket = Registry.register(BuiltInRegistries.TICKET_TYPE,
                Identifier.fromNamespaceAndPath(ServerResetHardcore.MOD_ID, "spawn_preparation"),
                new TicketType(TicketType.NO_TIMEOUT, TicketType.FLAG_LOADING | TicketType.FLAG_KEEP_DIMENSION_ACTIVE));
    }

    final ServerLevel world;
    private final boolean pregen;
    private final Map<ChunkPos, CompletableFuture<?>> pending = new HashMap<>();
    private final Set<ChunkPos> held = new HashSet<>();
    private Queue<GenerationPlan.Offset> queue = GenerationPlan.nearestFirst(16);
    private BlockPos origin;
    private BlockPos spawn;

    SpawnPreparation(ServerLevel world, boolean pregen) {
        this.world = world;
        this.pregen = pregen;
    }

    BlockPos spawn() { return spawn; }

    boolean ready() {
        return spawn != null && queue.isEmpty() && pending.isEmpty();
    }

    void tick(double mspt) {
        if (ready()) return;
        if (origin == null) {
            if (mspt > 40) return;
            if (naturalSpawn == null) {
                // Sample only the worldgen climate data off-thread, never the level or its chunks.
                var state = world.getChunkSource().randomState();
                var generator = world.getChunkSource().getGenerator();
                naturalSpawn = CompletableFuture.supplyAsync(() -> Minecraft26.origin(generator, state), Util.backgroundExecutor());
                return;
            }
            if (!naturalSpawn.isDone()) return;
            origin = naturalSpawn.getNow(null);
            if (origin == null) origin = world.getRespawnData().pos();
        }
        var it = pending.entrySet().iterator();
        while (it.hasNext()) {
            var entry = it.next();
            if (!entry.getValue().isDone()) continue;
            Object result = entry.getValue().getNow(null);
            if (result instanceof ChunkResult<?> chunks && !chunks.isSuccess()) {
                throw new IllegalStateException("Chunk load failed at " + entry.getKey());
            }
            it.remove();
            if (spawn == null) {
                checkCandidate(entry.getKey());
                return; // Inspect at most one FULL chunk per tick.
            }
        }

        int budget = GenerationPlan.budget(mspt, pending.size());
        if (spawn == null && !pending.isEmpty()) return;
        ChunkPos center = ChunkPos.containing(spawn == null ? origin : spawn);
        while (budget-- > 0 && !queue.isEmpty()) {
            var offset = queue.remove();
            ChunkPos pos = new ChunkPos(center.x() + offset.x(), center.z() + offset.z());
            // Radius zero requests only this FULL chunk. getChunkFuture can managedBlock on the main thread.
            held.add(pos);
            pending.put(pos, world.getChunkSource().addTicketAndLoadWithRadius(loadTicket, pos, 0));
            if (spawn == null) break;
        }
    }

    private void checkCandidate(ChunkPos pos) {
        spawn = PlayerSpawnFinder.getSpawnPosInChunk(world, pos);
        if (spawn == null && queue.isEmpty()) {
            int x = origin.getX(), z = origin.getZ();
            spawn = new BlockPos(x, world.getHeight(Heightmap.Types.WORLD_SURFACE, x, z), z);
        }
        if (spawn == null) {
            // Keep the origin loaded for the surface fallback.
            if (!pos.equals(ChunkPos.containing(origin))) release(pos);
            return;
        }
        ChunkPos center = ChunkPos.containing(spawn);
        if (!center.equals(ChunkPos.containing(origin))) release(ChunkPos.containing(origin));
        queue = GenerationPlan.nearestFirst(pregen ? GenerationPlan.RADIUS : 0);
        queue.remove(); // The center already finished during spawn search.
    }

    private void release(ChunkPos pos) {
        if (held.remove(pos)) world.getChunkSource().removeTicketWithRadius(loadTicket, pos, 0);
    }

    @Override public void close() {
        for (ChunkPos pos : Set.copyOf(held)) release(pos);
    }
}
