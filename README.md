# Server Reset On Any Player Death

A dedicated-server Fabric mod for Minecraft Java Edition **26.x**. When a player dies, the server broadcasts the death message and holds survivors in spectator mode until the fresh world is ready. Everyone moves together without restarting the server.

---

## How It Works: The Rotating Dimensions System

Instead of deleting and recreating the vanilla root world on disk (which requires stopping the server), the mod runs all gameplay inside dynamically generated, numbered dimension sets:

- **Root World (`world`)**: Remains untouched as an internal server anchor.
- **Active Gameplay Dimensions**: All gameplay takes place within the active numbered set:
  - Overworld: `server_reset_hardcore:reset_<number>`
  - The Nether: `server_reset_hardcore:reset_<number>_nether`
  - The End: `server_reset_hardcore:reset_<number>_end`
- **Dynamic Portal Linking**: Nether and End portals automatically link between the sibling dimensions of the currently active world set.
- **Seamless Reset & Cleanup**:
  1. When the death limit is reached, survivors enter spectator mode. If standby creation was delayed, it starts on the next server tick, even during console confirmation.
  2. The next world set activates after confirmation (if enabled), the countdown and spawn preparation. The server continues ticking while players wait.
  3. Players are respawned together directly in the new world set with fresh stats and cleared inventories.
  4. After the grace period, the server closes one retired dimension per tick and moves its folder into `.server-reset-retired` inside the world directory. A single worker deletes staged folders, retries failures after 30 seconds and resumes unfinished deletions on startup.
- **Player Routing**: Any player connecting or reconnecting to the server is routed directly into the active `reset_<number>` dimension.

---

## Installation

1. Use Java 25 and install [Fabric Loader](https://fabricmc.net/) and the [Fabric API](https://curseforge.com/minecraft/mc-mods/fabric-api) build matching your server's exact Minecraft release. The same mod JAR works across the tested versions.
2. Place `server-reset-on-any-player-death-<version>.jar` into your server's `mods` folder.
3. Start the server. The configuration file is generated at `config/server_reset_hardcore.json`.
4. (Optional) Place any datapacks you want preserved across resets into the `persistent-datapacks` folder in your server root.

---

## Configuration

Configuration is located at `config/server_reset_hardcore.json`:

```json
{
  "allowedDeaths": 1,
  "resetDelaySeconds": 5,
  "standbyGenerationDelaySeconds": 45,
  "trackResets": true,
  "requireConsoleConfirmation": false,
  "motdText": "A new world awaits",
  "resetCount": 0,
  "deathsSinceLastReset": 0,
  "activeSeed": 0,
  "nextSeed": 0
}
```

### Options

- `allowedDeaths`: Number of deaths allowed before triggering a reset (default: `1`).
- `resetDelaySeconds`: Countdown in seconds before moving players to the new world (default: `5`).
- `standbyGenerationDelaySeconds` sets the post-reset delay in server seconds (default 45, minimum 0). Startup and early deaths bypass the delay. Standby preparation covers the Overworld spawn and eight chunks in each direction (17 × 17), nearest first. At most eight requests run concurrently. Below 25 average MSPT, up to two start per tick. From 25 through 40, one starts per tick. Above 40, new requests pause until load recovers, including during a reset.
- `trackResets`: Shows the active world number in the server MOTD (default: `true`).
- `requireConsoleConfirmation`: If `true`, prompts the server console `[Y/n]` before resetting (default: `false`).
- `motdText`: Subtext displayed on the server MOTD when reset tracking is enabled.
- `activeSeed`: Seed used for the active Overworld, Nether, and End dimensions (`0` = auto-generate).
- `nextSeed`: Seed prepared for the upcoming standby world set (`0` = auto-generate).
- `resetCount` & `deathsSinceLastReset`: Managed automatically by the mod to persist across normal restarts.

---

## Console Confirmation

When `requireConsoleConfirmation` is enabled:
- The server pauses before world activation and displays:
  ```
  [Server thread/WARN]: Reset the world? [Y/n]
  ```
- Type `Y` (or press Enter) in the server console to confirm and activate the fresh world.
- Type `N` in the server console to cancel the reset.

---

## Launch Example

Because resets take place live in-memory without server restarts, a standard launch script is all that is needed:

```bat
@echo off
java -Xmx4G -jar fabric-server-launch.jar nogui
pause
```

## Building and testing

Run `./gradlew clean build` with JDK 25. The default compile target is 26.3. The runtime metadata accepts `26.x`. The build includes Fabric API pins for 26.1, 26.1.1, 26.1.2, 26.2, 26.3, 26.4 and 26.4.1. A matching version number alone does not guarantee compatibility with future releases.

To simulate two rapid resets and verify that the retired dimensions unload, run the following from the project root. Substitute the release you want to check. On Windows use `gradlew.bat`.

```sh
./gradlew -ProtationTest -Pminecraft_version=26.4 runServer
```

The test runs in `run/gametest-<version>` with a mock player and shuts down when finished. It leaves the normal server and its configuration alone.
