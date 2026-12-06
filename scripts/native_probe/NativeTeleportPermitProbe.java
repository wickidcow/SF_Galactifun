package test.galactifun;

import com.destroystokyo.paper.event.player.PlayerTeleportEndGatewayEvent;
import io.github.addoncommunity.galactifun.Galactifun;
import io.github.addoncommunity.galactifun.api.worlds.SimpleAlienWorld;
import io.github.addoncommunity.galactifun.api.worlds.populators.relics.FallenSatellitePopulator;
import io.github.addoncommunity.galactifun.base.BaseUniverse;
import io.github.addoncommunity.galactifun.base.BaseItems;
import io.github.addoncommunity.galactifun.base.items.StargateController;
import io.github.addoncommunity.galactifun.util.BSUtils;
import io.github.addoncommunity.galactifun.util.SFStorage;
import io.github.thebusybiscuit.slimefun4.implementation.Slimefun;
import io.github.addoncommunity.galactifun.util.TeleportAccess;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.logging.Level;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.EndGateway;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Player;
import org.bukkit.generator.LimitedRegion;
import org.bukkit.generator.WorldInfo;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.util.noise.SimplexOctaveGenerator;

/** Disposable connected-player fixture; exercises actual Paper teleport events, not a proxy Player. */
public final class NativeTeleportPermitProbe extends JavaPlugin implements Listener {
    private static final String NAME = "GfPermitProbe";
    private static final NamespacedKey OLD = new NamespacedKey("galactifun", "can_tp_alien_world");
    private static final NamespacedKey OLD_COOLDOWN = new NamespacedKey("galactifun", "stargate_cooldown");
    private final int boot = Integer.getInteger("galactifun.teleport.probe.boot", 0);
    private final List<Receipt> events = new ArrayList<>();
    private NamespacedKey sentinel;
    private Player firstSession;
    private UUID playerId;
    private CompletableFuture<Boolean> abandoned;
    private boolean reconnectRequested;
    private boolean quitObserved;
    private boolean cancelNext;
    private boolean finished;
    private boolean failed;
    private boolean relicFixtureComplete;
    private static final int RELIC_CX = 64, RELIC_CZ = -64;

    private record Receipt(Location to, boolean cancelled) {}

    @Override
    public void onEnable() {
        if (boot != 1 && boot != 2) throw new IllegalStateException("Invalid disposable probe boot");
        sentinel = new NamespacedKey(this, "historical_sentinel");
        verifyGenerationInitialized();
        Bukkit.getPluginManager().registerEvents(this, this);
        getLogger().info("NATIVE_TELEPORT_READY boot=" + boot);
    }

