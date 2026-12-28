package com.cooper.serverresethardcore;

import org.junit.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.UUID;

public final class RotationChecks {
    @Test public void nearestFirst() {
        var offsets = GenerationPlan.nearestFirst(GenerationPlan.RADIUS);
        assert offsets.size() == 289;
        assert new HashSet<>(offsets).size() == 289;
        int last = -1;
        for (var offset : offsets) {
            assert Math.abs(offset.x()) <= 8 && Math.abs(offset.z()) <= 8;
            assert offset.distanceSquared() >= last;
            last = offset.distanceSquared();
        }
    }

    @Test public void throttlingAndEarlyDeath() {
        assert !GenerationPlan.shouldStart(899, 900, false, 10);
        assert GenerationPlan.shouldStart(900, 900, false, 10);
        assert !GenerationPlan.shouldStart(901, 900, false, 41);
        assert GenerationPlan.shouldStart(1, 900, true, 41);
        assert GenerationPlan.budget(24.9, 0) == 2;
        assert GenerationPlan.budget(25, 0) == 1;
        assert GenerationPlan.budget(40, 0) == 1;
        assert GenerationPlan.budget(40.1, 0) == 0;
        assert GenerationPlan.budget(20, 7) == 1;
        assert GenerationPlan.budget(20, 8) == 0;
    }

    @Test public void checkRetirement() throws Exception {
        Path root = Files.createTempDirectory("rotation-check");
        Path live = Files.createDirectories(root.resolve("dimensions/server_reset_hardcore"));
        Path old = Files.createDirectories(live.resolve("reset_1/region"));
        Files.writeString(old.resolve("r.0.0.mca"), "old");
        Path staged = Files.createDirectories(root.resolve(".server-reset-retired"));
        Path interrupted = Files.createDirectories(staged.resolve("reset_4_end-" + UUID.randomUUID()));
        Path other = Files.writeString(staged.resolve("untouched"), "keep");
        try (var files = new RetiredFiles(root)) {
            awaitRemoval(interrupted);
            try {
                files.stage("../reset_1");
                throw new AssertionError("Traversal accepted");
            } catch (IOException expected) {
                assert Files.exists(old);
            }
            files.stage("reset_1");
            assert Files.notExists(old);
            Path replacement = Files.createDirectory(live.resolve("reset_1"));
            long deadline = System.nanoTime() + 5_000_000_000L;
            while (true) {
                try (var stream = Files.list(staged)) {
                    if (stream.count() == 1) break;
                }
                if (System.nanoTime() > deadline) throw new AssertionError("Worker stalled");
                Thread.sleep(10);
            }
            assert Files.exists(replacement) && Files.exists(other);
            Files.delete(replacement);
        }
        Files.delete(other);
        Files.delete(staged);
        Files.delete(live);
        Files.delete(live.getParent());
        Files.delete(root);
    }

    private static void awaitRemoval(Path path) throws Exception {
        for (int n = 0; n < 500 && Files.exists(path); n++) Thread.sleep(10);
        assert Files.notExists(path);
    }
}
