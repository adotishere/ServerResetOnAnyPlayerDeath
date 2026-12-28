package com.cooper.serverresethardcore;

import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.UUID;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

// Only detached, uniquely named directories ever reach the deletion worker.
final class RetiredFiles implements AutoCloseable {
    private static final System.Logger LOG = System.getLogger("server_reset_hardcore");
    private static final Pattern NAME = Pattern.compile("reset_[0-9]+(_nether|_end)?");
    private final ScheduledThreadPoolExecutor worker = new ScheduledThreadPoolExecutor(1,
            Thread.ofPlatform().daemon().name("retired-world-cleanup").factory());
    private final Path root;
    private final Path retired;

    RetiredFiles(Path world) {
        root = world.toAbsolutePath().normalize();
        retired = root.resolve(".server-reset-retired");
        worker.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
        worker.execute(this::recover);
    }

    private void recover() {
        if (Files.notExists(retired, LinkOption.NOFOLLOW_LINKS)) return;
        try {
            checkDirectory(retired);
            try (var entries = Files.list(retired)) {
                entries.filter(p -> p.getFileName().toString().matches("reset_[0-9]+(_nether|_end)?-[a-f0-9-]{36}"))
                        .forEach(p -> worker.execute(() -> delete(p)));
            }
        } catch (IOException | RuntimeException e) {
            retry(this::recover, retired, e);
        }
    }

    private static void checkDirectory(Path dir) throws IOException {
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(dir))
            throw new IOException("Unsafe retirement path " + dir);
    }

    void stage(String name) throws IOException {
        if (!NAME.matcher(name).matches()) throw new IOException("Invalid dimension name " + name);
        Path dimensions = root.resolve("dimensions");
        Path namespace = dimensions.resolve("server_reset_hardcore");
        Path source = namespace.resolve(name);
        if (Files.notExists(source, LinkOption.NOFOLLOW_LINKS)) return;
        checkDirectory(dimensions);
        checkDirectory(namespace);
        checkDirectory(source);
        Files.createDirectories(retired);
        checkDirectory(retired);
        Path target = retired.resolve(name + "-" + UUID.randomUUID());
        Files.move(source, target, StandardCopyOption.ATOMIC_MOVE);
        worker.execute(() -> delete(target));
    }

    private void delete(Path target) {
        try {
            checkDirectory(retired);
            if (Files.notExists(target, LinkOption.NOFOLLOW_LINKS)) return;
            Files.walkFileTree(target, new SimpleFileVisitor<>() {
                @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                    Files.deleteIfExists(file);
                    return FileVisitResult.CONTINUE;
                }
                @Override public FileVisitResult postVisitDirectory(Path dir, IOException error) throws IOException {
                    if (error != null) throw error;
                    Files.deleteIfExists(dir);
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException | RuntimeException e) {
            retry(() -> delete(target), target, e);
        }
    }

    private void retry(Runnable task, Path path, Exception error) {
        LOG.log(System.Logger.Level.WARNING, "Cleanup failed for " + path + ", retrying in 30 seconds", error);
        if (!worker.isShutdown()) worker.schedule(task, 30, TimeUnit.SECONDS);
    }

    @Override public void close() { worker.shutdown(); }
}
