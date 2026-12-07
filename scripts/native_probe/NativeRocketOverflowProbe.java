package test.galactifun;

import com.google.gson.GsonBuilder;
import io.github.thebusybiscuit.slimefun4.api.items.SlimefunItem;
import io.github.thebusybiscuit.slimefun4.implementation.Slimefun;
import io.papermc.paper.datacomponent.DataComponentTypes;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.Chest;
import org.bukkit.block.Skull;
import org.bukkit.entity.Item;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.HandlerList;
import org.bukkit.event.entity.ItemSpawnEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.BlockStateMeta;
import net.kyori.adventure.text.Component;
import org.bukkit.inventory.Inventory;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;

/** Actual native finishLaunch and ItemSpawnEvent observations; actor is synthetic, never a connected-player claim. */
public final class NativeRocketOverflowProbe extends JavaPlugin implements Listener {
    private String activeCase;
    private int cancelAt;
    private int spawnCount;
    private final List<Map<String, Object>> events = new ArrayList<>();
    private final List<Item> seenEntities = new ArrayList<>();
    private final List<ItemSpawnEvent> spawnEvents = new ArrayList<>();
    private final List<Map<String, Object>> destinationSpawnEvents = new ArrayList<>();
    private Block activeRocket;
    private Block activePad;
    private Block activeDestination;
    private me.mrCookieSlime.Slimefun.api.inventory.BlockMenu activeMenu;
    private Inventory recovery;
    private Item foreignControl;
    private ItemStack replacement;
    private Listener lateListener;
    private Map<String, String> foreignSourceData;
    private String foreignSourcePdc;
    private int writerCalls;
    private int sourceWrites;
    private Block committedJournalDestination;

    @Override public void onEnable() {
        Bukkit.getPluginManager().registerEvents(this, this);
        Bukkit.getScheduler().runTaskLater(this,
                Boolean.getBoolean("galactifun.overflow.restart") ? this::runRecoveryRestart : this::runCases, 60L);
    }

