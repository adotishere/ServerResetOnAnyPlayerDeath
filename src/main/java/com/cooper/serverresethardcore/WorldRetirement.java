package com.cooper.serverresethardcore;

import com.cooper.serverresethardcore.mixin.MinecraftServerAccessor;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.storage.LevelResource;

import java.io.IOException;
import java.util.Comparator;
import java.util.PriorityQueue;

final class WorldRetirement implements AutoCloseable {
    private record Job(long due, int number, RotatingWorldManager.WorldPart part, boolean closed) {}
    private final PriorityQueue<Job> jobs = new PriorityQueue<>(Comparator.comparingLong(Job::due));
    private final RetiredFiles files;

    WorldRetirement(MinecraftServer server) {
        files = new RetiredFiles(server.getWorldPath(LevelResource.ROOT));
    }

    void enqueue(int number, long due) {
        for (var part : RotatingWorldManager.WorldPart.values()) jobs.add(new Job(due++, number, part, false));
    }

    // Bound the synchronous cost to one dimension per tick, even after consecutive resets.
    void tick(MinecraftServer server) {
        long now = server.getTickCount();
        if (jobs.isEmpty() || jobs.peek().due() > now) return;
        Job job = jobs.remove();
        if (job.number() >= ServerResetHardcore.currentWorldNumber()) return;
        var key = RotatingWorldManager.keyFor(job.number(), job.part());
        var levels = ((MinecraftServerAccessor) server).serverResetHardcore$getLevels();
        if (!job.closed()) {
            ServerLevel old = levels.get(key);
            if (old == null) return;
            if (!old.players().isEmpty()) {
                jobs.add(new Job(now + 100, job.number(), job.part(), false));
                return;
            }
            levels.remove(key);
            try {
                // ServerLevel.close closes entity storage and ServerChunkCache.close calls save(true).
                old.close();
                RotatingWorldManager.unregisterSeed(key);
            } catch (IOException | RuntimeException e) {
                ServerResetHardcore.LOGGER.error("Close failed for {}, preserving its files", key, e);
                return;
            }
        }
        if (levels.containsKey(key)) return;
        try {
            files.stage(key.identifier().getPath());
        } catch (IOException e) {
            ServerResetHardcore.LOGGER.warn("Could not stage {}, retrying in 30 seconds", key, e);
            jobs.add(new Job(now + 600, job.number(), job.part(), true));
        }
    }

    @Override public void close() { files.close(); }
}