    /** No fixture chunk requests or player login may initialize the production generator first. */
    private void verifyGenerationInitialized() {
        try {
            var initialized = SimpleAlienWorld.class.getDeclaredField("generationInitialized");
            initialized.setAccessible(true);
            var terrain = SimpleAlienWorld.class.getDeclaredField("generator");
            terrain.setAccessible(true);
            var crater = SimpleAlienWorld.class.getDeclaredField("craterGenerator");
            crater.setAccessible(true);
            int count = 0;
            for (var planet : Galactifun.worldManager().spaceWorlds()) {
                if (planet instanceof SimpleAlienWorld simple) {
                    require(initialized.getBoolean(simple) && terrain.get(simple) != null,
                            "Registered simple world still depends on lazy terrain initialization: " + planet.world().getName());
                    count++;
                }
            }
            require(count == 4, "Expected all four built-in simple alien worlds");
            var moon = BaseUniverse.THE_MOON;
            long seed = moon.world().getSeed();
            var expectedTerrain = new SimplexOctaveGenerator(seed, 8);
            expectedTerrain.setScale(0.01);
            var expectedCrater = new SimplexOctaveGenerator(seed, 3);
            expectedCrater.setScale(0.01);
            var actualTerrain = (SimplexOctaveGenerator) terrain.get(moon);
            var actualCrater = (SimplexOctaveGenerator) crater.get(moon);
            require(actualCrater != null, "Moon crater generator is not initialized");
            for (int[] point : new int[][] {{0, 0}, {-144, -144}, {-16, -112}, {4097, -8193}}) {
                require(Double.doubleToLongBits(actualTerrain.noise(point[0], point[1], 0.5, 0.5, true))
                                == Double.doubleToLongBits(expectedTerrain.noise(point[0], point[1], 0.5, 0.5, true)),
                        "Moon terrain seed/scale changed");
                require(Double.doubleToLongBits(actualCrater.noise(point[0], point[1], 0.5, 0.1, true))
                                == Double.doubleToLongBits(expectedCrater.noise(point[0], point[1], 0.5, 0.1, true)),
                        "Moon crater seed/scale changed");
            }
            getLogger().info("NATIVE_GENERATION_INITIALIZED boot=" + boot + " simpleWorlds=4 moonSeedParity=true");
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException("Could not inspect registered terrain initialization", failure);
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private void checked(Runnable operation) {
        if (failed) return;
        try {
            require(Bukkit.isPrimaryThread(), "Expected native main thread");
            operation.run();
        } catch (Throwable failure) {
            failed = true;
            getLogger().log(Level.SEVERE, "NATIVE_TELEPORT_FAIL", failure);
        }
    }

    private void marker(String name) {
        getLogger().info("NATIVE_TELEPORT_CASE " + name);
    }

    private boolean isProbe(Player player) {
        return NAME.equals(player.getName());
    }

    private boolean crossWorld(PlayerTeleportEvent event) {
        return isProbe(event.getPlayer()) && event.getTo() != null
                && event.getFrom().getWorld() != event.getTo().getWorld();
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void cancelControl(PlayerTeleportEvent event) {
        if (cancelNext && crossWorld(event)) {
            cancelNext = false;
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void observe(PlayerTeleportEvent event) {
        if (crossWorld(event)) events.add(new Receipt(event.getTo().clone(), event.isCancelled()));
    }

    @EventHandler
    public void joined(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        if (!isProbe(player)) return;
        Bukkit.getScheduler().runTaskLater(this, () -> checked(() -> start(player)), 20L);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void quit(PlayerQuitEvent event) {
        Player player = event.getPlayer();
        if (!isProbe(player) || !reconnectRequested || quitObserved || finished) return;
        checked(() -> {
            require(player == firstSession && abandoned != null && !abandoned.isDone(),
                    "Expected original session with pending test future");
            require(!TeleportAccess.consume(player, moon()), "Quit retained travel permission");
            quitObserved = true;
            marker("quit_clears_pending");
            getLogger().info("NATIVE_TELEPORT_QUIT_OBSERVED");
        });
    }

    private Location earth() {
        return BaseUniverse.EARTH.world().getSpawnLocation().clone();
    }

    private Location moon() {
        return BaseUniverse.THE_MOON.world().getSpawnLocation().clone();
    }

    private void historical(Player player) {
        var data = player.getPersistentDataContainer();
        require(Byte.valueOf((byte) 1).equals(data.get(OLD, PersistentDataType.BYTE)),
                "Historical permission marker changed or disappeared");
        require(Byte.valueOf((byte) 1).equals(data.get(OLD_COOLDOWN, PersistentDataType.BYTE)),
                "Historical Stargate cooldown marker changed or disappeared");
        require("keep-original".equals(data.get(sentinel, PersistentDataType.STRING)),
                "Unrelated player marker changed");
    }

    /** Real Paper population with the production handoff, then persistence of exact IDs on boot two. */
    private void verifyGeneratedRelics(Player player) {
        World world = moon().getWorld();
        FallenSatellitePopulator forced = new FallenSatellitePopulator(100) {
            @Override
            public void populate(WorldInfo info, Random random, int cx, int cz, LimitedRegion region) {
                if (cx != RELIC_CX || cz != RELIC_CZ) return;
                Location source = new Location(region.getWorld(), (cx << 4) + 3, 120, (cz << 4) + 3);
                setSlimefunBlock(region, source, BaseItems.FALLEN_SATELLITE_RELIC);
                setSlimefunBlock(region, source.clone().add(1, 0, 0), BaseItems.BROKEN_SOLAR_PANEL_RELIC);
                Location changed = source.clone().add(2, 0, 0);
                setSlimefunBlock(region, changed, BaseItems.BROKEN_SOLAR_PANEL_RELIC);
                region.setType(changed, Material.DIRT);
            }
        };
        if (boot == 1) {
            require(!world.isChunkGenerated(RELIC_CX, RELIC_CZ), "Relic fixture chunk must be new");
            world.getPopulators().add(forced);
        } else {
            require(world.isChunkGenerated(RELIC_CX, RELIC_CZ), "Relic fixture chunk did not persist");
        }
        world.getChunkAtAsync(RELIC_CX, RELIC_CZ).whenComplete((chunk, failure) ->
                Bukkit.getScheduler().runTask(this, () -> checked(() -> {
                    world.getPopulators().remove(forced);
                    require(failure == null && chunk != null, "Native relic chunk generation failed");
                    chunk.addPluginChunkTicket(this);
                    awaitGeneratedRelics(player, chunk, 0);
                })));
    }

    private void awaitGeneratedRelics(Player player, Chunk chunk, int ticks) {
        Location origin = new Location(chunk.getWorld(), (RELIC_CX << 4) + 3, 120, (RELIC_CZ << 4) + 3);
        Block satellite = origin.getBlock();
        Block panel = satellite.getRelative(1, 0, 0);
        Block changed = satellite.getRelative(2, 0, 0);
        require(satellite.getType() == Material.CHISELED_QUARTZ_BLOCK
                && panel.getType() == Material.DAYLIGHT_DETECTOR && changed.getType() == Material.DIRT,
                "Generated relic fixture physical blocks differ");
        if (!SFStorage.isItem(satellite, BaseItems.FALLEN_SATELLITE_RELIC.getItemId())
                || !SFStorage.isItem(panel, BaseItems.BROKEN_SOLAR_PANEL_RELIC.getItemId())) {
            require(ticks < 120, "Generated relic identities were not registered");
            Bukkit.getScheduler().runTaskLater(this, () -> checked(() ->
                    awaitGeneratedRelics(player, chunk, ticks + 1)), 1L);
            return;
        }
        require(SFStorage.getData(changed.getLocation(), "id") == null,
                "Relic handoff registered a replaced physical block");
        chunk.removePluginChunkTicket(this);
        relicFixtureComplete = true;
        getLogger().info("NATIVE_RELIC_HANDOFF boot=" + boot + " registered=2 changedBlockUntouched=true");
        start(player);
    }

    private void start(Player player) {
        if (!relicFixtureComplete) {
            verifyGeneratedRelics(player);
            return;
        }
        require(!finished && player.isOnline() && !player.isOp()
                && !player.hasPermission("galactifun.admin"), "Connected non-admin player required");
        require(player.getWorld() == earth().getWorld() && moon().getWorld() != earth().getWorld(),
                "Registered Earth and Moon must be distinct and player must start on Earth");
        player.setGameMode(GameMode.CREATIVE);
        player.setAllowFlight(true);
        player.setFlying(true);
        if (boot == 2) {
            historical(player);
            marker("restart_historical_marker");
            travel(player, moon(), false, () -> player.teleportAsync(moon()), "restart_direct_denied",
                    () -> authorizedReturn(player, "restart_authorized", "restart_return", () -> finish(player)));
            return;
        }
        if (reconnectRequested) {
            require(quitObserved && player != firstSession && player.getUniqueId().equals(playerId),
                    "Expected real reconnect of same UUID with new session");
            historical(player);
            travel(player, moon(), true, () -> TeleportAccess.teleport(player, moon(), true, target -> {
                abandoned.complete(false);
                return player.teleportAsync(target);
            }), "reconnect_old_completion", () -> returnEarth(player, "reconnect_return",
                    () -> travel(player, moon(), false, () -> player.teleportAsync(moon()),
                            "reconnect_direct_denied", () -> finish(player))));
            return;
        }
        firstSession = player;
        playerId = player.getUniqueId();
        player.getPersistentDataContainer().set(OLD, PersistentDataType.BYTE, (byte) 1);
        player.getPersistentDataContainer().set(OLD_COOLDOWN, PersistentDataType.BYTE, (byte) 1);
        player.getPersistentDataContainer().set(sentinel, PersistentDataType.STRING, "keep-original");
        historical(player);
        travel(player, moon(), false, () -> player.teleportAsync(moon()), "historical_marker_denied",
                () -> submissionFailure(player));
    }

    private void submissionFailure(Player player) {
        var result = TeleportAccess.teleport(player, moon(), true, ignored -> {
            throw new IllegalStateException("intentional fixture submission failure");
        });
        require(result.isCompletedExceptionally(), "Synchronous failure was not represented");
        marker("submit_throw");
        travel(player, moon(), false, () -> player.teleportAsync(moon()), "after_throw_denied",
                () -> overlap(player));
    }

    private void overlap(Player player) {
        var pending = new CompletableFuture<Boolean>();
        var original = TeleportAccess.teleport(player, moon(), true, ignored -> pending);
        var calls = new AtomicInteger();
        var blocked = TeleportAccess.teleport(player, moon(), true, ignored -> {
            calls.incrementAndGet();
            return CompletableFuture.completedFuture(true);
        });
        require(blocked.isDone() && !blocked.join() && calls.get() == 0 && !original.isDone(),
                "Overlapping submission reached its supplier");
        pending.complete(false);
        require(!original.join(), "Controlled pending operation changed outcome");
        marker("overlap_rejected");
        travel(player, moon().add(0, 1, 0), false,
                () -> TeleportAccess.teleport(player, moon(), true, ignored -> player.teleportAsync(moon().add(0, 1, 0))),
                "wrong_destination_denied", () -> cancelTravel(player));
    }

    private void cancelTravel(Player player) {
        cancelNext = true;
        travel(player, moon(), false, () -> TeleportAccess.teleport(player, moon(), true, player::teleportAsync),
                "native_cancelled", () -> {
                    require(!cancelNext, "Cancellation listener never ran");
                    travel(player, moon(), false, () -> player.teleportAsync(moon()),
                            "after_cancel_denied", () -> authorizedReturn(player, "authorized", "return_earth",
                                    () -> stargateCases(player, () -> {
                                        abandoned = new CompletableFuture<>();
                                        TeleportAccess.teleport(player, moon(), true, ignored -> abandoned);
                                        reconnectRequested = true;
                                        getLogger().info("NATIVE_TELEPORT_RECONNECT_REQUEST");
                                    })));
                });
    }

    /** Real registered Stargate listener, actual native registered blocks and real connected player.
     * Gateway entry event is explicitly dispatched by the fixture, not claimed as physical walking.
     */
    private Block seedGate(World world) {
        var chunk = world.getChunkAt(0, 0);
        chunk.addPluginChunkTicket(this);
        Slimefun.getDatabaseManager().getBlockDataController().getChunkData(chunk);
        Block controller = world.getBlockAt(8, 100, 8);
        controller.setType(BaseItems.STARGATE_CONTROLLER.getType(), false);
        SFStorage.create(controller, BaseItems.STARGATE_CONTROLLER.getItemId());
        int[][] ring = {{0, 1}, {0, -1}, {1, -2}, {1, 2}, {5, -2}, {5, 2},
                {2, 3}, {3, 3}, {4, 3}, {2, -3}, {3, -3}, {4, -3},
                {6, -1}, {6, 0}, {6, 1}};
        for (int[] offset : ring) {
            Block block = controller.getRelative(0, offset[0], offset[1]);
            block.setType(BaseItems.STARGATE_RING.getType(), false);
            SFStorage.create(block, BaseItems.STARGATE_RING.getItemId());
        }
        for (int y = 1; y <= 5; y++) {
            int radius = y == 1 || y == 5 ? 1 : 2;
            for (int z = -radius; z <= radius; z++) {
                Block block = controller.getRelative(0, y, z);
                block.setType(Material.END_GATEWAY, false);
                EndGateway gateway = (EndGateway) block.getState();
                gateway.setAge(201);
                gateway.setExitLocation(controller.getLocation());
                require(gateway.update(false, false), "Native gateway state could not be saved");
            }
        }
        controller.getRelative(1, 0, 0).setType(Material.AIR, false);
        require(StargateController.isPartOfStargate(controller)
                && StargateController.getPortalBlocks(controller).isPresent(), "Registered gate is not active");
        return controller;
    }

    private void gatewayEntry(Player player, Block source) {
        EndGateway gateway = (EndGateway) source.getRelative(0, 1, 0).getState();
        var event = new PlayerTeleportEndGatewayEvent(player, player.getLocation(), source.getLocation(), gateway);
        Bukkit.getPluginManager().callEvent(event);
        require(event.isCancelled(), "Registered Stargate handler did not intercept gateway entry");
    }

    private void awaitGate(Player player, Location target, int before, boolean allowed, int ticks, Runnable next) {
        if (events.size() == before) {
            require(ticks < 100, "Registered Stargate did not submit real teleport");
            Bukkit.getScheduler().runTaskLater(this,
                    () -> checked(() -> awaitGate(player, target, before, allowed, ticks + 1, next)), 1L);
            return;
        }
        require(events.size() == before + 1, "Duplicate Stargate travel submitted");
        Receipt receipt = events.get(before);
        require(receipt.cancelled() != allowed && receipt.to().getWorld() == target.getWorld()
                && receipt.to().getX() == target.getX() && receipt.to().getY() == target.getY()
                && receipt.to().getZ() == target.getZ(), "Registered Stargate event outcome or target differs");
        require(player.getWorld() == (allowed ? target.getWorld() : earth().getWorld()),
                "Registered Stargate did not reach expected player world");
        historical(player);
        next.run();
    }

    private void stargateCases(Player player, Runnable next) {
        Block source = seedGate(earth().getWorld());
        Block destination = seedGate(moon().getWorld());
        BSUtils.setStoredLocation(source.getLocation(), "dest", destination.getLocation());
        SFStorage.setData(source, "destination", "native-permit-fixture");
        Block exit = destination.getRelative(1, 0, 0);
        Location target = exit.getLocation().add(0.5, 0, 0.5);
        int before = events.size();
        exit.setType(Material.STONE, false);
        gatewayEntry(player, source);
        Bukkit.getScheduler().runTaskLater(this, () -> checked(() -> {
            require(events.size() == before && player.getWorld() == earth().getWorld(),
                    "Blocked gate exit caused travel");
            historical(player);
            marker("stargate_blocked_exit");
            exit.setType(Material.AIR, false);
            cancelNext = true;
            gatewayEntry(player, source);
            gatewayEntry(player, source);
            Bukkit.getScheduler().runTaskLater(this, () -> checked(() ->
                    awaitGate(player, target, before, false, 0, () -> {
                require(!cancelNext, "Actual cancellation control never ran");
                marker("stargate_cancelled");
                Bukkit.getScheduler().runTaskLater(this, () -> checked(() -> {
                    require(events.size() == before + 1, "Duplicate gateway entry escaped admission");
                    marker("stargate_overlap_suppressed");
                    gatewayEntry(player, source);
                    Bukkit.getScheduler().runTaskLater(this, () -> checked(() ->
                            awaitGate(player, target, before + 1, true, 0, () -> {
                        marker("stargate_authorized");
                        returnEarth(player, "stargate_return", next);
                    })), 1L);
                }), 25L);
            })), 1L);
        }), 40L);
    }

    private void authorizedReturn(Player player, String outward, String back, Runnable next) {
        travel(player, moon(), true, () -> TeleportAccess.teleport(player, moon(), true, player::teleportAsync),
                outward, () -> returnEarth(player, back, next));
    }

    private void returnEarth(Player player, String name, Runnable next) {
        travel(player, earth(), true, () -> TeleportAccess.teleport(player, earth(), true, player::teleportAsync),
                name, next);
    }

    private void travel(Player player, Location expected, boolean allowed,
                        Supplier<CompletableFuture<Boolean>> submit, String name, Runnable next) {
        int before = events.size();
        var origin = player.getWorld();
        submit.get().whenComplete((success, failure) -> Bukkit.getScheduler().runTask(this, () -> checked(() -> {
            require(player.isOnline(), name + ": connected player disappeared");
            require(failure == null && Boolean.valueOf(allowed).equals(success), name + ": future result differs");
            require(events.size() == before + 1, name + ": expected exactly one real cross-world event");
            Receipt receipt = events.get(before);
            require(receipt.cancelled() != allowed && receipt.to().getWorld() == expected.getWorld()
                    && receipt.to().getX() == expected.getX() && receipt.to().getY() == expected.getY()
                    && receipt.to().getZ() == expected.getZ(), name + ": final event outcome/coordinates differ");
            require(player.getWorld() == (allowed ? expected.getWorld() : origin), name + ": actual player world differs");
            historical(player);
            marker(name);
            next.run();
        })));
    }

    private void finish(Player player) {
        historical(player);
        require(player.getWorld() == earth().getWorld(), "Player not returned to Earth");
        finished = true;
        getLogger().info("NATIVE_TELEPORT_PASS boot=" + boot + " nativeEvents=" + events.size()
                + " historicalTypedKeys=true connected=true");
    }
}