    private NamespacedKey key(String name) { return new NamespacedKey(this, name); }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = false)
    public void onItemSpawn(ItemSpawnEvent event) {
        if (activeCase == null) return;
        String marker = event.getEntity().getItemStack().getItemMeta().getPersistentDataContainer()
                .get(key("case"), PersistentDataType.STRING);
        if (!activeCase.equals(marker)) {
            if ((activeCase.equals("destination_block_replaced") || activeCase.equals("destination_chest_replaced"))
                    && event.getLocation().distanceSquared(activeDestination.getLocation().add(0.5, 1, 0.5)) < 16)
                destinationSpawnEvents.add(entity(event.getEntity()));
            return;
        }
        Integer cargoSlot = event.getEntity().getItemStack().getItemMeta().getPersistentDataContainer().get(key("slot"), PersistentDataType.INTEGER);
        if (cargoSlot != null && cargoSlot < 25) {
            destinationSpawnEvents.add(entity(event.getEntity()));
            return;
        }
        spawnCount++;
        Map<String, Object> beforeFault = stack(event.getEntity().getItemStack());
        if (spawnCount == cancelAt) event.setCancelled(true);
        if (spawnCount == 2) {
            switch (activeCase) {
                case "transformed" -> event.getEntity().setItemStack(replacement.clone());
                case "disappeared_admitted" -> {
                    Item first = seenEntities.get(0);
                    if (!first.isValid() || !recovery.addItem(first.getItemStack().clone()).isEmpty())
                        throw new AssertionError("Native delivered-item control failed");
                    first.remove();
                    event.setCancelled(true);
                }
                case "source_replaced" -> {
                    activeRocket.setType(Material.AIR, false);
                    activeRocket.setType(Material.PLAYER_HEAD, false);
                    var data = Slimefun.getDatabaseManager().getBlockDataController().getBlockData(activeRocket.getLocation());
                    data.setData("fuel", "9");
                    data.setData("unknown-owner-note", "foreign source");
                    data.setData("isLaunching", "foreign-lock");
                    data.setData("launchState", "FOREIGN_RESERVED");
                    Skull foreign = (Skull) activeRocket.getState();
                    foreign.getPersistentDataContainer().set(key("foreign_source"), PersistentDataType.LONG, 9007199254741999L);
                    if (!foreign.update()) throw new AssertionError("Foreign skull state not installed");
                    foreignSourceData = Map.copyOf(data.getAllData());
                    try { foreignSourcePdc = Base64.getEncoder().encodeToString(((Skull) activeRocket.getState()).getPersistentDataContainer().serializeToBytes()); }
                    catch (java.io.IOException failure) { throw new IllegalStateException(failure); }
                }
                case "destination_slot_replaced" -> ((Chest) activeDestination.getState()).getBlockInventory().setItem(8, replacement.clone());
                case "destination_block_replaced" -> activeDestination.setType(Material.OBSIDIAN, false);
                case "destination_chest_replaced" -> {
                    activeDestination.setType(Material.AIR, false);
                    activeDestination.setType(Material.CHEST, false);
                    ((Chest) activeDestination.getState()).getBlockInventory().setItem(0, replacement.clone());
                }
                case "pad_replaced" -> activePad.setType(Material.OBSIDIAN, false);
                case "cargo_replaced" -> activeMenu.replaceExistingItem(35, replacement.clone());
                default -> { }
            }
        }
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("index", spawnCount);
        row.put("cancelled", event.isCancelled());
        row.put("entity", entity(event.getEntity()));
        row.put("beforeFault", beforeFault);
        events.add(row);
        seenEntities.add(event.getEntity());
        spawnEvents.add(event);
    }

    private void runCases() {
        try {
            if (!Bukkit.isPrimaryThread()) throw new AssertionError("Native owner thread required");
            Slimefun.getTickerTask().halt();
            Plugin addon = Bukkit.getPluginManager().getPlugin("Galactifun");
            if (addon == null || !addon.isEnabled()) throw new AssertionError("Galactifun unavailable");
            Map<String, Object> environment = new LinkedHashMap<>();
            environment.put("paper", Bukkit.getVersion());
            environment.put("java", System.getProperty("java.version"));
            environment.put("addon", binary(addon));
            environment.put("core", binary(Slimefun.instance()));
            environment.put("ownerThread", Bukkit.isPrimaryThread());
            environment.put("scope", "Actual registered Rocket.finishLaunch; native blocks, menus, stacks, entities and cancellable spawn events. Synthetic Player actor only; no connected/chat/countdown/teleport claim.");
            write("environment.json", environment);
            World world = Bukkit.getWorlds().get(0);
            List<String> cases = System.getProperty("galactifun.overflow.mode", "fixed").equals("baseline")
                    ? List.of("success", "cancel_first", "cancel_later")
                    : List.of("success", "cancel_first", "cancel_later", "late_cancel", "late_uncancel",
                            "writer_before", "writer_after", "returned_foreign", "transformed", "disappeared_admitted",
                            "source_replaced", "destination_slot_replaced", "destination_block_replaced",
                            "destination_chest_replaced", "pad_replaced", "cargo_replaced", "source_before",
                            "source_after", "source_data_after", "fresh_wrapper");
            List<String> scheduled = new ArrayList<>(cases);
            if (!System.getProperty("galactifun.overflow.mode", "fixed").equals("baseline")) {
                scheduled.addAll(List.of("journal_success", "journal_shared_destination", "journal_cancel", "journal_outcome_conflict",
                        "direct_success", "direct_cargo_conflict", "direct_source_conflict"));
                if (Boolean.getBoolean("galactifun.overflow.midTransfer")) scheduled.add("journal_mid_transfer");
            }
            runNextCase(addon, world, List.copyOf(scheduled), cases.size(), 0);
        } catch (Throwable failure) {
            getLogger().log(java.util.logging.Level.SEVERE, "NATIVE_OVERFLOW_FIXTURE_INCOMPLETE", failure);
        }
    }

    // Keep each fixture transaction on the owner thread, but allow real server ticks
    // between independent cases. Do not suppress watchdogs or relax complete-log checks.
    private void runNextCase(Plugin addon, World world, List<String> cases, int productionCount, int index) {
        try {
            if (!Bukkit.isPrimaryThread()) throw new AssertionError("Native owner thread required");
            if (index == cases.size()) {
                // All observations are durable on disk. Release only the probe's own
                // tickets; give the normal chunk/tick queue time to drain before the
                // harness observes completion and sends stop. Do not change watchdogs.
                Runnable complete = () -> Bukkit.getScheduler().runTaskLater(this, () ->
                        getLogger().info("NATIVE_OVERFLOW_OBSERVATIONS_COMPLETE cases=" + productionCount + " actualFinishLaunch=true"), 40L);
                if (Boolean.getBoolean("galactifun.overflow.midTransfer")) {
                    persistMidTransferFixtureBaseline(world, cases, complete);
                } else {
                    world.removePluginChunkTickets(this);
                    complete.run();
                }
                return;
            }
            int sourceX = (2048 + 64 * index) >> 4;
            int chunkZ = 256 >> 4;
            // Generate/load remote test chunks asynchronously, then acquire tickets
            // and execute every physical assertion on the server owner thread.
            loadFixtureChunk(world, sourceX, chunkZ, () ->
                    loadFixtureChunk(world, sourceX + 1, chunkZ, () -> {
                        try {
                            String name = cases.get(index);
                            runCase(addon, world, name,
                                    name.equals("cancel_later") || name.equals("journal_cancel") ? 2
                                            : name.equals("cancel_first") || name.equals("late_uncancel") ? 1 : 0, index);
                            Bukkit.getScheduler().runTaskLater(this,
                                    () -> runNextCase(addon, world, cases, productionCount, index + 1), 5L);
                        } catch (Throwable failure) {
                            getLogger().log(java.util.logging.Level.SEVERE, "NATIVE_OVERFLOW_FIXTURE_INCOMPLETE", failure);
                        }
                    }));
        } catch (Throwable failure) {
            getLogger().log(java.util.logging.Level.SEVERE, "NATIVE_OVERFLOW_FIXTURE_INCOMPLETE", failure);
        }
    }

    // Fixture preparation only: acknowledge a real core inventory save before
    // the harness independently reads committed SQLite and permits the crash.
    // Never wait on a future on the owner thread or save after transfer starts.
    private void persistMidTransferFixtureBaseline(World world, List<String> cases, Runnable complete) {
        if (!Bukkit.isPrimaryThread()) throw new AssertionError("Baseline save requires owner thread");
        var controller = Slimefun.getDatabaseManager().getBlockDataController();
        var saves = new ArrayList<java.util.concurrent.CompletableFuture<Void>>();
        for (String name : List.of("journal_success", "journal_cancel", "journal_outcome_conflict", "journal_mid_transfer")) {
            int index = cases.indexOf(name);
            if (index < 0) throw new AssertionError("Missing baseline fixture: " + name);
            var location = new Location(world, 2048 + 64 * index, 80, 256);
            if (!world.isChunkLoaded(location.getBlockX() >> 4, location.getBlockZ() >> 4))
                throw new AssertionError("Baseline fixture chunk not loaded: " + name);
            var data = controller.getBlockData(location);
            if (data == null || !"LAUNCH_PAD_CORE".equals(data.getSfId()) || data.getBlockMenu() == null)
                throw new AssertionError("Baseline fixture pad not attached: " + name);
            saves.add(controller.saveBlockInventoryAsync(data));
        }
        java.util.concurrent.CompletableFuture.allOf(saves.toArray(new java.util.concurrent.CompletableFuture<?>[0]))
                .whenComplete((ignored, failure) -> Bukkit.getScheduler().runTask(this, () -> {
                    if (failure != null) {
                        getLogger().log(java.util.logging.Level.SEVERE, "NATIVE_OVERFLOW_FIXTURE_INCOMPLETE", failure);
                        return;
                    }
                    getLogger().info("NATIVE_MID_TRANSFER_STORAGE_BASELINE_ACKNOWLEDGED pads=4");
                    complete.run();
                }));
    }

    private void loadFixtureChunk(World world, int x, int z, Runnable continuation) {
        loadFixtureChunk(world, x, z, true, continuation);
    }

    private void loadFixtureChunk(World world, int x, int z, boolean generate, Runnable continuation) {
        if (!Bukkit.isPrimaryThread()) throw new AssertionError("Native owner thread required");
        world.getChunkAtAsync(x, z, generate).whenComplete((chunk, failure) -> {
            Runnable owner = () -> {
                try {
                    if (!Bukkit.isPrimaryThread()) throw new AssertionError("Native owner thread required");
                    if (failure != null) throw new IllegalStateException("Fixture chunk load failed", failure);
                    if (chunk == null || !world.isChunkLoaded(x, z))
                        throw new AssertionError("Fixture chunk absent after asynchronous load");
                    chunk.addPluginChunkTicket(this);
                    continuation.run();
                } catch (Throwable problem) {
                    getLogger().log(java.util.logging.Level.SEVERE, "NATIVE_OVERFLOW_FIXTURE_INCOMPLETE", problem);
                }
            };
            if (Bukkit.isPrimaryThread()) owner.run();
            else Bukkit.getScheduler().runTask(this, owner);
        });
    }

    private void runCase(Plugin addon, World world, String name, int cancelled, int index) throws Exception {
        var controller = Slimefun.getDatabaseManager().getBlockDataController();
        SlimefunItem padItem = SlimefunItem.getById("LAUNCH_PAD_CORE");
        SlimefunItem rocketItem = SlimefunItem.getById("ROCKET_TIER_THREE");
        if (padItem == null || rocketItem == null) throw new AssertionError("Registered fixture items absent");
        Location origin = new Location(world, 2048 + 64 * index, 80, 256);
        if (!world.isChunkLoaded(origin.getBlockX() >> 4, origin.getBlockZ() >> 4)
                || !world.isChunkLoaded((origin.getBlockX() + 16) >> 4, origin.getBlockZ() >> 4))
            throw new AssertionError("Fixture source or destination chunk lost before owner-thread case");
        controller.getChunkData(origin.getChunk());
        Block pad = origin.getBlock();
        pad.setType(padItem.getItem().getType(), false);
        var menu = controller.createBlock(origin, padItem.getId()).getBlockMenu();
        if (menu == null) throw new AssertionError("Native pad menu absent");
        List<ItemStack> cargo = new ArrayList<>();
        for (int slot = 0; slot < 36; slot++) {
            final int id = slot;
            ItemStack stack = new ItemStack(Material.DIAMOND, 2 + slot);
            stack.editMeta(meta -> {
                meta.getPersistentDataContainer().set(key("case"), PersistentDataType.STRING, name);
                meta.getPersistentDataContainer().set(key("slot"), PersistentDataType.INTEGER, id);
                meta.getPersistentDataContainer().set(key("ledger"), PersistentDataType.LONG, 9007199254741111L + id);
                meta.getPersistentDataContainer().set(key("bytes"), PersistentDataType.BYTE_ARRAY,
                        new byte[] {(byte) 255, 0, (byte) id, (byte) 128});
            });
            cargo.add(stack.clone());
            menu.replaceExistingItem(slot, stack);
        }
        ItemStack physicalFuel = new ItemStack(Material.LAVA_BUCKET);
        menu.replaceExistingItem(49, physicalFuel.clone());
        Block rocket = pad.getRelative(BlockFace.UP);
        rocket.setType(rocketItem.getItem().getType(), false);
        var rocketData = controller.createBlock(rocket.getLocation(), rocketItem.getId());
        rocketData.setData("fuel", "8");
        rocketData.setData("fuelType", "ATMOSPHERIC_GAS_HYDROGEN");
        rocketData.setData("isLaunching", "true");
        rocketData.setData("launchState", "LAUNCHING");
        rocketData.setData("unknown-owner-note", "preserve " + name);
        Skull skull = (Skull) rocket.getState();
        var profile = rocketItem.getItem().getData(DataComponentTypes.PROFILE);
        if (profile == null) throw new AssertionError("Registered rocket profile absent");
        skull.setProfile(profile);
        skull.getPersistentDataContainer().set(key("source"), PersistentDataType.STRING, "source " + name);
        if (!skull.update()) throw new AssertionError("Native skull PDC seed failed");
        Block destination = pad.getRelative(BlockFace.EAST, 16);
        destination.setType(Material.CHEST, false);
        var inventory = ((Chest) destination.getState()).getBlockInventory();
        inventory.clear();
        if (!System.getProperty("galactifun.overflow.mode", "fixed").equals("baseline")) {
            Chest named = (Chest) destination.getState();
            named.customName(Component.text("Recovery " + name).color(net.kyori.adventure.text.format.NamedTextColor.AQUA));
            ItemStack key = new ItemStack(Material.TRIPWIRE_HOOK);
            key.editMeta(meta -> meta.getPersistentDataContainer().set(key("lock"), PersistentDataType.INTEGER, 721));
            named.setLockItem(key);
            named.getPersistentDataContainer().set(key("landing"), PersistentDataType.STRING, name);
            if (!named.update()) throw new AssertionError("Native chest metadata seed failed");
            // Non-cargo decorative slots are evidence too, not part of the delivered payload.
            ItemStack marker = new ItemStack(Material.PAPER);
            marker.editMeta(meta -> meta.getPersistentDataContainer().set(key("pad-marker"), PersistentDataType.LONG, 9007199254741111L));
            if (name.startsWith("journal_")) {
                // Slot 36 is a generated background, not durable storage. Persist the
                // unrelated sentinel in the real pad metadata for restart qualification.
                controller.getBlockData(pad.getLocation()).setData("native-recovery-probe", name + ":9007199254741111");
            } else {
                menu.replaceExistingItem(36, marker);
            }
        }
        ItemStack foreignStack = new ItemStack(Material.GOLD_INGOT, 4);
        foreignStack.editMeta(meta -> meta.getPersistentDataContainer().set(key("foreign"), PersistentDataType.STRING, name));
        Item foreignEntity = world.dropItem(destination.getLocation().add(0.5, 2, 0.5), foreignStack.clone());
        if (!foreignEntity.isValid()) throw new AssertionError("Foreign entity control not admitted");
        Block recoveryBlock = destination.getRelative(BlockFace.SOUTH, 3);
        recoveryBlock.setType(Material.CHEST, false);
        recovery = ((Chest) recoveryBlock.getState()).getBlockInventory();
        recovery.clear();
        replacement = new ItemStack(Material.EMERALD, 3);
        replacement.editMeta(meta -> meta.getPersistentDataContainer().set(key("replacement"), PersistentDataType.STRING, name));
        activeRocket = rocket;
        activePad = pad;
        activeDestination = destination;
        activeMenu = menu;
        foreignControl = foreignEntity;
        foreignSourceData = null;
        foreignSourcePdc = null;
        writerCalls = 0;
        sourceWrites = 0;

        ClassLoader loader = addon.getClass().getClassLoader();
        if (name.startsWith("direct_")) {
            verifyInventoryOnlyTransfer(loader, name, rocket, menu, inventory, cargo, physicalFuel);
            return;
        }
        Class<?> rocketClass = loader.loadClass("io.github.addoncommunity.galactifun.api.items.Rocket");
        Class<?> reservationClass = loader.loadClass("io.github.addoncommunity.galactifun.core.managers.RocketLaunchRegistry$Reservation");
        Class<?> registryClass = reservationClass.getEnclosingClass();
        Class<?> fuelClass = loader.loadClass("io.github.addoncommunity.galactifun.api.items.Rocket$LaunchFuel");
        Class<?> planetaryClass = loader.loadClass("io.github.addoncommunity.galactifun.api.worlds.PlanetaryWorld");
        UUID actorId = UUID.nameUUIDFromBytes(("galactifun-overflow-" + name).getBytes(StandardCharsets.UTF_8));
        Player actor = actor(actorId, world, origin);
        var keyMethod = rocketClass.getDeclaredMethod("rocketKey", Block.class);
        keyMethod.setAccessible(true);
        String reservationKey = (String) keyMethod.invoke(null, rocket);
        Object reserved = ((java.util.Optional<?>) registryClass.getMethod("reserveAttempt", String.class, UUID.class)
                .invoke(null, reservationKey, actorId)).orElseThrow();
        Object attempt = ((java.util.Optional<?>) registryClass.getMethod("advanceAttempt", String.class, reservationClass)
                .invoke(null, reservationKey, reserved)).orElseThrow();
        var constructor = fuelClass.getDeclaredConstructor(String.class, int.class, int.class);
        constructor.setAccessible(true);
        Object plan = constructor.newInstance("ATMOSPHERIC_GAS_HYDROGEN", 8, 3);
        Object manager = addon.getClass().getMethod("worldManager").invoke(null);
        Object planet = manager.getClass().getMethod("getWorld", World.class).invoke(manager, world);
        if (planet == null) throw new AssertionError("Main world planetary mapping absent");
        var finish = rocketClass.getDeclaredMethod("finishLaunch", Player.class, Block.class, fuelClass,
                planetaryClass, Block.class, reservationClass);
        finish.setAccessible(true);
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("case", name);
        row.put("cancelAt", cancelled);
        row.put("sourceDataBefore", Map.copyOf(rocketData.getAllData()));
        row.put("skullPdcBefore", Base64.getEncoder().encodeToString(((Skull) rocket.getState()).getPersistentDataContainer().serializeToBytes()));
        row.put("skullProfileBefore", profile((Skull) rocket.getState()));
        row.put("sourceBlockDataBefore", rocket.getBlockData().getAsString());
        row.put("cargoBefore", cargo.stream().map(NativeRocketOverflowProbe::stack).toList());
        List<ItemStack> expectedDelivery = new ArrayList<>();
        expectedDelivery.add(SlimefunItem.getById("ATMOSPHERIC_GAS_HYDROGEN").getItem().asQuantity(5));
        expectedDelivery.add(rocketItem.getItem().clone());
        expectedDelivery.addAll(cargo);
        row.put("expectedDelivery", expectedDelivery.stream().map(NativeRocketOverflowProbe::stack).toList());
        if (name.equals("journal_shared_destination")) {
            verifySharedJournalDestination(loader, rocket, menu, cargo, expectedDelivery, foreignEntity);
            return;
        }
        if (name.equals("journal_mid_transfer")) {
            stageMidTransfer(loader, name, rocket, destination, inventory, menu, expectedDelivery, foreignEntity);
            return;
        }
        if (name.startsWith("journal_")) {
            verifyJournaledTransfer(loader, name, rocket, destination, inventory, menu, cargo, expectedDelivery, cancelled, foreignEntity);
            return;
        }
        if (!System.getProperty("galactifun.overflow.mode", "fixed").equals("baseline")) {
            row.put("recoveryCapture", verifyRecoveryCapture(loader, rocket, pad, destination, inventory, menu,
                    expectedDelivery.subList(0, 2), expectedDelivery));
        }
        row.put("physicalFuelBefore", stack(physicalFuel));
        row.put("destinationBefore", stacks(inventory.getStorageContents()));
        row.put("foreignBefore", entity(foreignEntity));
        row.put("replacement", stack(replacement));
        row.put("padTypeBefore", pad.getType().name());
        Inventory freshWrapper = ((Chest) destination.getState()).getBlockInventory();
        row.put("freshWrapperSameObject", inventory == freshWrapper);
        row.put("freshWrapperSameBackend", inventory.equals(freshWrapper));
        row.put("cargoCapacity", 36);
        row.put("destinationCapacity", inventory.getSize());
        activeCase = name;
        cancelAt = cancelled;
        spawnCount = 0;
        events.clear();
        seenEntities.clear();
        spawnEvents.clear();
        destinationSpawnEvents.clear();
        Throwable invocationFailure = null;
        getLogger().info("NATIVE_OVERFLOW_CASE_BEGIN " + name);
        try { finish.invoke(rocketItem, actor, sourceWrapper(rocket, name), plan, planet, destinationWrapper(destination, world, name), attempt); }
        catch (java.lang.reflect.InvocationTargetException failure) { invocationFailure = failure.getCause(); }
        finally {
            activeCase = null;
            if (lateListener != null) {
                HandlerList.unregisterAll(lateListener);
                lateListener = null;
            }
        }
        row.put("invocationFailure", invocationFailure == null ? null : invocationFailure.toString());
        row.put("events", new ArrayList<>(events));
        row.put("spawnAttempts", spawnCount);
        row.put("writerCalls", writerCalls);
        row.put("sourceWrites", sourceWrites);
        row.put("finalEvents", spawnEvents.stream().map(event -> Map.of("uuid", event.getEntity().getUniqueId().toString(), "cancelled", event.isCancelled())).toList());
        row.put("destinationSpawnEvents", new ArrayList<>(destinationSpawnEvents));
        row.put("seenEntitiesAfter", seenEntities.stream().map(NativeRocketOverflowProbe::entity).toList());
        row.put("sourceTypeAfter", rocket.getType().name());
        var afterData = controller.getBlockData(rocket.getLocation());
        row.put("sourceIdAfter", afterData == null ? null : afterData.getSfId());
        row.put("sourceDataAfter", afterData == null ? null : Map.copyOf(afterData.getAllData()));
        row.put("foreignSourceData", foreignSourceData);
        row.put("foreignSourcePdc", foreignSourcePdc);
        row.put("skullPdcAfter", rocket.getState() instanceof Skull after
                ? Base64.getEncoder().encodeToString(after.getPersistentDataContainer().serializeToBytes()) : null);
        row.put("skullProfileAfter", rocket.getState() instanceof Skull after ? profile(after) : null);
        row.put("sourceBlockDataAfter", rocket.getBlockData().getAsString());
        row.put("cargoAfter", java.util.stream.IntStream.range(0, 36).mapToObj(menu::getItemInSlot).map(NativeRocketOverflowProbe::stack).toList());
        row.put("physicalFuelAfter", stack(menu.getItemInSlot(49)));
        row.put("destinationAfter", stacks(inventory.getStorageContents()));
        row.put("destinationTypeAfter", destination.getType().name());
        row.put("actualDestinationAfter", destination.getState() instanceof Chest actual ? stacks(actual.getBlockInventory().getStorageContents()) : null);
        row.put("destinationBackendStillSame", destination.getState() instanceof Chest actual && actual.getBlockInventory().equals(inventory));
        row.put("padTypeAfter", pad.getType().name());
        row.put("recoveryAfter", stacks(recovery.getStorageContents()));
        row.put("foreignAfter", entity(foreignEntity));
        row.put("liveItemsAfter", world.getEntitiesByClass(Item.class).stream().filter(item -> {
            String marker = item.getItemStack().getItemMeta().getPersistentDataContainer().get(key("case"), PersistentDataType.STRING);
            return name.equals(marker);
        }).map(NativeRocketOverflowProbe::entity).toList());
        row.put("localItemsAfter", world.getEntitiesByClass(Item.class).stream()
                .filter(item -> item.getLocation().distanceSquared(destination.getLocation().add(0.5, 1, 0.5)) < 16)
                .map(NativeRocketOverflowProbe::entity).toList());
        row.put("lockedAfter", registryClass.getMethod("isLocked", String.class).invoke(null, reservationKey));
        row.put("ownerThread", Bukkit.isPrimaryThread());
        write(name + ".json", row);
        if (invocationFailure != null) throw new IllegalStateException("Actual finishLaunch threw", invocationFailure);
        getLogger().info("NATIVE_OVERFLOW_CASE_RECORDED " + name + " spawnAttempts=" + spawnCount);
    }

    // Exercise the public inventory-only overload on real native stacks and blocks.
    // The proxy injects a synchronous external mutation only after the first real write.
    private void verifyInventoryOnlyTransfer(ClassLoader loader, String name, Block rocket,
            me.mrCookieSlime.Slimefun.api.inventory.BlockMenu menu, Inventory destination,
            List<ItemStack> cargo, ItemStack fuel) throws Exception {
        var controller = Slimefun.getDatabaseManager().getBlockDataController();
        var source = controller.getBlockData(rocket.getLocation());
        Map<String, String> sourceBefore = Map.copyOf(source.getAllData());
        String pdcBefore = Base64.getEncoder().encodeToString(((Skull) rocket.getState()).getPersistentDataContainer().serializeToBytes());
        boolean[] injected = {false};
        Inventory writer = (Inventory) Proxy.newProxyInstance(Inventory.class.getClassLoader(),
                new Class<?>[] {Inventory.class}, (proxy, method, args) -> {
            Object result;
            try { result = method.invoke(destination, args); }
            catch (java.lang.reflect.InvocationTargetException failure) { throw failure.getCause(); }
            if (method.getName().equals("setItem") && args[1] != null && !injected[0]) {
                injected[0] = true;
                if (name.equals("direct_cargo_conflict")) menu.replaceExistingItem(35, replacement.clone());
                if (name.equals("direct_source_conflict")) source.setData("unknown-owner-note", "foreign direct source");
            }
            return result;
        });
        var transfer = loader.loadClass("io.github.addoncommunity.galactifun.util.RocketCargoTransfer")
                .getMethod("transfer", Block.class, Inventory.class, List.class);
        Throwable failure = null;
        List<?> leftovers = null;
        try { leftovers = (List<?>) transfer.invoke(null, rocket, writer, List.of()); }
        catch (java.lang.reflect.InvocationTargetException wrapped) { failure = wrapped.getCause(); }
        if (!injected[0]) throw new AssertionError("Direct native inventory writer not reached");
        var after = controller.getBlockData(rocket.getLocation());
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("case", name);
        row.put("cargoBefore", cargo.stream().map(NativeRocketOverflowProbe::stack).toList());
        row.put("cargoAfter", java.util.stream.IntStream.range(0, 36).mapToObj(menu::getItemInSlot).map(NativeRocketOverflowProbe::stack).toList());
        row.put("destinationAfter", stacks(destination.getStorageContents()));
        row.put("replacement", stack(replacement));
        row.put("fuelBefore", stack(fuel));
        row.put("fuelAfter", stack(menu.getItemInSlot(49)));
        row.put("sourceBefore", sourceBefore);
        row.put("sourceAfter", after == null ? null : Map.copyOf(after.getAllData()));
        row.put("sourceTypeAfter", rocket.getType().name());
        row.put("pdcBefore", pdcBefore);
        row.put("pdcAfter", rocket.getState() instanceof Skull current
                ? Base64.getEncoder().encodeToString(current.getPersistentDataContainer().serializeToBytes()) : null);
        row.put("leftovers", leftovers == null ? null : leftovers.stream().map(item -> stack((ItemStack) item)).toList());
        if (failure != null) {
            if (!failure.getClass().getName().endsWith("RocketCargoTransfer$TransferException"))
                throw new AssertionError("Unexpected direct transfer failure", failure);
            row.put("mayRelease", failure.getClass().getMethod("mayReleaseLaunch").invoke(failure));
            row.put("cause", failure.getCause().getMessage());
        } else {
            row.put("mayRelease", null);
            row.put("cause", null);
        }
        write(name + ".json", row);
    }

    private void verifyJournaledTransfer(ClassLoader loader, String name, Block rocket, Block destination,
                                         Inventory inventory, me.mrCookieSlime.Slimefun.api.inventory.BlockMenu menu,
                                         List<ItemStack> cargo, List<ItemStack> delivery, int cancelled, Item foreign) throws Exception {
        Class<?> journalType = loader.loadClass("io.github.addoncommunity.galactifun.core.managers.RocketRecoveryJournal");
        Class<?> siteType = loader.loadClass(journalType.getName() + "$Site");
        Class<?> receiptType = loader.loadClass(journalType.getName() + "$Receipt");
        Class<?> transferType = loader.loadClass("io.github.addoncommunity.galactifun.util.RocketCargoTransfer");
        var transfer = transferType.getDeclaredMethod("transferWithRecovery", Block.class, Block.class, Inventory.class, List.class, journalType);
        transfer.setAccessible(true);
        Path directory = getDataFolder().toPath().resolve(name);
        Object journal = journalType.getConstructor(Path.class).newInstance(directory);
        Object site = siteType.getConstructor(UUID.class, int.class, int.class, int.class)
                .newInstance(rocket.getWorld().getUID(), rocket.getX(), rocket.getY(), rocket.getZ());
        byte[] sourceBefore = ((Skull) rocket.getState()).getPersistentDataContainer().serializeToBytes();
        var sourceDataBefore = Map.copyOf(Slimefun.getDatabaseManager().getBlockDataController().getBlockData(rocket.getLocation()).getAllData());
        byte[] fuelBefore = menu.getItemInSlot(49).serializeAsBytes();
        activeCase = name;
        cancelAt = cancelled;
        spawnCount = 0;
        events.clear();
        seenEntities.clear();
        spawnEvents.clear();
        boolean outcomeConflict = name.equals("journal_outcome_conflict");
        Path[] conflictingRecord = {null};
        Map<String, Boolean> failureGate = Map.of();
        Map<String, Boolean> retryGate = Map.of();
        Block source = rocket;
        if (outcomeConflict) {
            // Inject an exclusive-create collision AFTER all overflow admission records
            // but BEFORE the terminal outcome. Keep the physical source operation real.
            source = (Block) Proxy.newProxyInstance(Block.class.getClassLoader(), new Class<?>[] {Block.class}, (proxy, method, arguments) -> {
                if (method.getName().equals("setType") && arguments[0] == Material.AIR && conflictingRecord[0] == null) {
                    Object pending = journalType.getMethod("readPending", siteType).invoke(journal, site);
                    UUID attempt = (UUID) receiptType.getMethod("attempt").invoke(pending);
                    String prefix = rocket.getWorld().getUID() + "_" + rocket.getX() + "_" + rocket.getY() + "_" + rocket.getZ();
                    conflictingRecord[0] = Files.createFile(directory.resolve(prefix + "_" + attempt + ".outcome"));
                }
                try { return method.invoke(rocket, arguments); }
                catch (java.lang.reflect.InvocationTargetException failure) { throw failure.getCause(); }
            });
        }
        try {
            try {
                transfer.invoke(null, source, destination, inventory, delivery.subList(0, 2), journal);
                if (cancelled != 0 || outcomeConflict) throw new AssertionError("Expected journaled transfer failure not observed");
            } catch (java.lang.reflect.InvocationTargetException failure) {
                if ((cancelled == 0 && !outcomeConflict) || !failure.getCause().getClass().getName().endsWith("$TransferException")) throw failure;
                failureGate = requireJournalReleaseDenied(failure.getCause(), !outcomeConflict);
                if (outcomeConflict && !(failure.getCause().getCause() instanceof java.io.UncheckedIOException))
                    throw new AssertionError("Outcome collision did not cause the expected journal write failure", failure);
            }
            Object reopened = journalType.getConstructor(Path.class).newInstance(directory);
            Object receipt = journalType.getMethod("readPending", siteType).invoke(reopened, site);
            String expectedOutcome = outcomeConflict ? "UNREADABLE_OUTCOME" : cancelled == 0 ? "COMMITTED_IN_MEMORY" : "ROLLED_BACK_IN_MEMORY";
            if (outcomeConflict) {
                if (conflictingRecord[0] == null || Files.size(conflictingRecord[0]) != 0)
                    throw new AssertionError("Conflicting outcome was replaced");
                expectJournalIoFailure(journalType.getMethod("readOutcome", receiptType), reopened, receipt);
            } else {
                var outcome = (java.util.Optional<?>) journalType.getMethod("readOutcome", receiptType).invoke(reopened, receipt);
                if (!outcome.orElseThrow().toString().equals(expectedOutcome)) throw new AssertionError("Journal outcome differs");
            }
            List<?> evidence = (List<?>) journalType.getMethod("readOverflowEvidence", receiptType).invoke(reopened, receipt);
            int expected = cancelled == 0 ? delivery.size() - inventory.getSize() : cancelled;
            if (evidence.size() != expected || spawnEvents.size() != expected) throw new AssertionError("Journal overflow evidence count differs");
            for (int i = 0; i < expected; i++) {
                Object entry = evidence.get(i);
                var event = spawnEvents.get(i);
                if (!entry.getClass().getMethod("entity").invoke(entry).equals(event.getEntity().getUniqueId())
                        || (boolean) entry.getClass().getMethod("admitted").invoke(entry) != (cancelled == 0 || i + 1 < cancelled))
                    throw new AssertionError("Journal evidence did not bind actual native spawn");
                if (cancelled != 0 && rocket.getWorld().getEntity(event.getEntity().getUniqueId()) != null)
                    throw new AssertionError("Rollback retained overflow entity");
                if (cancelled == 0 && (rocket.getWorld().getEntity(event.getEntity().getUniqueId()) == null
                        || !event.getEntity().isValid()
                        || !Arrays.equals(delivery.get(inventory.getSize() + i).serializeAsBytes(), event.getEntity().getItemStack().serializeAsBytes())))
                    throw new AssertionError("Committed overflow entity missing or changed");
            }
            if (!foreign.isValid() || !Arrays.equals(fuelBefore, menu.getItemInSlot(49).serializeAsBytes()))
                throw new AssertionError("Foreign entity or fuel changed");
            for (int i = 0; i < cargo.size(); i++) {
                ItemStack actual = menu.getItemInSlot(i);
                if (cancelled == 0 ? actual != null && !actual.getType().isAir()
                        : actual == null || !Arrays.equals(cargo.get(i).serializeAsBytes(), actual.serializeAsBytes()))
                    throw new AssertionError("Journaled physical cargo differs");
            }
            if (cancelled == 0) {
                if (!rocket.getType().isAir()) throw new AssertionError("Committed rocket remains");
                for (int i = 0; i < inventory.getSize(); i++) {
                    if (!Arrays.equals(delivery.get(i).serializeAsBytes(), inventory.getItem(i).serializeAsBytes()))
                        throw new AssertionError("Committed chest bytes differ");
                }
            } else {
                if (!(rocket.getState() instanceof Skull skull) || !Arrays.equals(sourceBefore, skull.getPersistentDataContainer().serializeToBytes())
                        || !sourceDataBefore.equals(Slimefun.getDatabaseManager().getBlockDataController().getBlockData(rocket.getLocation()).getAllData())
                        || !inventory.isEmpty()) throw new AssertionError("Journaled source or chest rollback differs");
                int beforeRetry = spawnCount;
                try {
                    transfer.invoke(null, rocket, destination, inventory, delivery.subList(0, 2), reopened);
                    throw new AssertionError("Existing pending journal allowed second transfer");
                } catch (java.lang.reflect.InvocationTargetException failure) {
                    if (!failure.getCause().getClass().getName().endsWith("$TransferException")) throw failure;
                    retryGate = requireJournalReleaseDenied(failure.getCause(), false);
                }
                if (spawnCount != beforeRetry || !inventory.isEmpty()) throw new AssertionError("Duplicate journal mutated destination");
                for (int i = 0; i < cargo.size(); i++)
                    if (!Arrays.equals(cargo.get(i).serializeAsBytes(), menu.getItemInSlot(i).serializeAsBytes()))
                        throw new AssertionError("Duplicate journal mutated cargo");
            }
            // Compare actual native slot bytes against the persisted before/after plan.
            // This is read-only evidence; no journal outcome or matching slots authorize replay.
            Class<?> observation = loader.loadClass("io.github.addoncommunity.galactifun.core.managers.RocketRecoveryObservation");
            var compare = observation.getMethod("compare", byte[].class, Map.class, Map.class);
            byte[] prepared = (byte[]) receiptType.getMethod("image").invoke(receipt);
            Map<Integer, byte[]> cargoObservation = new java.util.LinkedHashMap<>();
            Map<Integer, byte[]> landingObservation = new java.util.LinkedHashMap<>();
            for (int i = 0; i < 36; i++) {
                ItemStack item = menu.getItemInSlot(i);
                cargoObservation.put(i, item == null || item.getType().isAir() ? new byte[0] : item.serializeAsBytes());
            }
            for (int i = 0; i < inventory.getSize(); i++) {
                ItemStack item = inventory.getItem(i);
                landingObservation.put(i, item == null || item.getType().isAir() ? new byte[0] : item.serializeAsBytes());
            }
            var originalDigests = journalDigests(directory);
            Object observed = compare.invoke(null, prepared, cargoObservation, landingObservation);
            String expectedState = cancelled == 0 ? "AFTER_ONLY" : "BEFORE_ONLY";
            for (String group : List.of("cargo", "landing")) {
                Object slots = observed.getClass().getMethod(group).invoke(observed);
                if (!slots.getClass().getMethod("state").invoke(slots).toString().equals(expectedState))
                    throw new AssertionError("Native slot observation did not match " + group + " " + expectedState);
            }
            // A missing observation must not be interpreted as an empty physical slot.
            cargoObservation.remove(0);
            Object incomplete = compare.invoke(null, prepared, cargoObservation, landingObservation);
            Object incompleteCargo = incomplete.getClass().getMethod("cargo").invoke(incomplete);
            if (!incompleteCargo.getClass().getMethod("state").invoke(incompleteCargo).toString().equals("INCOMPLETE")
                    || !originalDigests.equals(journalDigests(directory)))
                throw new AssertionError("Missing native observation accepted or journal modified");
            getLogger().info("NATIVE_RECOVERY_SLOT_OBSERVATION_VERIFIED " + name + " " + expectedState);
            if (outcomeConflict) expectJournalIoFailure(journalType.getMethod("inspectPending"), reopened);
            else journalType.getMethod("inspectPending").invoke(reopened);
            if (!(boolean) journalType.getMethod("hasPending", siteType).invoke(reopened, site))
                throw new AssertionError("Journaled transfer lost pending reservation");
            write(name + ".json", Map.of("outcome", expectedOutcome, "overflow", expected, "pending", true, "verified", true,
                    "failureGate", failureGate, "retryGate", retryGate));
            // Only after the real transfer and live admission assertions: stabilize
            // disposable fixture drops against motion, despawn and pickup. The test
            // qualifies persisted entity identity, not normal item lifetime.
            for (Object entry : evidence) {
                UUID id = (UUID) entry.getClass().getMethod("entity").invoke(entry);
                if (rocket.getWorld().getEntity(id) instanceof Item item) stabilizeFixtureItem(item);
            }
            stabilizeFixtureItem(foreign);
            var snapshot = recoverySnapshot(name, rocket, destination, menu);
            var payloadWitness = delivery.subList(0, 2).stream().map(ItemStack::serializeAsBytes)
                    .map(Base64.getEncoder()::encodeToString).toList();
            if (!payloadWitness.equals(retainedPayloadWitness(loader, prepared)))
                throw new AssertionError("Journal retained payload differs from original delivery");
            snapshot.put("retainedPayload", payloadWitness);
            snapshot.put("overflowEntities", recoveryEntities(name, rocket.getWorld(), receipt, reopened, loader));
            snapshot.put("foreignEntity", savedForeignEntity(rocket.getWorld(), foreign.getUniqueId(), name));
            write(name + "-saved-before.json", snapshot);
            if (name.equals("journal_success")) committedJournalDestination = destination;
            getLogger().info("NATIVE_JOURNALED_TRANSFER_VERIFIED " + name);
        } finally {
            activeCase = null;
        }
    }

    // Test-only external kill boundary. The real transfer owns its journal and
    // physical mutations; the proxy stops just before actual source removal,
    // after all native drop admissions. No production crash hook is added.
    private void stageMidTransfer(ClassLoader loader, String name, Block rocket, Block destination,
                                  Inventory inventory, me.mrCookieSlime.Slimefun.api.inventory.BlockMenu menu,
                                  List<ItemStack> delivery, Item foreign) throws Exception {
        Class<?> journalType = loader.loadClass("io.github.addoncommunity.galactifun.core.managers.RocketRecoveryJournal");
        Class<?> siteType = loader.loadClass(journalType.getName() + "$Site");
        Class<?> receiptType = loader.loadClass(journalType.getName() + "$Receipt");
        Class<?> transferType = loader.loadClass("io.github.addoncommunity.galactifun.util.RocketCargoTransfer");
        var transfer = transferType.getDeclaredMethod("transferWithRecovery", Block.class, Block.class, Inventory.class, List.class, journalType);
        transfer.setAccessible(true);
        Path directory = getDataFolder().toPath().resolve(name);
        Object journal = journalType.getConstructor(Path.class).newInstance(directory);
        if (!journalDigests(directory).isEmpty()) throw new AssertionError("Fresh crash journal is not empty");
        Object site = siteType.getConstructor(UUID.class, int.class, int.class, int.class)
                .newInstance(rocket.getWorld().getUID(), rocket.getX(), rocket.getY(), rocket.getZ());
        stabilizeFixtureItem(foreign);
        var pre = recoverySnapshot(name, rocket, destination, menu);
        pre.put("foreignEntity", savedForeignEntity(rocket.getWorld(), foreign.getUniqueId(), name));
        write(name + "-pre-save.json", pre);
        Path trigger = getDataFolder().toPath().resolve("mid-transfer-start");
        Runnable start = () -> {
            try {
                if (!Bukkit.isPrimaryThread()) throw new AssertionError("Crash fixture requires owner thread");
                activeCase = name;
                cancelAt = 0;
                spawnCount = 0;
                events.clear();
                seenEntities.clear();
                spawnEvents.clear();
                Block source = (Block) Proxy.newProxyInstance(Block.class.getClassLoader(), new Class<?>[] {Block.class}, (proxy, method, arguments) -> {
                    if (method.getName().equals("setType") && arguments[0] == Material.AIR) {
                        Object receipt = journalType.getMethod("readPending", siteType).invoke(journal, site);
                        var outcome = (java.util.Optional<?>) journalType.getMethod("readOutcome", receiptType).invoke(journal, receipt);
                        if (outcome.isPresent() || !rocket.getType().equals(Material.PLAYER_HEAD)
                                || spawnCount != 11 || !foreign.isValid())
                            throw new AssertionError("Wrong pre-source-removal crash boundary");
                        for (int i = 0; i < 36; i++) {
                            ItemStack item = menu.getItemInSlot(i);
                            if (item != null && !item.getType().isAir()) throw new AssertionError("Cargo debit incomplete at crash boundary");
                        }
                        for (int i = 0; i < inventory.getSize(); i++)
                            if (!delivery.get(i).equals(inventory.getItem(i))) throw new AssertionError("Landing differs at crash boundary");
                        byte[] prepared = (byte[]) receiptType.getMethod("image").invoke(receipt);
                        var snapshot = recoverySnapshot(name, rocket, destination, menu);
                        snapshot.put("retainedPayload", retainedPayloadWitness(loader, prepared));
                        snapshot.put("overflowEntities", recoveryEntities(name, rocket.getWorld(), receipt, journal, loader));
                        snapshot.put("foreignEntity", savedForeignEntity(rocket.getWorld(), foreign.getUniqueId(), name));
                        write(name + "-boundary.json", snapshot);
                        getLogger().info("NATIVE_MID_TRANSFER_KILL_BOUNDARY");
                        // Parent process must SIGKILL while this real call is still
                        // in progress. Never fall through to a successful transfer.
                        Thread.sleep(15000);
                        throw new AssertionError("External SIGKILL did not arrive at boundary");
                    }
                    try { return method.invoke(rocket, arguments); }
                    catch (java.lang.reflect.InvocationTargetException failure) { throw failure.getCause(); }
                });
                transfer.invoke(null, source, destination, inventory, delivery.subList(0, 2), journal);
                throw new AssertionError("Crash transfer returned without external kill");
            } catch (Throwable failure) {
                getLogger().log(java.util.logging.Level.SEVERE, "NATIVE_OVERFLOW_FIXTURE_INCOMPLETE", failure);
            }
        };
        awaitMidTransferTrigger(trigger, start, 2000);
    }

    private void awaitMidTransferTrigger(Path trigger, Runnable start, int ticksLeft) {
        if (Files.exists(trigger)) {
            start.run();
        } else if (ticksLeft <= 0) {
            getLogger().severe("NATIVE_OVERFLOW_FIXTURE_INCOMPLETE missing crash trigger");
        } else {
            Bukkit.getScheduler().runTaskLater(this, () -> awaitMidTransferTrigger(trigger, start, ticksLeft - 5), 5L);
        }
    }

    // Restart without seeding or replay. Require the pre-transfer save to be
    // intact; retain observations and fail the lane if independent stores
    // persisted a mixed state. Pending evidence is never completion authority.
    private void verifyMidTransferRestart(Plugin addon, World world, Runnable complete) {
        int x = 2048 + 64 * 27;
        String name = "journal_mid_transfer";
        loadFixtureChunk(world, x >> 4, 256 >> 4, false, () ->
                loadFixtureChunk(world, (x + 16) >> 4, 256 >> 4, false, () -> {
                    try {
                        var controller = Slimefun.getDatabaseManager().getBlockDataController();
                        Block pad = world.getBlockAt(x, 80, 256);
                        Block rocket = pad.getRelative(BlockFace.UP);
                        Block destination = pad.getRelative(BlockFace.EAST, 16);
                        controller.getChunkData(pad.getChunk());
                        var padData = controller.getBlockData(pad.getLocation());
                        if (padData == null) throw new AssertionError("Saved crash pad absent");
                        if (!padData.isDataLoaded()) controller.loadBlockData(padData);
                        var sourceData = controller.getBlockData(rocket.getLocation());
                        if (sourceData != null && !sourceData.isDataLoaded()) controller.loadBlockData(sourceData);
                        var menu = padData.getBlockMenu();
                        if (menu == null) throw new AssertionError("Saved crash menu absent");
                        ClassLoader loader = addon.getClass().getClassLoader();
                        Class<?> journalType = loader.loadClass("io.github.addoncommunity.galactifun.core.managers.RocketRecoveryJournal");
                        Class<?> siteType = loader.loadClass(journalType.getName() + "$Site");
                        Class<?> receiptType = loader.loadClass(journalType.getName() + "$Receipt");
                        Path directory = getDataFolder().toPath().resolve(name);
                        Object journal = journalType.getConstructor(Path.class).newInstance(directory);
                        var siteConstructor = siteType.getConstructor(UUID.class, int.class, int.class, int.class);
                        Object sourceSite = siteConstructor.newInstance(world.getUID(), x, 81, 256);
                        Object padSite = siteConstructor.newInstance(world.getUID(), x, 80, 256);
                        Object landingSite = siteConstructor.newInstance(world.getUID(), x + 16, 80, 256);
                        var records = journalDigests(directory);
                        journalType.getMethod("inspectPending").invoke(journal);
                        for (Object site : List.of(sourceSite, padSite, landingSite))
                            if (!(boolean) journalType.getMethod("isReserved", siteType).invoke(journal, site))
                                throw new AssertionError("Crash reservation lost");
                        Object receipt = journalType.getMethod("readPending", siteType).invoke(journal, sourceSite);
                        if (((java.util.Optional<?>) journalType.getMethod("readOutcome", receiptType).invoke(journal, receipt)).isPresent())
                            throw new AssertionError("Unfinished crash has outcome");
                        byte[] prepared = (byte[]) receiptType.getMethod("image").invoke(receipt);
                        var actual = recoverySnapshot(name, rocket, destination, menu);
                        actual.put("retainedPayload", retainedPayloadWitness(loader, prepared));
                        var before = com.google.gson.JsonParser.parseString(Files.readString(
                                getDataFolder().toPath().resolve(name + "-pre-save.json"))).getAsJsonObject();
                        UUID foreignId = UUID.fromString(before.getAsJsonObject("foreignEntity").get("uuid").getAsString());
                        actual.put("foreignEntity", savedForeignEntity(world, foreignId, name));
                        List<?> evidence = (List<?>) journalType.getMethod("readOverflowEvidence", receiptType).invoke(journal, receipt);
                        if (evidence.size() != 11) throw new AssertionError("Crash admission evidence lost");
                        var observed = new ArrayList<Map<String, Object>>();
                        for (int i = 0; i < evidence.size(); i++) {
                            Object entry = evidence.get(i);
                            UUID id = (UUID) entry.getClass().getMethod("entity").invoke(entry);
                            UUID entityWorld = (UUID) entry.getClass().getMethod("world").invoke(entry);
                            boolean admitted = (boolean) entry.getClass().getMethod("admitted").invoke(entry);
                            if (!admitted || !entityWorld.equals(world.getUID())
                                    || (int) entry.getClass().getMethod("index").invoke(entry) != i)
                                throw new AssertionError("Crash admission identity differs");
                            var row = new LinkedHashMap<String, Object>();
                            row.put("index", i);
                            row.put("uuid", id.toString());
                            row.put("world", entityWorld.toString());
                            row.put("admitted", admitted);
                            var live = world.getEntity(id);
                            row.put("stack", live instanceof Item item ? stack(item.getItemStack()) : null);
                            observed.add(row);
                        }
                        actual.put("overflowEntities", observed);
                        var extraEntities = new ArrayList<Map<String, Object>>();
                        for (Item item : world.getEntitiesByClass(Item.class)) {
                            var meta = item.getItemStack().getItemMeta();
                            if (meta != null && name.equals(meta.getPersistentDataContainer().get(key("case"), PersistentDataType.STRING)))
                                extraEntities.add(entity(item));
                        }
                        write(name + "-saved-after.json", actual);
                        write(name + "-loaded-drops.json", extraEntities);
                        var cargo = new LinkedHashMap<Integer, byte[]>();
                        var landing = new LinkedHashMap<Integer, byte[]>();
                        for (int i = 0; i < 36; i++) {
                            ItemStack item = menu.getItemInSlot(i);
                            cargo.put(i, item == null || item.getType().isAir() ? new byte[0] : item.serializeAsBytes());
                        }
                        var inventory = ((Chest) destination.getState()).getBlockInventory();
                        for (int i = 0; i < inventory.getSize(); i++) {
                            ItemStack item = inventory.getItem(i);
                            landing.put(i, item == null || item.getType().isAir() ? new byte[0] : item.serializeAsBytes());
                        }
                        var observer = loader.loadClass("io.github.addoncommunity.galactifun.core.managers.RocketRecoveryObservation");
                        Object report = observer.getMethod("compareNative", byte[].class, Map.class, Map.class)
                                .invoke(null, prepared, cargo, landing);
                        var states = new LinkedHashMap<String, String>();
                        for (String group : List.of("cargo", "landing")) {
                            Object slots = report.getClass().getMethod(group).invoke(report);
                            states.put(group, slots.getClass().getMethod("state").invoke(slots).toString());
                        }
                        write(name + "-slot-states.json", states);
                        if (!states.equals(Map.of("cargo", "BEFORE_ONLY", "landing", "BEFORE_ONLY"))
                                || !extraEntities.isEmpty() || !records.equals(journalDigests(directory)))
                            throw new AssertionError("Mixed or changed saved crash state; retained evidence requires reconciliation");
                        // Independent runner verifies source/PDC/profile, fuel,
                        // exact typed stacks, foreign entity, receipt checksums and
                        // all eleven absent UUIDs against the two original witnesses.
                        getLogger().info("NATIVE_MID_TRANSFER_RESTART_VERIFIED");
                        complete.run();
                    } catch (Throwable failure) {
                        getLogger().log(java.util.logging.Level.SEVERE, "NATIVE_OVERFLOW_FIXTURE_INCOMPLETE", failure);
                    }
                }));
    }

    // A distinct server JVM reopens the same saved world and reads only existing chunks.
    // No fixture seeding, replay, restoration, receipt replacement or source mutation.
    private void runRecoveryRestart() {
        try {
            if (!Bukkit.isPrimaryThread()) throw new AssertionError("Native owner thread required");
            Slimefun.getTickerTask().halt();
            Plugin addon = Bukkit.getPluginManager().getPlugin("Galactifun");
            if (addon == null || !addon.isEnabled()) throw new AssertionError("Galactifun unavailable on restart");
            World world = Bukkit.getWorlds().get(0);
            write("restart-environment.json", Map.of("paper", Bukkit.getVersion(), "addon", binary(addon),
                    "core", binary(Slimefun.instance()), "ownerThread", Bukkit.isPrimaryThread(),
                    "world", world.getUID().toString()));
            verifyRecoveryRestartCase(addon, world, 0);
        } catch (Throwable failure) {
            getLogger().log(java.util.logging.Level.SEVERE, "NATIVE_OVERFLOW_FIXTURE_INCOMPLETE", failure);
        }
    }

    private void verifyRecoveryRestartCase(Plugin addon, World world, int position) {
        String[] names = {"journal_success", "journal_cancel", "journal_outcome_conflict"};
        int[] indices = {20, 22, 23};
        if (position == names.length) {
            Runnable complete = () -> {
                world.removePluginChunkTickets(this);
                Bukkit.getScheduler().runTaskLater(this,
                        () -> getLogger().info("NATIVE_RECOVERY_SAVED_WORLD_COMPLETE cases=3"), 40L);
            };
            if (Boolean.getBoolean("galactifun.overflow.midTransfer")) verifyMidTransferRestart(addon, world, complete);
            else complete.run();
            return;
        }
        String name = names[position];
        int x = 2048 + 64 * indices[position];
        loadFixtureChunk(world, x >> 4, 256 >> 4, false, () ->
                loadFixtureChunk(world, (x + 16) >> 4, 256 >> 4, false, () -> {
                    try {
                        var controller = Slimefun.getDatabaseManager().getBlockDataController();
                        Block pad = world.getBlockAt(x, 80, 256);
                        Block rocket = pad.getRelative(BlockFace.UP);
                        Block destination = pad.getRelative(BlockFace.EAST, 16);
                        controller.getChunkData(pad.getChunk());
                        var padData = controller.getBlockData(pad.getLocation());
                        if (padData == null || !"LAUNCH_PAD_CORE".equals(padData.getSfId()))
                            throw new AssertionError("Saved recovery pad absent: " + name);
                        if (!padData.isDataLoaded()) controller.loadBlockData(padData);
                        var sourceData = controller.getBlockData(rocket.getLocation());
                        if (sourceData != null && !sourceData.isDataLoaded()) controller.loadBlockData(sourceData);
                        var menu = padData.getBlockMenu();
                        if (menu == null) throw new AssertionError("Saved recovery menu absent: " + name);
                        ClassLoader loader = addon.getClass().getClassLoader();
                        Class<?> journalType = loader.loadClass("io.github.addoncommunity.galactifun.core.managers.RocketRecoveryJournal");
                        Class<?> siteType = loader.loadClass(journalType.getName() + "$Site");
                        Object journal = journalType.getConstructor(Path.class).newInstance(getDataFolder().toPath().resolve(name));
                        Object site = siteType.getConstructor(UUID.class, int.class, int.class, int.class)
                                .newInstance(world.getUID(), x, 81, 256);
                        if (!(boolean) journalType.getMethod("hasPending", siteType).invoke(journal, site))
                            throw new AssertionError("Saved pending reservation absent: " + name);
                        if (name.equals("journal_outcome_conflict"))
                            expectJournalIoFailure(journalType.getMethod("inspectPending"), journal);
                        else journalType.getMethod("inspectPending").invoke(journal);
                        Object receipt = journalType.getMethod("readPending", siteType).invoke(journal, site);
                        byte[] prepared = (byte[]) receipt.getClass().getMethod("image").invoke(receipt);
                        var cargo = new LinkedHashMap<Integer, byte[]>();
                        var landing = new LinkedHashMap<Integer, byte[]>();
                        for (int i = 0; i < 36; i++) {
                            ItemStack item = menu.getItemInSlot(i);
                            cargo.put(i, item == null || item.getType().isAir() ? new byte[0] : item.serializeAsBytes());
                        }
                        var inventory = ((Chest) destination.getState()).getBlockInventory();
                        for (int i = 0; i < inventory.getSize(); i++) {
                            ItemStack item = inventory.getItem(i);
                            landing.put(i, item == null || item.getType().isAir() ? new byte[0] : item.serializeAsBytes());
                        }
                        var observer = loader.loadClass("io.github.addoncommunity.galactifun.core.managers.RocketRecoveryObservation");
                        var report = observer.getMethod("compareNative", byte[].class, Map.class, Map.class)
                                .invoke(null, prepared, cargo, landing);
                        String expectedState = name.equals("journal_cancel") ? "BEFORE_ONLY" : "AFTER_ONLY";
                        for (String group : List.of("cargo", "landing")) {
                            Object slots = report.getClass().getMethod(group).invoke(report);
                            if (!slots.getClass().getMethod("state").invoke(slots).toString().equals(expectedState))
                                throw new AssertionError("Saved typed recovery observation differs: " + name + "/" + group);
                        }
                        getLogger().info("NATIVE_RECOVERY_TYPED_OBSERVATION_VERIFIED " + name + " " + expectedState);
                        Map<String, Object> actual = recoverySnapshot(name, rocket, destination, menu);
                        var before = com.google.gson.JsonParser.parseString(Files.readString(getDataFolder().toPath().resolve(name + "-saved-before.json")));
                        UUID foreignId = UUID.fromString(before.getAsJsonObject().getAsJsonObject("foreignEntity").get("uuid").getAsString());
                        actual.put("retainedPayload", retainedPayloadWitness(loader, prepared));
                        actual.put("overflowEntities", recoveryEntities(name, world, receipt, journal, loader));
                        actual.put("foreignEntity", savedForeignEntity(world, foreignId, name));
                        write(name + "-saved-after.json", actual);
                        var after = com.google.gson.JsonParser.parseString(Files.readString(getDataFolder().toPath().resolve(name + "-saved-after.json")));
                        verifySavedState(before.getAsJsonObject(), after.getAsJsonObject(), name);
                        getLogger().info("NATIVE_RECOVERY_SAVED_WORLD_VERIFIED " + name);
                        Bukkit.getScheduler().runTaskLater(this,
                                () -> verifyRecoveryRestartCase(addon, world, position + 1), 5L);
                    } catch (Throwable failure) {
                        getLogger().log(java.util.logging.Level.SEVERE, "NATIVE_OVERFLOW_FIXTURE_INCOMPLETE", failure);
                    }
                }));
    }

    // Across JVMs NBT compounds may serialize in a different key order. Retain the
    // original raw bytes in both receipts; require native full and unit item equality.
    // The independent Python reader additionally compares every typed NBT field.
    private static void verifySavedStack(com.google.gson.JsonElement before, com.google.gson.JsonElement after, String label) {
        if (before.isJsonNull() || after.isJsonNull()) {
            if (!before.equals(after)) throw new AssertionError("Saved slot presence differs: " + label);
            return;
        }
        var a = before.getAsJsonObject();
        var b = after.getAsJsonObject();
        if (!a.keySet().equals(b.keySet()) || !a.get("type").equals(b.get("type"))
                || !a.get("amount").equals(b.get("amount")))
            throw new AssertionError("Saved stack shape differs: " + label);
        for (String field : List.of("bytes", "unitBytes")) {
            ItemStack first = ItemStack.deserializeBytes(Base64.getDecoder().decode(a.get(field).getAsString()));
            ItemStack second = ItemStack.deserializeBytes(Base64.getDecoder().decode(b.get(field).getAsString()));
            if (!first.equals(second)) throw new AssertionError("Saved native stack differs: " + label + "/" + field);
        }
    }

    private static void verifySavedState(com.google.gson.JsonObject before, com.google.gson.JsonObject after, String name) {
        for (String field : List.of("cargo", "landingSlots")) {
            var a = before.remove(field).getAsJsonArray();
            var b = after.remove(field).getAsJsonArray();
            int size = field.equals("cargo") ? 36 : 27;
            if (a.size() != size || b.size() != size) throw new AssertionError("Saved slot layout differs: " + name);
            for (int slot = 0; slot < size; slot++) verifySavedStack(a.get(slot), b.get(slot), name + "/" + field + "/" + slot);
        }
        for (String field : List.of("fuel", "padMarker", "sourceProfile")) {
            var a = before.remove(field);
            var b = after.remove(field);
            if (a == null || b == null) {
                if (!field.equals("sourceProfile") || a != b)
                    throw new AssertionError("Saved stack field missing: " + field);
            } else verifySavedStack(a, b, name + "/" + field);
        }
        var left = before.remove("overflowEntities").getAsJsonArray();
        var right = after.remove("overflowEntities").getAsJsonArray();
        int expected = name.equals("journal_cancel") ? 2 : 11;
        if (left.size() != expected || right.size() != expected)
            throw new AssertionError("Saved overflow layout differs: " + name);
        for (int i = 0; i < expected; i++)
            verifySavedEntity(left.get(i).getAsJsonObject(), right.get(i).getAsJsonObject(), name + "/overflow/" + i);
        verifySavedEntity(before.remove("foreignEntity").getAsJsonObject(),
                after.remove("foreignEntity").getAsJsonObject(), name + "/foreign");
        if (!before.equals(after)) throw new AssertionError("Saved block, metadata or journal differs: " + name);
    }

    private static void verifySavedEntity(com.google.gson.JsonObject before, com.google.gson.JsonObject after, String label) {
        verifySavedStack(before.remove("stack"), after.remove("stack"), label);
        if (!before.equals(after)) throw new AssertionError("Saved entity identity differs: " + label);
    }

    private static void stabilizeFixtureItem(Item item) {
        item.setVelocity(new org.bukkit.util.Vector(0, 0, 0));
        item.setGravity(false);
        item.setUnlimitedLifetime(true);
        item.setPickupDelay(32767);
    }

    private Map<String, Object> savedForeignEntity(World world, UUID id, String name) {
        if (!(world.getEntity(id) instanceof Item item) || !item.isValid() || item.isDead()
                || !item.getWorld().getUID().equals(world.getUID()))
            throw new AssertionError("Foreign saved entity missing: " + name);
        ItemStack actual = item.getItemStack();
        if (actual.getType() != Material.GOLD_INGOT || actual.getAmount() != 4
                || !name.equals(actual.getItemMeta().getPersistentDataContainer().get(key("foreign"), PersistentDataType.STRING)))
            throw new AssertionError("Foreign saved entity changed: " + name);
        return Map.of("uuid", id.toString(), "world", world.getUID().toString(), "stack", stack(actual));
    }

    private static List<String> retainedPayloadWitness(ClassLoader loader, byte[] prepared) throws Exception {
        Class<?> codec = loader.loadClass("io.github.addoncommunity.galactifun.core.managers.RocketRecoveryImage");
        Object image = codec.getMethod("decode", byte[].class).invoke(null, prepared);
        var retained = (java.util.Optional<?>) image.getClass().getMethod("retainedPayload").invoke(image);
        List<?> items = (List<?>) retained.orElseThrow();
        return items.stream().map(item -> Base64.getEncoder().encodeToString((byte[]) item)).toList();
    }

    private List<Map<String, Object>> recoveryEntities(String name, World world, Object receipt,
                                                               Object journal, ClassLoader loader) throws Exception {
        Class<?> imageType = loader.loadClass("io.github.addoncommunity.galactifun.core.managers.RocketRecoveryImage");
        Object image = imageType.getMethod("decode", byte[].class)
                .invoke(null, receipt.getClass().getMethod("image").invoke(receipt));
        List<?> planned = (List<?>) image.getClass().getMethod("overflow").invoke(image);
        List<?> evidence = (List<?>) journal.getClass().getMethod("readOverflowEvidence", receipt.getClass()).invoke(journal, receipt);
        boolean rollback = name.equals("journal_cancel");
        if (planned.size() != 11 || evidence.size() != (rollback ? 2 : 11))
            throw new AssertionError("Saved overflow plan/evidence dimensions differ: " + name);
        var ids = new java.util.HashSet<UUID>();
        var rows = new ArrayList<Map<String, Object>>();
        for (int i = 0; i < evidence.size(); i++) {
            Object entry = evidence.get(i);
            UUID id = (UUID) entry.getClass().getMethod("entity").invoke(entry);
            UUID entityWorld = (UUID) entry.getClass().getMethod("world").invoke(entry);
            boolean admitted = (boolean) entry.getClass().getMethod("admitted").invoke(entry);
            int index = (int) entry.getClass().getMethod("index").invoke(entry);
            if (index != i || !ids.add(id) || !entityWorld.equals(world.getUID()) || admitted != (!rollback || i == 0))
                throw new AssertionError("Saved overflow journal identity differs: " + name + "/" + i);
            var row = new LinkedHashMap<String, Object>();
            row.put("index", index);
            row.put("uuid", id.toString());
            row.put("world", entityWorld.toString());
            row.put("admitted", admitted);
            var live = world.getEntity(id);
            if (rollback) {
                if (live != null) throw new AssertionError("Rolled-back overflow reappeared: " + id);
                row.put("stack", null);
            } else {
                if (!(live instanceof Item item) || !item.isValid() || item.isDead()
                        || !item.getWorld().getUID().equals(entityWorld)
                        || !ItemStack.deserializeBytes((byte[]) planned.get(i)).equals(item.getItemStack()))
                    throw new AssertionError("Saved admitted overflow absent or changed: " + id);
                row.put("stack", stack(item.getItemStack()));
            }
            rows.add(row);
        }
        // Detect unrecorded copies in the two loaded fixture chunks, including a
        // reappearing rollback entity with a different UUID. Not a whole-world scan.
        for (Item item : world.getEntitiesByClass(Item.class)) {
            var meta = item.getItemStack().getItemMeta();
            if (meta != null && name.equals(meta.getPersistentDataContainer().get(key("case"), PersistentDataType.STRING))
                    && (rollback || !ids.contains(item.getUniqueId())))
                throw new AssertionError("Unexpected loaded overflow entity: " + item.getUniqueId());
        }
        return rows;
    }

    private Map<String, Object> recoverySnapshot(String name, Block rocket, Block destination,
            me.mrCookieSlime.Slimefun.api.inventory.BlockMenu menu) throws Exception {
        if (!Bukkit.isPrimaryThread()) throw new AssertionError("Native owner thread required");
        Block pad = rocket.getRelative(BlockFace.DOWN);
        Chest chest = (Chest) destination.getState();
        var controller = Slimefun.getDatabaseManager().getBlockDataController();
        var source = controller.getBlockData(rocket.getLocation());
        var row = new LinkedHashMap<String, Object>();
        row.put("world", rocket.getWorld().getUID().toString());
        row.put("source", List.of(rocket.getX(), rocket.getY(), rocket.getZ()));
        row.put("landing", List.of(destination.getX(), destination.getY(), destination.getZ()));
        row.put("sourceBlock", rocket.getBlockData().getAsString());
        row.put("sourceId", source == null ? null : source.getSfId());
        row.put("sourceData", source == null ? null : Map.copyOf(source.getAllData()));
        if (rocket.getState() instanceof Skull skull) {
            row.put("sourcePdc", Base64.getEncoder().encodeToString(skull.getPersistentDataContainer().serializeToBytes()));
            row.put("sourceProfile", profile(skull));
        }
        row.put("padBlock", pad.getBlockData().getAsString());
        var padData = controller.getBlockData(pad.getLocation());
        if (padData == null || !("LAUNCH_PAD_CORE".equals(padData.getSfId()))
                || !(name + ":9007199254741111").equals(padData.getAllData().get("native-recovery-probe")))
            throw new AssertionError("Durable pad metadata sentinel missing: " + name);
        row.put("padData", Map.copyOf(padData.getAllData()));
        if (menu.getItemInSlot(36) == null || menu.getItemInSlot(36).getType() != Material.GRAY_STAINED_GLASS_PANE)
            throw new AssertionError("Generated background missing: " + name);
        List<Map<String, Object>> cargo = new ArrayList<>();
        for (int slot = 0; slot < 36; slot++) cargo.add(stack(menu.getItemInSlot(slot)));
        row.put("cargo", cargo);
        row.put("fuel", stack(menu.getItemInSlot(49)));
        row.put("padMarker", stack(menu.getItemInSlot(36)));
        row.put("landingBlock", destination.getBlockData().getAsString());
        row.put("landingName", chest.customName() == null ? null : net.kyori.adventure.text.serializer.gson.GsonComponentSerializer.gson().serialize(chest.customName()));
        row.put("landingPdc", Base64.getEncoder().encodeToString(chest.getPersistentDataContainer().serializeToBytes()));
        row.put("landingSlots", stacks(chest.getBlockInventory().getStorageContents()));
        row.put("journal", journalDigests(getDataFolder().toPath().resolve(name)));
        return row;
    }

    // A second real rocket uses the first attempt's committed chest and reopened journal.
    // Neither the winning delivery nor the rejected source may change.
    private void verifySharedJournalDestination(ClassLoader loader, Block rocket,
            me.mrCookieSlime.Slimefun.api.inventory.BlockMenu menu, List<ItemStack> cargo,
            List<ItemStack> delivery, Item foreign) throws Exception {
        Block target = committedJournalDestination;
        if (target == null || !(target.getState() instanceof Chest chest))
            throw new AssertionError("Committed native journal destination missing");
        Inventory destination = chest.getBlockInventory();
        List<?> destinationBefore = stacks(destination.getStorageContents());
        byte[] sourcePdc = ((Skull) rocket.getState()).getPersistentDataContainer().serializeToBytes();
        String blockBefore = rocket.getBlockData().getAsString();
        var sourceDataBefore = Map.copyOf(Slimefun.getDatabaseManager().getBlockDataController()
                .getBlockData(rocket.getLocation()).getAllData());
        byte[] fuel = menu.getItemInSlot(49).serializeAsBytes();
        Class<?> journalType = loader.loadClass("io.github.addoncommunity.galactifun.core.managers.RocketRecoveryJournal");
        Class<?> siteType = loader.loadClass(journalType.getName() + "$Site");
        Class<?> transferType = loader.loadClass("io.github.addoncommunity.galactifun.util.RocketCargoTransfer");
        var transfer = transferType.getDeclaredMethod("transferWithRecovery", Block.class, Block.class,
                Inventory.class, List.class, journalType);
        transfer.setAccessible(true);
        Path directory = getDataFolder().toPath().resolve("journal_success");
        Object reopened = journalType.getConstructor(Path.class).newInstance(directory);
        var constructor = siteType.getConstructor(UUID.class, int.class, int.class, int.class);
        Object targetSite = constructor.newInstance(target.getWorld().getUID(), target.getX(), target.getY(), target.getZ());
        Object sourceSite = constructor.newInstance(rocket.getWorld().getUID(), rocket.getX(), rocket.getY(), rocket.getZ());
        if (!(boolean) journalType.getMethod("isReserved", siteType).invoke(reopened, targetSite)
                || (boolean) journalType.getMethod("hasPending", siteType).invoke(reopened, sourceSite))
            throw new AssertionError("Shared target reservation setup differs");
        Map<String, String> recordsBefore = journalDigests(directory);
        Map<String, Boolean> failureGate;
        activeCase = "journal_shared_destination";
        cancelAt = 0;
        spawnCount = 0;
        events.clear();
        seenEntities.clear();
        spawnEvents.clear();
        destinationSpawnEvents.clear();
        try {
            try {
                transfer.invoke(null, rocket, target, destination, delivery.subList(0, 2), reopened);
                throw new AssertionError("Shared destination admitted a second native transfer");
            } catch (java.lang.reflect.InvocationTargetException failure) {
                Throwable cause = failure.getCause();
                if (!cause.getClass().getName().endsWith("$TransferException")
                        || !(cause.getCause() instanceof java.io.UncheckedIOException io)
                        || !(io.getCause() instanceof java.nio.file.FileAlreadyExistsException)) throw failure;
                failureGate = requireJournalReleaseDenied(cause, false);
            }
            if (spawnCount != 0 || !spawnEvents.isEmpty() || !destinationSpawnEvents.isEmpty()
                    || !foreign.isValid() || !destinationBefore.equals(stacks(((Chest) target.getState()).getBlockInventory().getStorageContents()))
                    || !recordsBefore.equals(journalDigests(directory))
                    || (boolean) journalType.getMethod("hasPending", siteType).invoke(reopened, sourceSite)
                    || !(boolean) journalType.getMethod("isReserved", siteType).invoke(reopened, targetSite)
                    || !blockBefore.equals(rocket.getBlockData().getAsString())
                    || !Arrays.equals(sourcePdc, ((Skull) rocket.getState()).getPersistentDataContainer().serializeToBytes())
                    || !sourceDataBefore.equals(Slimefun.getDatabaseManager().getBlockDataController()
                            .getBlockData(rocket.getLocation()).getAllData())
                    || !Arrays.equals(fuel, menu.getItemInSlot(49).serializeAsBytes()))
                throw new AssertionError("Shared destination rejection mutated native state or evidence");
            for (int i = 0; i < cargo.size(); i++) {
                if (!Arrays.equals(cargo.get(i).serializeAsBytes(), menu.getItemInSlot(i).serializeAsBytes()))
                    throw new AssertionError("Shared destination rejection mutated cargo");
            }
            write("journal_shared_destination.json", Map.of("verified", true, "newSpawnEvents", spawnCount,
                    "retainedReceiptDigests", recordsBefore, "destinationUnchanged", true, "sourceUnchanged", true,
                    "failureGate", failureGate));
            getLogger().info("NATIVE_JOURNALED_TRANSFER_VERIFIED journal_shared_destination");
        } finally {
            activeCase = null;
        }
    }

    private static Map<String, Boolean> requireJournalReleaseDenied(Throwable failure, boolean expectedPhysical) throws Exception {
        var type = failure.getClass();
        boolean physical = (boolean) type.getMethod("physicalRollbackComplete").invoke(failure);
        boolean legacy = (boolean) type.getMethod("rollbackComplete").invoke(failure);
        boolean release = (boolean) type.getMethod("mayReleaseLaunch").invoke(failure);
        if (physical != expectedPhysical || legacy || release)
            throw new AssertionError("Journal failure confused physical rollback with release authority", failure);
        return Map.of("physicalRollbackComplete", physical, "rollbackComplete", legacy, "mayReleaseLaunch", release);
    }

    private static Map<String, String> journalDigests(Path directory) throws Exception {
        Map<String, String> digests = new java.util.TreeMap<>();
        try (var entries = Files.list(directory)) {
            for (Path file : entries.toList()) {
                digests.put(file.getFileName().toString(),
                        java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file))));
            }
        }
        return Map.copyOf(digests);
    }

    private static void expectJournalIoFailure(java.lang.reflect.Method method, Object receiver, Object... args) throws Exception {
        try {
            method.invoke(receiver, args);
            throw new AssertionError("Corrupt outcome was accepted: " + method.getName());
        } catch (java.lang.reflect.InvocationTargetException failure) {
            if (!(failure.getCause() instanceof java.io.IOException)) throw failure;
        }
    }

    private Map<String, Object> verifyRecoveryCapture(ClassLoader loader, Block rocket, Block pad, Block destination,
            Inventory inventory, me.mrCookieSlime.Slimefun.api.inventory.BlockMenu menu,
            List<ItemStack> retained, List<ItemStack> expectedDelivery) throws Exception {
        Class<?> transfer = loader.loadClass("io.github.addoncommunity.galactifun.util.RocketCargoTransfer");
        var capture = transfer.getDeclaredMethod("captureRecoveryImage", Block.class, Block.class, Inventory.class, List.class);
        capture.setAccessible(true);
        byte[] bytes = (byte[]) capture.invoke(null, rocket, destination, inventory, retained);
        Class<?> codec = loader.loadClass("io.github.addoncommunity.galactifun.core.managers.RocketRecoveryImage");
        Object image = codec.getMethod("decode", byte[].class).invoke(null, bytes);
        byte[] roundtrip = (byte[]) codec.getMethod("encode", image.getClass()).invoke(null, image);
        if (!Arrays.equals(bytes, roundtrip)) throw new AssertionError("Recovery image round trip changed");
        if (!retainedPayloadWitness(loader, bytes).equals(retained.stream().map(ItemStack::serializeAsBytes)
                .map(Base64.getEncoder()::encodeToString).toList()))
            throw new AssertionError("Recovery retained payload bytes differ");
        var controller = Slimefun.getDatabaseManager().getBlockDataController();
        Skull skull = (Skull) rocket.getState();
        ItemStack visual = new ItemStack(skull.getType());
        visual.setData(DataComponentTypes.PROFILE, skull.getProfile());
        verifyBlockImage((byte[]) image.getClass().getMethod("source").invoke(image), rocket,
                controller.getBlockData(rocket.getLocation()).getSfId(),
                controller.getBlockData(rocket.getLocation()).getAllData(),
                skull.getPersistentDataContainer().serializeToBytes(), visual.serializeAsBytes());
        byte[] padExtra;
        var nonCargo = new java.io.ByteArrayOutputStream();
        var padItems = new ArrayList<Map<String, Object>>();
        try (var out = new java.io.DataOutputStream(nonCargo)) {
            out.writeInt(0x47465031);
            out.writeInt(18);
            for (int i = 36; i < 54; i++) {
                ItemStack item = menu.getItemInSlot(i);
                padItems.add(stack(item));
                byte[] nativeBytes = item == null || item.getType().isAir() ? new byte[0] : item.serializeAsBytes();
                out.writeInt(i);
                out.writeInt(nativeBytes.length);
                out.write(nativeBytes);
            }
        }
        padExtra = nonCargo.toByteArray();
        byte[] padPdc = pad.getState() instanceof org.bukkit.block.TileState tile
                ? tile.getPersistentDataContainer().serializeToBytes() : new byte[0];
        verifyBlockImage((byte[]) image.getClass().getMethod("pad").invoke(image), pad,
                controller.getBlockData(pad.getLocation()).getSfId(),
                controller.getBlockData(pad.getLocation()).getAllData(), padPdc, padExtra);
        Chest nativeChest = (Chest) destination.getState();
        ItemStack chestImage = new ItemStack(nativeChest.getType());
        BlockStateMeta chestMeta = (BlockStateMeta) chestImage.getItemMeta();
        chestMeta.setBlockState(nativeChest);
        if (!chestImage.setItemMeta(chestMeta)) throw new AssertionError("Native fixture chest image rejected");
        byte[] chestBytes = chestImage.serializeAsBytes();
        Chest detached = (Chest) ((BlockStateMeta) ItemStack.deserializeBytes(chestBytes).getItemMeta()).getBlockState();
        if (!nativeChest.isLocked() || !detached.isLocked()
                || !java.util.Objects.equals(nativeChest.customName(), detached.customName())
                || !Arrays.equals(nativeChest.getPersistentDataContainer().serializeToBytes(),
                        detached.getPersistentDataContainer().serializeToBytes())) {
            throw new AssertionError("Native chest lock/name/PDC image differs");
        }
        verifyBlockImage((byte[]) image.getClass().getMethod("landing").invoke(image), destination, "", Map.of(),
                nativeChest.getPersistentDataContainer().serializeToBytes(), chestBytes);
        List<?> cargo = (List<?>) image.getClass().getMethod("cargo").invoke(image);
        if (cargo.size() != 36) throw new AssertionError("Missing physical cargo slots");
        for (int i = 0; i < 36; i++) verifyRecoverySlot(cargo.get(i), i, menu.getItemInSlot(i));
        List<?> before = (List<?>) image.getClass().getMethod("before").invoke(image);
        List<?> after = (List<?>) image.getClass().getMethod("after").invoke(image);
        if (before.size() != inventory.getSize() || after.size() != before.size())
            throw new AssertionError("Missing destination slots");
        Inventory staging = Bukkit.createInventory(null, inventory.getSize());
        staging.setMaxStackSize(inventory.getMaxStackSize());
        for (int i = 0; i < before.size(); i++) {
            ItemStack current = inventory.getItem(i);
            verifyRecoverySlot(before.get(i), i, current);
            staging.setItem(i, current == null ? null : current.clone());
        }
        List<ItemStack> overflow = new ArrayList<>();
        for (ItemStack expected : expectedDelivery) {
            staging.addItem(expected.clone()).values().forEach(item -> overflow.add(item.clone()));
        }
        for (int i = 0; i < after.size(); i++) verifyRecoverySlot(after.get(i), i, staging.getItem(i));
        List<?> actualOverflow = (List<?>) image.getClass().getMethod("overflow").invoke(image);
        if (actualOverflow.size() != overflow.size()) throw new AssertionError("Recovery overflow count differs");
        for (int i = 0; i < overflow.size(); i++) {
            if (!Arrays.equals((byte[]) actualOverflow.get(i), overflow.get(i).serializeAsBytes()))
                throw new AssertionError("Recovery overflow bytes differ");
        }
        if (!Arrays.equals(bytes, (byte[]) capture.invoke(null, rocket, destination, inventory, retained)))
            throw new AssertionError("Repeated read-only recovery capture changed");
        // Use a disposable journal in the probe data folder, not the live addon directory.
        Class<?> journalType = loader.loadClass("io.github.addoncommunity.galactifun.core.managers.RocketRecoveryJournal");
        Class<?> siteType = loader.loadClass(journalType.getName() + "$Site");
        Class<?> receiptType = loader.loadClass(journalType.getName() + "$Receipt");
        var siteConstructor = siteType.getConstructor(UUID.class, int.class, int.class, int.class);
        Object sourceSite = siteConstructor.newInstance(rocket.getWorld().getUID(), rocket.getX(), rocket.getY(), rocket.getZ());
        Object destinationSite = siteConstructor.newInstance(destination.getWorld().getUID(), destination.getX(), destination.getY(), destination.getZ());
        UUID attemptId = UUID.randomUUID();
        Object receipt = receiptType.getConstructor(siteType, siteType, UUID.class, byte[].class)
                .newInstance(sourceSite, destinationSite, attemptId, bytes);
        Path directory = getDataFolder().toPath().resolve("native-recovery-evidence");
        Files.createDirectories(directory.getParent());
        Object journal = journalType.getConstructor(Path.class).newInstance(directory);
        var prepare = journalType.getMethod("prepare", receiptType);
        var hasPending = journalType.getMethod("hasPending", siteType);
        if ((boolean) hasPending.invoke(journal, sourceSite)) throw new AssertionError("Unexpected fixture reservation");
        // A valid captured native image must not be admitted with a different outer destination.
        Object differentTarget = siteConstructor.newInstance(destination.getWorld().getUID(),
                destination.getX() + 1, destination.getY(), destination.getZ());
        Object inconsistent = receiptType.getConstructor(siteType, siteType, UUID.class, byte[].class)
                .newInstance(sourceSite, differentTarget, UUID.randomUUID(), bytes);
        Map<String, String> beforeWrongSite = journalDigests(directory);
        expectJournalIoFailure(prepare, journal, inconsistent);
        if ((boolean) hasPending.invoke(journal, sourceSite)
                || !beforeWrongSite.equals(journalDigests(directory))) {
            throw new AssertionError("Mismatched native site mutated journal");
        }
        prepare.invoke(journal, receipt);
        Object reopened = journalType.getConstructor(Path.class).newInstance(directory);
        Object read = journalType.getMethod("readPending", siteType).invoke(reopened, sourceSite);
        if (!(boolean) hasPending.invoke(reopened, sourceSite)
                || !Arrays.equals(bytes, (byte[]) receiptType.getMethod("image").invoke(read))
                || !sourceSite.equals(receiptType.getMethod("source").invoke(read))
                || !destinationSite.equals(receiptType.getMethod("destination").invoke(read))
                || !attemptId.equals(receiptType.getMethod("attempt").invoke(read))) {
            throw new AssertionError("Reopened native journal differs");
        }
        Path pending = directory.resolve(rocket.getWorld().getUID() + "_" + rocket.getX() + "_" + rocket.getY() + "_" + rocket.getZ() + ".pending");
        byte[] record = Files.readAllBytes(pending);
        try {
            prepare.invoke(reopened, receipt);
            throw new AssertionError("Duplicate native journal admission succeeded");
        } catch (java.lang.reflect.InvocationTargetException rejected) {
            if (!(rejected.getCause() instanceof java.nio.file.FileAlreadyExistsException)) throw rejected;
        }
        if (!Arrays.equals(record, Files.readAllBytes(pending))) throw new AssertionError("Duplicate admission rewrote receipt");
        // Exercise the journal against separate native items before the actual finishLaunch
        // fault cases. This is disposable evidence, not a production transaction or save proof.
        var intentWriter = journalType.getMethod("recordOverflowIntent", receiptType, int.class,
                UUID.class, UUID.class, byte[].class);
        var admissionWriter = journalType.getMethod("recordOverflowAdmission", receiptType, int.class,
                UUID.class, UUID.class, byte[].class);
        var observed = new ArrayList<Map<String, Object>>();
        World nativeWorld = destination.getWorld();
        for (int i = 0; i < 2; i++) {
            final int overflowIndex = i;
            final boolean cancel = i == 1;
            ItemStack planned = overflow.get(i);
            UUID[] entityId = {null};
            ItemSpawnEvent[] eventSeen = {null};
            Listener guard = new Listener() {
                @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = false)
                public void onSpawn(ItemSpawnEvent event) {
                    if (event.getEntity().getUniqueId().equals(entityId[0])) {
                        if (eventSeen[0] != null) throw new AssertionError("Duplicate journal spawn event");
                        eventSeen[0] = event;
                        if (cancel) event.setCancelled(true);
                    }
                }
            };
            Bukkit.getPluginManager().registerEvents(guard, this);
            Item nativeItem = null;
            try {
                nativeItem = nativeWorld.dropItem(destination.getLocation().add(0.5, 2, 0.5), planned.clone(), item -> {
                    if (entityId[0] != null || item.isValid()) throw new AssertionError("Expected pre-admission callback");
                    entityId[0] = item.getUniqueId();
                    try {
                        intentWriter.invoke(reopened, receipt, overflowIndex, nativeWorld.getUID(),
                                entityId[0], item.getItemStack().serializeAsBytes());
                    } catch (ReflectiveOperationException failure) {
                        throw new IllegalStateException("Could not force native overflow intent", failure);
                    }
                });
                if (eventSeen[0] == null || !nativeItem.getUniqueId().equals(entityId[0])
                        || eventSeen[0].isCancelled() != cancel) throw new AssertionError("Native journal event differs");
                if (!cancel) {
                    if (!nativeItem.isValid() || nativeItem.isDead() || nativeWorld.getEntity(entityId[0]) != nativeItem
                            || !Arrays.equals(planned.serializeAsBytes(), nativeItem.getItemStack().serializeAsBytes())) {
                        throw new AssertionError("Native journal admission differs");
                    }
                    admissionWriter.invoke(reopened, receipt, overflowIndex, nativeWorld.getUID(),
                            entityId[0], nativeItem.getItemStack().serializeAsBytes());
                } else if (nativeItem.isValid() || nativeWorld.getEntity(entityId[0]) != null) {
                    throw new AssertionError("Canceled journal overflow was admitted");
                }
                observed.add(Map.of("index", i, "world", nativeWorld.getUID().toString(),
                        "entity", entityId[0].toString(), "admitted", !cancel));
            } finally {
                HandlerList.unregisterAll(guard);
                if (nativeItem != null && nativeItem.isValid()) nativeItem.remove();
            }
            if (nativeWorld.getEntity(entityId[0]) != null) throw new AssertionError("Disposable journal entity remains");
        }
        Object overflowReopened = journalType.getConstructor(Path.class).newInstance(directory);
        List<?> evidence = (List<?>) journalType.getMethod("readOverflowEvidence", receiptType).invoke(overflowReopened, receipt);
        if (evidence.size() != observed.size()) throw new AssertionError("Reopened overflow record count differs");
        for (int i = 0; i < evidence.size(); i++) {
            Object item = evidence.get(i);
            var type = item.getClass();
            if (!type.getMethod("index").invoke(item).equals(i)
                    || !type.getMethod("world").invoke(item).toString().equals(observed.get(i).get("world"))
                    || !type.getMethod("entity").invoke(item).toString().equals(observed.get(i).get("entity"))
                    || !type.getMethod("admitted").invoke(item).equals(observed.get(i).get("admitted"))) {
                throw new AssertionError("Reopened overflow identity differs");
            }
        }
        journalType.getMethod("inspectPending").invoke(overflowReopened);
        if (!(boolean) hasPending.invoke(overflowReopened, sourceSite))
            throw new AssertionError("Overflow evidence unlocked source");
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("overflowEvidence", observed);
        result.put("bytes", bytes.length);
        result.put("cargoSlots", cargo.size());
        result.put("landingSlots", before.size());
        result.put("overflow", overflow.size());
        result.put("verified", true);
        result.put("sha256", java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)));
        result.put("journalFile", pending.getFileName().toString());
        result.put("journalSha256", java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(record)));
        result.put("attempt", attemptId.toString());
        result.put("journalReopened", true);
        result.put("padNonCargo", padItems);
        result.put("padPdc", Base64.getEncoder().encodeToString(padPdc));
        result.put("landingPdc", Base64.getEncoder().encodeToString(nativeChest.getPersistentDataContainer().serializeToBytes()));
        result.put("landingStateItem", Base64.getEncoder().encodeToString(chestBytes));
        return result;
    }

    private static void verifyRecoverySlot(Object slot, int index, ItemStack expected) throws Exception {
        byte[] bytes = expected == null || expected.getType().isAir() ? new byte[0] : expected.serializeAsBytes();
        if (!slot.getClass().getMethod("index").invoke(slot).equals(index)
                || !Arrays.equals(bytes, (byte[]) slot.getClass().getMethod("item").invoke(slot))) {
            throw new AssertionError("Recovery slot differs: " + index);
        }
    }

    private static void verifyBlockImage(byte[] bytes, Block block, String id, Map<String, String> data,
                                         byte[] pdc, byte[] extra) throws Exception {
        try (var in = new java.io.DataInputStream(new java.io.ByteArrayInputStream(bytes))) {
            UUID world = block.getWorld().getUID();
            if (in.readInt() != 0x47464232 || in.readLong() != world.getMostSignificantBits()
                    || in.readLong() != world.getLeastSignificantBits() || in.readInt() != block.getX()
                    || in.readInt() != block.getY() || in.readInt() != block.getZ()
                    || !new String(readImageBytes(in), StandardCharsets.UTF_8).equals(block.getBlockData().getAsString())
                    || !new String(readImageBytes(in), StandardCharsets.UTF_8).equals(id)
                    || in.readInt() != data.size()) throw new AssertionError("Recovery block identity differs");
            for (var entry : new java.util.TreeMap<>(data).entrySet()) {
                if (!new String(readImageBytes(in), StandardCharsets.UTF_8).equals(entry.getKey())
                        || !new String(readImageBytes(in), StandardCharsets.UTF_8).equals(entry.getValue()))
                    throw new AssertionError("Recovery SF data differs");
            }
            if (!Arrays.equals(readImageBytes(in), pdc) || !Arrays.equals(readImageBytes(in), extra)
                    || in.available() != 0) throw new AssertionError("Recovery block metadata differs");
        }
    }

    private static byte[] readImageBytes(java.io.DataInputStream in) throws java.io.IOException {
        int length = in.readInt();
        if (length < 0 || length > in.available()) throw new java.io.IOException("Invalid native image length");
        return in.readNBytes(length);
    }

    private Block sourceWrapper(Block source, String name) {
        if (!List.of("source_before", "source_after", "source_data_after").contains(name)) return source;
        return (Block) Proxy.newProxyInstance(Block.class.getClassLoader(), new Class<?>[] {Block.class}, (proxy, method, arguments) -> {
            if (method.getName().equals("setType") && arguments[0] == Material.AIR && sourceWrites++ == 0) {
                if (!name.equals("source_before")) method.invoke(source, arguments);
                if (name.equals("source_data_after")) Slimefun.getDatabaseManager().getBlockDataController().removeBlock(source.getLocation());
                throw new IllegalStateException("native fixture: source writer " + name);
            }
            try { return method.invoke(source, arguments); }
            catch (java.lang.reflect.InvocationTargetException failure) { throw failure.getCause(); }
        });
    }

    private Block destinationWrapper(Block destination, World nativeWorld, String name) {
        World writer = (World) Proxy.newProxyInstance(World.class.getClassLoader(), new Class<?>[] {World.class}, (proxy, method, arguments) -> {
            if (method.getName().equals("dropItemNaturally")) {
                writerCalls++;
                if ((name.equals("late_cancel") || name.equals("late_uncancel")) && lateListener == null) {
                    lateListener = new Listener() {};
                    Bukkit.getPluginManager().registerEvent(ItemSpawnEvent.class, lateListener, EventPriority.MONITOR,
                            (listener, event) -> {
                                ItemSpawnEvent spawn = (ItemSpawnEvent) event;
                                String marker = spawn.getEntity().getItemStack().getItemMeta().getPersistentDataContainer().get(key("case"), PersistentDataType.STRING);
                                if (name.equals(marker) && spawnCount == 1) spawn.setCancelled(name.equals("late_cancel"));
                            }, this, false);
                }
                if (writerCalls == 2 && name.equals("writer_before")) throw new IllegalStateException("native fixture: overflow writer before spawn");
                Object result;
                try { result = method.invoke(nativeWorld, arguments); }
                catch (java.lang.reflect.InvocationTargetException failure) { throw failure.getCause(); }
                if (writerCalls == 2 && name.equals("writer_after")) throw new IllegalStateException("native fixture: overflow writer after spawn");
                return writerCalls == 2 && name.equals("returned_foreign") ? foreignControl : result;
            }
            try { return method.invoke(nativeWorld, arguments); }
            catch (java.lang.reflect.InvocationTargetException failure) { throw failure.getCause(); }
        });
        return (Block) Proxy.newProxyInstance(Block.class.getClassLoader(), new Class<?>[] {Block.class}, (proxy, method, arguments) -> {
            if (method.getName().equals("getWorld")) return writer;
            if (method.getName().equals("getLocation") && (arguments == null || arguments.length == 0)) {
                Location location = destination.getLocation();
                location.setWorld(writer);
                return location;
            }
            try { return method.invoke(destination, arguments); }
            catch (java.lang.reflect.InvocationTargetException failure) { throw failure.getCause(); }
        });
    }

    private Player actor(UUID id, World world, Location location) {
        return (Player) Proxy.newProxyInstance(Player.class.getClassLoader(), new Class<?>[] {Player.class}, (proxy, method, arguments) -> {
            return switch (method.getName()) {
                case "getUniqueId" -> id;
                case "getName" -> "OverflowProbe";
                case "getWorld" -> world;
                case "getLocation" -> location.clone();
                case "getServer" -> Bukkit.getServer();
                case "isOnline", "isOp", "hasPermission", "isPermissionSet" -> true;
                case "toString" -> "SyntheticOverflowActor[" + id + "]";
                case "hashCode" -> id.hashCode();
                case "equals" -> proxy == arguments[0];
                default -> {
                    if (method.getReturnType() == void.class) yield null;
                    throw new UnsupportedOperationException("Synthetic actor does not implement " + method);
                }
            };
        });
    }

    private static Map<String, Object> stack(ItemStack item) {
        if (item == null || item.getType().isAir() || item.getAmount() == 0) return null;
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("type", item.getType().name());
        row.put("amount", item.getAmount());
        row.put("bytes", Base64.getEncoder().encodeToString(item.serializeAsBytes()));
        row.put("unitBytes", Base64.getEncoder().encodeToString(item.asQuantity(1).serializeAsBytes()));
        return row;
    }

    private static Map<String, Object> profile(Skull skull) {
        if (skull.getProfile() == null) return null;
        ItemStack image = new ItemStack(Material.PLAYER_HEAD);
        image.setData(DataComponentTypes.PROFILE, skull.getProfile());
        return stack(image);
    }

    private static List<Map<String, Object>> stacks(ItemStack[] values) {
        return Arrays.stream(values).map(NativeRocketOverflowProbe::stack).toList();
    }

    private static Map<String, Object> entity(Item item) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("uuid", item.getUniqueId().toString());
        row.put("valid", item.isValid());
        row.put("dead", item.isDead());
        row.put("world", item.getWorld().getUID().toString());
        row.put("x", item.getLocation().getX());
        row.put("y", item.getLocation().getY());
        row.put("z", item.getLocation().getZ());
        row.put("stack", stack(item.getItemStack()));
        return row;
    }

    private static Map<String, Object> binary(Plugin plugin) throws Exception {
        Path path = Path.of(plugin.getClass().getProtectionDomain().getCodeSource().getLocation().toURI());
        return Map.of("name", plugin.getName(), "version", plugin.getPluginMeta().getVersion(), "path", path.toString(),
                "sha256", java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(path))));
    }

    private void write(String name, Object value) throws Exception {
        getDataFolder().mkdirs();
        Files.writeString(getDataFolder().toPath().resolve(name), new GsonBuilder().serializeNulls().setPrettyPrinting().create().toJson(value) + "\n");
    }
}
