package com.cooper.serverresethardcore;

import com.cooper.serverresethardcore.mixin.ServerGamePacketListenerImplAccessor;
import com.mojang.brigadier.Command;
import com.mojang.brigadier.CommandDispatcher;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.advancements.AdvancementHolder;
import net.minecraft.advancements.AdvancementProgress;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.PlayerAdvancements;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.stats.ServerStatsCounter;
import net.minecraft.stats.Stat;
import net.minecraft.stats.StatType;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.storage.LevelData;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.phys.Vec3;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.util.Locale;
import java.util.UUID;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.stream.Stream;

public final class ServerResetHardcore implements ModInitializer {
    public static final String MOD_ID = "server_reset_hardcore";
    public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);
    private static final Path CONFIG_PATH = FabricLoader.getInstance().getConfigDir().resolve(MOD_ID + ".json");
    private static final Path GAME_DIR = FabricLoader.getInstance().getGameDir().toAbsolutePath().normalize();
    private static final Path PERSISTENT_DATAPACKS = GAME_DIR.resolve("persistent-datapacks");
    private static final Path MOTD_BACKUP = GAME_DIR.resolve("server-reset-hardcore-motd-backup.txt");

    private static HardcoreConfig config;
    private static boolean resetInProgress;
    private static boolean pendingConsoleConfirmation;
    private static long confirmationPromptAtTick = Long.MAX_VALUE;
    private static long rotateAtTick = Long.MAX_VALUE;
    private static long standbyDue;
    private static SpawnPreparation startup;
    private static SpawnPreparation standby;
    private static WorldRetirement retirement;
    private static volatile Vec3 activeSpawnPos;
    private static final Set<UUID> waitingForSpawn = ConcurrentHashMap.newKeySet();
    private static Component triggeringDeathMessage;
    private static final Set<Long> USED_SEEDS = ConcurrentHashMap.newKeySet();
    private static final Set<UUID> PENDING_WIPES = ConcurrentHashMap.newKeySet();
    // No-kill fork: players held in spectator while a reset is pending, mapped to the game mode they had before being held.
    private static final Map<UUID, GameType> HELD_PLAYERS = new ConcurrentHashMap<>();

    public static void markPendingWipe(UUID uuid) {
        PENDING_WIPES.add(uuid);
    }

    public static boolean shouldWipe(UUID uuid) {
        return PENDING_WIPES.remove(uuid);
    }

    public static Vec3 getActiveSpawnPos() {
        return activeSpawnPos;
    }

    public static boolean isResetInProgress() {
        return resetInProgress;
    }

    public static void setWorldSpawn(MinecraftServer server, ServerLevel world, BlockPos pos) {
        LevelData.RespawnData respawnData = LevelData.RespawnData.of(world.dimension(), pos, 0.0F, 0.0F);
        world.setRespawnData(respawnData);
        server.setRespawnData(respawnData);
        try {
            server.getCommands().performPrefixedCommand(
                server.createCommandSourceStack().withLevel(world),
                String.format(Locale.ROOT, "setworldspawn %d %d %d", pos.getX(), pos.getY(), pos.getZ())
            );
        } catch (Exception e) {
            LOGGER.error("Failed to run /setworldspawn command", e);
        }
    }

    @Override
    public void onInitialize() {
        SpawnPreparation.registerTicket();
        preparePersistentDatapacks();
        config = HardcoreConfig.load(CONFIG_PATH, LOGGER);
        ensureUniqueSeeds(null);
        updateServerPropertiesMotd();
        ServerLifecycleEvents.SERVER_STARTED.register(server -> {
            resetInProgress = false;
            pendingConsoleConfirmation = false;
            confirmationPromptAtTick = Long.MAX_VALUE;
            rotateAtTick = Long.MAX_VALUE;
            standbyDue = server.getTickCount();
            standby = null;
            activeSpawnPos = null;
            waitingForSpawn.clear();
            retirement = new WorldRetirement(server);
            ServerLevel active = RotatingWorldManager.ensureWorldSet(server, currentWorldNumber(), config.activeSeed);
            startup = new SpawnPreparation(active, false);
        });
        ServerLifecycleEvents.SERVER_STOPPING.register(server -> {
            if (startup != null) startup.close();
            if (standby != null) standby.close();
            if (retirement != null) retirement.close();
        });
        ServerTickEvents.END_SERVER_TICK.register(ServerResetHardcore::tick);
        ServerPlayConnectionEvents.JOIN.register((handler, sender, server) -> moveJoiningPlayer(handler.player, server));
        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) -> {
            registerConfirmationCommand(dispatcher, "y", true);
            registerConfirmationCommand(dispatcher, "Y", true);
            registerConfirmationCommand(dispatcher, "n", false);
            registerConfirmationCommand(dispatcher, "N", false);
        });
        LOGGER.info("Server Reset Hardcore v2 loaded");
    }

    public static void onPlayerDeath(ServerPlayer player, Component vanillaDeathMessage) {
        if (resetInProgress) {
            return;
        }

        resetInProgress = true;
        triggeringDeathMessage = vanillaDeathMessage.copy();
        MinecraftServer server = player.level().getServer();
        server.getPlayerList().broadcastSystemMessage(
                Component.literal("\"").append(triggeringDeathMessage.copy()).append("\""), false);
        config.deathsSinceLastReset = 0;
        config.save(CONFIG_PATH, LOGGER);

        holdAllOtherPlayers(server, player);

        if (config.requireConsoleConfirmation) {
            pendingConsoleConfirmation = true;
            confirmationPromptAtTick = server.getTickCount() + 1L;
            rotateAtTick = Long.MAX_VALUE;
        } else {
            beginRotation(server);
        }
    }

    // No-kill fork: hold survivors in spectator instead of killing them, so no death screen/message/drops/stats are generated for them.
    private static void holdAllOtherPlayers(MinecraftServer server, ServerPlayer triggerPlayer) {
        for (ServerPlayer other : new ArrayList<>(server.getPlayerList().getPlayers())) {
            if (other != triggerPlayer && !other.isDeadOrDying()) {
                holdPlayer(other);
            }
        }
    }

    private static void holdPlayer(ServerPlayer player) {
        HELD_PLAYERS.putIfAbsent(player.getUUID(), player.gameMode.getGameModeForPlayer());
        player.stopRiding();
        player.setGameMode(GameType.SPECTATOR);
    }

    private static void releaseHeldPlayers(MinecraftServer server) {
        for (ServerPlayer player : new ArrayList<>(server.getPlayerList().getPlayers())) {
            GameType previous = HELD_PLAYERS.remove(player.getUUID());
            if (previous != null && !player.isDeadOrDying()) {
                player.setGameMode(previous == GameType.SPECTATOR ? GameType.SURVIVAL : previous);
            }
        }
        HELD_PLAYERS.clear();
    }

    private static void registerConfirmationCommand(CommandDispatcher<CommandSourceStack> dispatcher, String name, boolean approve) {
        dispatcher.register(Commands.literal(name).executes(context -> {
            CommandSourceStack source = context.getSource();
            if (source.getEntity() != null) {
                source.sendFailure(Component.literal("This response can only be entered in the server console."));
                return 0;
            }
            if (!pendingConsoleConfirmation) {
                source.sendFailure(Component.literal("There is no reset waiting for confirmation."));
                return 0;
            }
            if (approve) {
                beginRotation(source.getServer());
                source.sendSuccess(() -> Component.literal("World reset confirmed."), false);
            } else {
                pendingConsoleConfirmation = false;
                confirmationPromptAtTick = Long.MAX_VALUE;
                resetInProgress = false;
                rotateAtTick = Long.MAX_VALUE;
                triggeringDeathMessage = null;
                // No-kill fork: survivors were only held in spectator, so a cancelled reset can return them unharmed.
                releaseHeldPlayers(source.getServer());
                source.sendSuccess(() -> Component.literal("World reset cancelled."), false);
            }
            return Command.SINGLE_SUCCESS;
        }));
    }

    public static boolean handleEmptyConsoleConfirmation(String input, CommandSourceStack source) {
        if (!pendingConsoleConfirmation || !input.isBlank()) return false;
        beginRotation(source.getServer());
        source.sendSuccess(() -> Component.literal("World reset confirmed."), false);
        return true;
    }

    private static void beginRotation(MinecraftServer server) {
        pendingConsoleConfirmation = false;
        confirmationPromptAtTick = Long.MAX_VALUE;
        if (config.resetDelaySeconds > 0) {
            rotateAtTick = server.getTickCount() + (long) config.resetDelaySeconds * 20L;
            server.getPlayerList().broadcastSystemMessage(
                    Component.literal("Reset in " + config.resetDelaySeconds + " second(s), once spawn is ready."), false);
        } else {
            rotateAtTick = server.getTickCount();
        }
    }

    private static void tick(MinecraftServer server) {
        retirement.tick(server);
        double mspt = server.getAverageTickTimeNanos() / 1_000_000.0;
        if (startup != null) {
            startup.tick(0); // Initial login routing must work even on an overloaded server.
            if (startup.ready()) {
                activeSpawnPos = Vec3.atBottomCenterOf(startup.spawn());
                setWorldSpawn(server, startup.world, startup.spawn());
                for (ServerPlayer player : server.getPlayerList().getPlayers()) {
                    if (waitingForSpawn.contains(player.getUUID())) {
                        RotatingWorldManager.teleport(player, startup.world, activeSpawnPos);
                    }
                }
                waitingForSpawn.clear();
                startup.close();
                startup = null;
            }
            if (!resetInProgress) return;
        }
        if (standby == null && GenerationPlan.shouldStart(server.getTickCount(), standbyDue, resetInProgress, mspt)) {
            try {
                int number = currentWorldNumber() + 1;
                standby = new SpawnPreparation(RotatingWorldManager.ensureWorldSet(server, number, config.nextSeed), true);
                LOGGER.info("Preparing standby world #{}", number);
            } catch (RuntimeException e) {
                preparationFailed(server, e);
                return;
            }
        }
        if (standby != null && !standby.ready()) {
            try {
                standby.tick(mspt);
                if (standby.ready()) LOGGER.info("Standby spawn ready at {}", standby.spawn());
            } catch (RuntimeException e) {
                preparationFailed(server, e);
                return;
            }
        }
        if (pendingConsoleConfirmation && server.getTickCount() >= confirmationPromptAtTick) {
            confirmationPromptAtTick = Long.MAX_VALUE;
            LOGGER.warn("Reset the world? [Y/n]");
        }
        if (resetInProgress && !pendingConsoleConfirmation && server.getTickCount() >= rotateAtTick
                && startup == null && standby != null && standby.ready()) {
            rotateAtTick = Long.MAX_VALUE;
            activateStandbyWorld(server);
        }
    }

    private static void preparationFailed(MinecraftServer server, RuntimeException error) {
        LOGGER.error("Standby preparation failed; keeping the current world", error);
        if (standby != null) standby.close();
        standby = null;
        standbyDue = server.getTickCount() + 600L;
        if (resetInProgress) {
            resetInProgress = false;
            pendingConsoleConfirmation = false;
            rotateAtTick = Long.MAX_VALUE;
            triggeringDeathMessage = null;
            releaseHeldPlayers(server);
            server.getPlayerList().broadcastSystemMessage(Component.literal("World preparation failed; the old world was kept."), false);
        }
    }

    private static void activateStandbyWorld(MinecraftServer server) {
        int oldNumber = currentWorldNumber();
        int newNumber = oldNumber + 1;
        ServerLevel newWorld = standby.world;
        BlockPos spawnBlock = standby.spawn();
        activeSpawnPos = Vec3.atBottomCenterOf(spawnBlock);
        setWorldSpawn(server, newWorld, spawnBlock);

        try {
            // No-kill fork: nobody is killed here. The genuinely dead trigger player is respawned below;
            // held survivors are wiped and teleported while still alive.
            HELD_PLAYERS.clear();

            resetInProgress = false;

            for (ServerPlayer player : new ArrayList<>(server.getPlayerList().getPlayers())) {
                player.setRespawnPosition(null, false);
            }

            for (ServerPlayer player : new ArrayList<>(server.getPlayerList().getPlayers())) {
                ServerPlayer targetPlayer = player;
                boolean wasDead = player.isDeadOrDying();
                if (wasDead) {
                    targetPlayer = server.getPlayerList().respawn(player, false, Entity.RemovalReason.KILLED);
                }
                targetPlayer.setGameMode(GameType.SURVIVAL);
                wipePlayer(targetPlayer);
                // Respawned players land on the new world spawn; alive (held) players are always sent there explicitly.
                if (!wasDead || targetPlayer.level() != newWorld) {
                    RotatingWorldManager.teleport(targetPlayer, newWorld, activeSpawnPos);
                }
                if (targetPlayer.connection != null) {
                    targetPlayer.connection.player = targetPlayer;
                    targetPlayer.connection.resetPosition();
                    if (targetPlayer.connection instanceof ServerGamePacketListenerImplAccessor accessor) {
                        accessor.serverResetHardcore$setWaitingForRespawn(false);
                        accessor.serverResetHardcore$setClientLoadedTimeoutTimer(0);
                    }
                }
            }
            RotatingWorldManager.resetWorldTime(server);
            RotatingWorldManager.clearWeather(server);
            long newActiveSeed = config.nextSeed;
            config.resetCount++;
            config.activeSeed = newActiveSeed;
            config.nextSeed = uniqueSeed(newActiveSeed);
            config.save(CONFIG_PATH, LOGGER);
            updateServerPropertiesMotd();

            standby.close();
            standby = null;
            standbyDue = server.getTickCount() + 20L * config.standbyGenerationDelaySeconds;
            retirement.enqueue(oldNumber, server.getTickCount() + Math.max(100L, 20L * config.resetDelaySeconds));
            LOGGER.warn("Players moved to world set #{}; old set retires in {} second(s)",
                    newNumber, Math.max(5, config.resetDelaySeconds));
            server.getPlayerList().broadcastSystemMessage(Component.literal("The fresh world is ready."), false);
        } catch (Exception e) {
            resetInProgress = false;
            LOGGER.error("Could not finish activating the standby world", e);
            return;
        }
    }

    private static void wipePlayer(ServerPlayer player) {
        player.stopRiding();
        player.setGameMode(GameType.SURVIVAL);
        player.getInventory().clearContent();
        player.getEnderChestInventory().clearContent();
        player.setExperiencePoints(0);
        player.setExperienceLevels(0);
        player.totalExperience = 0;
        player.experienceProgress = 0.0F;
        player.removeAllEffects();
        player.setHealth(player.getMaxHealth());
        player.setAbsorptionAmount(0.0F);
        player.clearFire();
        player.getFoodData().setFoodLevel(20);
        player.getFoodData().setSaturation(5.0F);
        player.setRespawnPosition(null, false);
        player.getInventory().setChanged();
        player.containerMenu.broadcastChanges();
        player.resetFallDistance();
        player.seenCredits = false;
        player.wonGame = false;
        resetAdvancements(player);
        resetRecipes(player);
        resetStats(player);
    }

    private static void resetAdvancements(ServerPlayer player) {
        MinecraftServer server = player.level().getServer();
        if (server == null) return;
        PlayerAdvancements advancements = player.getAdvancements();
        for (AdvancementHolder holder : server.getAdvancements().getAllAdvancements()) {
            AdvancementProgress progress = advancements.getOrStartProgress(holder);
            if (!progress.hasProgress()) continue;
            for (String criterion : toList(progress.getCompletedCriteria())) {
                advancements.revoke(holder, criterion);
            }
        }
        advancements.flushDirty(player, true);
        advancements.save();
    }

    private static List<String> toList(Iterable<String> iterable) {
        List<String> list = new ArrayList<>();
        iterable.forEach(list::add);
        return list;
    }

    private static void resetRecipes(ServerPlayer player) {
        MinecraftServer server = player.level().getServer();
        if (server == null) return;
        player.resetRecipes(server.getRecipeManager().getRecipes());
    }

    private static void resetStats(ServerPlayer player) {
        ServerStatsCounter stats = player.getStats();
        for (StatType<?> type : BuiltInRegistries.STAT_TYPE) {
            for (Stat<?> stat : type) {
                if (stats.getValue(stat) != 0) {
                    player.resetStat(stat);
                }
            }
        }
        stats.markAllDirty();
        stats.save();
        stats.sendStats(player);
    }

    private static void moveJoiningPlayer(ServerPlayer player, MinecraftServer server) {
        if (resetInProgress) {
            // No-kill fork: players joining mid-reset wait in spectator and are moved with everyone else on activation.
            if (!player.isDeadOrDying()) {
                holdPlayer(player);
            }
            return;
        }
        ServerLevel active = server.getLevel(RotatingWorldManager.keyFor(currentWorldNumber()));
        if (active == null) return;
        boolean needsWipe = shouldWipe(player.getUUID());
        if (needsWipe) {
            wipePlayer(player);
        }
        var dim = player.level().dimension();
        if (startup != null && (needsWipe || !isDimensionInCurrentActiveSet(dim))) {
            if (!needsWipe) wipePlayer(player);
            waitingForSpawn.add(player.getUUID());
            return;
        }
        if (!isDimensionInCurrentActiveSet(dim)) {
            server.execute(() -> {
                wipePlayer(player);
                Vec3 spawn = activeSpawnPos;
                RotatingWorldManager.teleport(player, active, spawn);
            });
        }
        if (player.connection instanceof ServerGamePacketListenerImplAccessor accessor) {
            accessor.serverResetHardcore$setWaitingForRespawn(false);
            accessor.serverResetHardcore$setClientLoadedTimeoutTimer(0);
        }
    }

    public static int currentWorldNumber() { return config.resetCount + 1; }

    public static boolean isDimensionInCurrentActiveSet(ResourceKey<Level> dim) {
        if (dim == null) return false;
        int current = currentWorldNumber();
        return dim.equals(RotatingWorldManager.keyFor(current, RotatingWorldManager.WorldPart.OVERWORLD))
                || dim.equals(RotatingWorldManager.keyFor(current, RotatingWorldManager.WorldPart.NETHER))
                || dim.equals(RotatingWorldManager.keyFor(current, RotatingWorldManager.WorldPart.END));
    }

    private static void ensureUniqueSeeds(MinecraftServer server) {
        if (server != null) {
            USED_SEEDS.add(server.getWorldGenSettings().options().seed());
        }
        boolean changed = false;
        if (config.activeSeed == 0L || USED_SEEDS.contains(config.activeSeed)) {
            config.activeSeed = uniqueSeed();
            changed = true;
        } else {
            USED_SEEDS.add(config.activeSeed);
        }
        if (config.nextSeed == 0L || USED_SEEDS.contains(config.nextSeed) || config.nextSeed == config.activeSeed) {
            config.nextSeed = uniqueSeed(config.activeSeed);
            changed = true;
        } else {
            USED_SEEDS.add(config.nextSeed);
        }
        if (changed) config.save(CONFIG_PATH, LOGGER);
        registerKnownSeeds();
    }

    private static void registerKnownSeeds() {
        for (RotatingWorldManager.WorldPart part : RotatingWorldManager.WorldPart.values()) {
            RotatingWorldManager.registerSeed(RotatingWorldManager.keyFor(currentWorldNumber(), part), config.activeSeed);
            RotatingWorldManager.registerSeed(RotatingWorldManager.keyFor(currentWorldNumber() + 1, part), config.nextSeed);
        }
    }

    private static long uniqueSeed(long... excluded) {
        long seed;
        outer: do {
            seed = ThreadLocalRandom.current().nextLong();
            if (seed == 0L) continue;
            for (long value : excluded) {
                if (seed == value) continue outer;
            }
            if (USED_SEEDS.contains(seed)) continue;
            break;
        } while (true);
        USED_SEEDS.add(seed);
        return seed;
    }

    private static void preparePersistentDatapacks() {
        try {
            Files.createDirectories(PERSISTENT_DATAPACKS);
            copyPersistentDatapacks(resolveWorldPath().resolve("datapacks"));
        } catch (Exception e) {
            throw new IllegalStateException("Could not prepare persistent datapacks", e);
        }
    }

    private static Path resolveWorldPath() throws IOException {
        Properties properties = new Properties();
        Path propertiesPath = GAME_DIR.resolve("server.properties");
        if (Files.exists(propertiesPath)) {
            try (var reader = Files.newBufferedReader(propertiesPath)) { properties.load(reader); }
        }
        String levelName = properties.getProperty("level-name", "world").trim();
        if (levelName.isEmpty() || levelName.contains("..") || levelName.contains("/") || levelName.contains("\\")) {
            throw new IOException("Unsafe level-name: " + levelName);
        }
        Path worldPath = GAME_DIR.resolve(levelName).normalize();
        if (!worldPath.getParent().equals(GAME_DIR)) throw new IOException("World folder must be directly inside the server folder");
        return worldPath;
    }

    private static void copyPersistentDatapacks(Path destination) throws IOException {
        Files.createDirectories(destination);
        try (Stream<Path> paths = Files.walk(PERSISTENT_DATAPACKS)) {
            for (Path source : paths.toList()) {
                if (source.equals(PERSISTENT_DATAPACKS)) continue;
                Path target = destination.resolve(PERSISTENT_DATAPACKS.relativize(source)).normalize();
                if (!target.startsWith(destination)) throw new IOException("Datapack path escaped destination");
                if (Files.isDirectory(source)) Files.createDirectories(target);
                else {
                    Files.createDirectories(target.getParent());
                    Files.copy(source, target, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
    }

    private static void updateServerPropertiesMotd() {
        Path propertiesPath = GAME_DIR.resolve("server.properties");
        try {
            List<String> lines = Files.exists(propertiesPath) ? new ArrayList<>(Files.readAllLines(propertiesPath)) : new ArrayList<>();
            int motdLine = -1;
            String currentMotd = "A Minecraft Server";
            for (int i = 0; i < lines.size(); i++) {
                if (lines.get(i).startsWith("motd=")) {
                    motdLine = i;
                    currentMotd = lines.get(i).substring("motd=".length());
                    break;
                }
            }
            String desiredMotd;
            if (config.trackResets) {
                if (!Files.exists(MOTD_BACKUP)) Files.writeString(MOTD_BACKUP, currentMotd);
                desiredMotd = "§6§lReset #" + currentWorldNumber() + "§r\\n§7" + config.motdText;
            } else {
                if (!Files.exists(MOTD_BACKUP)) return;
                desiredMotd = Files.readString(MOTD_BACKUP);
            }
            String replacement = "motd=" + desiredMotd;
            if (motdLine >= 0) lines.set(motdLine, replacement); else lines.add(replacement);
            Files.write(propertiesPath, lines);
            if (!config.trackResets) Files.deleteIfExists(MOTD_BACKUP);
        } catch (IOException e) {
            LOGGER.error("Could not update motd in server.properties", e);
        }
    }
}
