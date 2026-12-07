package test.galactifun;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.inventory.ItemStack;
import org.bukkit.persistence.PersistentDataType;
import net.kyori.adventure.text.Component;
import io.github.thebusybiscuit.slimefun4.api.items.ItemGroup;
import io.github.thebusybiscuit.slimefun4.api.items.SlimefunItem;
import io.github.thebusybiscuit.slimefun4.api.items.SlimefunItemStack;
import io.github.thebusybiscuit.slimefun4.api.items.virtual.VirtualItemHandler;
import io.github.thebusybiscuit.slimefun4.api.recipes.RecipeType;
import io.github.thebusybiscuit.slimefun4.implementation.Slimefun;
import java.util.logging.Level;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Particle;
import org.bukkit.World;
import org.bukkit.entity.Mob;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;

/** Runs only in disposable Paper integration testing. Never ship in the addon JAR. */
public final class NativeAlienProbe extends JavaPlugin {

    private static final String READINESS_ID = "TEST_GALACTIFUN_MENU_READINESS";
    private final java.util.concurrent.CountDownLatch releaseMenuConstruction = new java.util.concurrent.CountDownLatch(1);
    private volatile boolean menuConstructionEntered;
    private boolean menuWindowObserved;
    private final List<com.xzavier0722.mc.plugin.slimefun4.storage.controller.SlimefunBlockData> restartPads = new java.util.ArrayList<>();
    private com.xzavier0722.mc.plugin.slimefun4.storage.controller.SlimefunBlockData readinessData;

    @Override
    public void onEnable() {
        // Only this disposable fixture uses the delayed preset. No addon preset is replaced.
        var fixture = new SlimefunItem(
                new ItemGroup(new NamespacedKey(this, "menu_readiness"), new ItemStack(Material.BOOK)),
                new SlimefunItemStack(READINESS_ID, Material.DISPENSER, "Native menu readiness"),
                RecipeType.ENHANCED_CRAFTING_TABLE, new ItemStack[9]);
        Slimefun.getRegistry().getSlimefunItemIds().put(READINESS_ID, fixture);
        new me.mrCookieSlime.Slimefun.api.inventory.BlockMenuPreset(READINESS_ID, "Native menu readiness") {
            @Override public void init() { setSize(54); }
            @Override public boolean canOpen(Block block, org.bukkit.entity.Player player) { return false; }
            @Override public int[] getSlotsAccessedByItemTransport(
                    me.mrCookieSlime.Slimefun.api.item_transport.ItemTransportFlow flow) { return new int[0]; }
            @Override public void newInstance(me.mrCookieSlime.Slimefun.api.inventory.BlockMenu menu, Location location) {
                if (Integer.getInteger("galactifun.probe.cycle", 0) != 2) return;
                if (Bukkit.isPrimaryThread()) throw new AssertionError("Readiness control must load asynchronously");
                menuConstructionEntered = true;
                try {
                    if (!releaseMenuConstruction.await(10, java.util.concurrent.TimeUnit.SECONDS))
                        throw new AssertionError("Readiness control was not released within its bound");
                } catch (InterruptedException failure) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("Readiness control interrupted", failure);
                }
            }
        };
        Bukkit.getScheduler().runTaskLater(this, this::prepareRestartMenus, 40L);
    }

    private void prepareRestartMenus() {
        try {
            World world = Bukkit.getWorlds().get(0);
            var controller = Slimefun.getDatabaseManager().getBlockDataController();
            int y = Math.max(world.getMinHeight() + 8, 64);
            Location control = new Location(world, 1024, y, 32);
            control.getChunk().addPluginChunkTicket(this);
            controller.getChunkData(control.getChunk());
            if (Integer.getInteger("galactifun.probe.cycle", 0) == 1) {
                control.getBlock().setType(Material.DISPENSER, false);
                var data = controller.createBlock(control, READINESS_ID);
                data.getBlockMenu().replaceExistingItem(49, new ItemStack(Material.LAVA_BUCKET));
                getLogger().info("NATIVE_RESTART_MENU_CONTROL_SEEDED");
                verify();
                return;
            }
            readinessData = controller.getBlockData(control);
            if (readinessData == null || !READINESS_ID.equals(readinessData.getSfId()))
                throw new AssertionError("Saved readiness control is missing");
            controller.loadBlockDataAsync(readinessData, null);
            for (int i = 0; i < 15; i++) {
                Location location = i < 5 ? new Location(world, 32 + 16 * i, y, 32)
                        : new Location(world, 512 + 16 * (i - 5), y, 64);
                location.getChunk().addPluginChunkTicket(this);
                controller.getChunkData(location.getChunk());
                var data = controller.getBlockData(location);
                if (data == null || !"LAUNCH_PAD_CORE".equals(data.getSfId()))
                    throw new AssertionError("Saved restart pad is missing: " + location);
                restartPads.add(data);
                controller.loadBlockDataAsync(data, null);
            }
            awaitRestartMenus(0);
        } catch (Throwable failure) {
            failRestartMenus(failure);
        }
    }

    private void awaitRestartMenus(int ticks) {
        try {
            if (menuConstructionEntered && !menuWindowObserved) {
                if (!readinessData.isDataLoaded() || readinessData.getBlockMenu() != null)
                    throw new AssertionError("Native loader readiness window was not reproduced");
                menuWindowObserved = true;
                getLogger().info("NATIVE_RESTART_MENU_WINDOW dataLoaded=true menuPresent=false");
                releaseMenuConstruction.countDown();
            }
            boolean ready = menuWindowObserved && readinessData.isDataLoaded() && readinessData.getBlockMenu() != null
                    && restartPads.stream().allMatch(data -> data.isDataLoaded() && data.getBlockMenu() != null);
            if (!ready) {
                if (ticks >= 100) throw new AssertionError("Restart menus unavailable after 100 ticks"
                        + " controlEntered=" + menuConstructionEntered + " controlLoaded=" + readinessData.isDataLoaded()
                        + " controlMenu=" + (readinessData.getBlockMenu() != null)
                        + " pendingPads=" + restartPads.stream().filter(data -> !data.isDataLoaded() || data.getBlockMenu() == null)
                                .map(data -> data.getLocation() + ":loaded=" + data.isDataLoaded()).toList());
                Bukkit.getScheduler().runTaskLater(this, () -> awaitRestartMenus(ticks + 1), 1L);
                return;
            }
            ItemStack fuel = readinessData.getBlockMenu().getItemInSlot(49);
            if (!exact(new ItemStack(Material.LAVA_BUCKET), fuel))
                throw new AssertionError("Readiness control restored different fuel: " + itemReceipt(fuel));
            getLogger().info("NATIVE_RESTART_MENUS_READY pads=15 controlledWindowObserved=true fuel=" + itemReceipt(fuel));
            verify();
        } catch (Throwable failure) {
            failRestartMenus(failure);
        }
    }

    private void failRestartMenus(Throwable failure) {
        releaseMenuConstruction.countDown();
        getLogger().log(Level.SEVERE, "NATIVE_RESTART_MENU_READINESS_FAIL", failure);
    }

    @Override
    public void onDisable() {
        releaseMenuConstruction.countDown();
    }

    private void verify() {
        String stage = "NATIVE_ALIEN_POLICY";
        try {
            Plugin galactifun = Bukkit.getPluginManager().getPlugin("Galactifun");
            if (galactifun == null || !galactifun.isEnabled()) {
                throw new IllegalStateException("Galactifun was not enabled");
            }
            Object manager = galactifun.getClass().getMethod("alienManager").invoke(null);
            Method find = manager.getClass().getMethod("getAlien", String.class);
            World world = Bukkit.getWorlds().get(0);

            verifyAlien(find.invoke(manager, "MARTIAN"), world, true);
            verifyAlien(find.invoke(manager, "TITAN_KING"), world, false);
            getLogger().info("NATIVE_ALIEN_POLICY_PASS");
            stage = "NATIVE_PARTICLE_OVERLOADS";
            verifyParticleOverloads(world);
            getLogger().info("NATIVE_PARTICLE_OVERLOADS_PASS");
            stage = "NATIVE_LAUNCH_CARGO_CONSERVATION";
            verifyLaunchCargo(galactifun, world);
            getLogger().info("NATIVE_LAUNCH_CARGO_CONSERVATION_PASS");
            stage = "NATIVE_ROCKET_ATTEMPT";
            verifyRocketAttempt(galactifun, world);
            getLogger().info("NATIVE_ROCKET_ATTEMPT_PASS");
            stage = "NATIVE_ROCKET_FUEL_ADMISSION";
            verifyRocketFuelAdmission(galactifun, world);
            getLogger().info("NATIVE_ROCKET_FUEL_ADMISSION_PASS");
            stage = "NATIVE_ROCKET_DESTINATION_TRANSACTION";
            verifyDestinationTransaction(galactifun, world);
            getLogger().info("NATIVE_ROCKET_DESTINATION_TRANSACTION_PASS insertBefore=true insertAfter=true sourceBefore=true sourceAfter=true success=true capacity=true metadataExact=true");
        } catch (Throwable failure) {
            getLogger().log(Level.SEVERE, stage + "_FAIL", failure);
        } finally {
            getLogger().info("NATIVE_PROBE_COMPLETE");
        }
    }


    /** Exercise the actual loaded addon registry without claiming connected-player gameplay. */
    private void verifyRocketAttempt(Plugin galactifun, World world) throws Exception {
        Class<?> registry = galactifun.getClass().getClassLoader()
                .loadClass("io.github.addoncommunity.galactifun.core.managers.RocketLaunchRegistry");
        Class<?> reservation = galactifun.getClass().getClassLoader()
                .loadClass(registry.getName() + "$Reservation");
        var reserve = registry.getMethod("reserveAttempt", String.class, java.util.UUID.class);
        var release = registry.getMethod("releaseAttempt", String.class, reservation);
        var advance = registry.getMethod("advanceAttempt", String.class, reservation);
        var current = registry.getMethod("isCurrentAttempt", String.class, reservation);
        // Use a real registered rocket and actual native block-data flags; no connected player.
        SlimefunItem rocketItem = SlimefunItem.getById("ION_ROCKET");
        Class<?> rocketClass = galactifun.getClass().getClassLoader()
                .loadClass("io.github.addoncommunity.galactifun.api.items.Rocket");
        if (rocketItem == null || !rocketClass.isInstance(rocketItem)) {
            throw new AssertionError("Registered native ion rocket missing");
        }
        Location location = new Location(world, 160, Math.max(world.getMinHeight() + 8, 64),
                32 + 32 * Integer.getInteger("galactifun.probe.cycle", 0));
        var chunk = location.getChunk();
        chunk.addPluginChunkTicket(this);
        var controller = Slimefun.getDatabaseManager().getBlockDataController();
        controller.getChunkData(chunk);
        Block block = location.getBlock();
        block.setType(rocketItem.getItem().getType(), false);
        var data = controller.createBlock(location, rocketItem.getId());
        if (!data.isDataLoaded()) throw new AssertionError("Native rocket block data not loaded");
        data.setData("isLaunching", "true");
        data.setData("launchState", "RESERVED");
        data.setData("fuel", "7");
        String key = world.getUID() + ":" + block.getX() + ":" + block.getY() + ":" + block.getZ();
        var releaseLaunch = rocketClass.getDeclaredMethod("releaseLaunch", Block.class, reservation);
        releaseLaunch.setAccessible(true);
        java.util.UUID owner = java.util.UUID.randomUUID();
        Object old = ((java.util.Optional<?>) reserve.invoke(null, key, owner)).orElseThrow();
        if (!Boolean.TRUE.equals(release.invoke(null, key, old))) throw new AssertionError("Initial release failed");
        Object next = ((java.util.Optional<?>) reserve.invoke(null, key, owner)).orElseThrow();
        if (Boolean.TRUE.equals(releaseLaunch.invoke(null, block, old))
                || ((java.util.Optional<?>) advance.invoke(null, key, old)).isPresent()
                || !Boolean.TRUE.equals(current.invoke(null, key, next))
                || !"true".equals(data.getData("isLaunching"))
                || !"RESERVED".equals(data.getData("launchState"))) {
            throw new AssertionError("Stale same-player callback changed new reservation");
        }
        Object launching = ((java.util.Optional<?>) advance.invoke(null, key, next)).orElseThrow();
        data.setData("launchState", "LAUNCHING");
        if (Boolean.TRUE.equals(releaseLaunch.invoke(null, block, next))
                || ((java.util.Optional<?>) advance.invoke(null, key, next)).isPresent()
                || !Boolean.TRUE.equals(current.invoke(null, key, launching))
                || !"true".equals(data.getData("isLaunching"))
                || !"LAUNCHING".equals(data.getData("launchState"))) {
            throw new AssertionError("Stale timeout changed active launch");
        }
        if (!Boolean.TRUE.equals(releaseLaunch.invoke(null, block, launching))
                || !"false".equals(data.getData("isLaunching"))
                || !"READY".equals(data.getData("launchState"))
                || !"7".equals(data.getData("fuel"))) {
            throw new AssertionError("Exact attempt did not release cleanly without touching fuel");
        }
    }

    /**
     * Characterize a real pad ticker admission between a GUI tank read and reservation.
     * No fake player, no destination delivery or claim that a full launch was reproduced.
     */
    private void verifyRocketFuelAdmission(Plugin galactifun, World world) throws Exception {
        var controller = Slimefun.getDatabaseManager().getBlockDataController();
        var padItem = SlimefunItem.getById("LAUNCH_PAD_CORE");
        var rocketItem = SlimefunItem.getById("ION_ROCKET");
        var fuelItem = SlimefunItem.getById("ATMOSPHERIC_GAS_ARGON");
        if (padItem == null || rocketItem == null || fuelItem == null) {
            throw new AssertionError("Native pad, rocket or argon registration missing");
        }
        int cycle = Integer.getInteger("galactifun.probe.cycle", 0);
        Location location = new Location(world, 224, Math.max(world.getMinHeight() + 8, 64), 32 + cycle * 32);
        var chunk = location.getChunk();
        chunk.addPluginChunkTicket(this);
        controller.getChunkData(chunk);
        Block pad = location.getBlock();
        Block rocket = pad.getRelative(BlockFace.UP);
        pad.setType(padItem.getItem().getType(), false);
        rocket.setType(rocketItem.getItem().getType(), false);
        var padData = controller.createBlock(pad.getLocation(), padItem.getId());
        var rocketData = controller.createBlock(rocket.getLocation(), rocketItem.getId());
        var menu = padData.getBlockMenu();
        if (!padData.isDataLoaded() || !rocketData.isDataLoaded() || menu == null) {
            throw new AssertionError("Native fuel fixture data not loaded");
        }
        rocketData.setData("fuel", "7");
        rocketData.setData("fuelType", fuelItem.getId());
        rocketData.setData("isLaunching", "false");
        rocketData.setData("launchState", "READY");
        ItemStack source = fuelItem.getItem().clone();
        source.setAmount(3);
        menu.replaceExistingItem(49, source.clone());
        int guiFuel = Integer.parseInt(rocketData.getData("fuel"));
        var tick = padItem.getClass().getDeclaredMethod("tick", Block.class,
                me.mrCookieSlime.Slimefun.api.inventory.BlockMenu.class);
        tick.setAccessible(true);
        tick.invoke(padItem, pad, menu);
        ItemStack expectedRemainder = source.clone();
        expectedRemainder.setAmount(2);
        int selectedFuel = Integer.parseInt(rocketData.getData("fuel"));
        if (guiFuel != 7 || selectedFuel != 8 || !fuelItem.getId().equals(rocketData.getData("fuelType"))
                || !exact(expectedRemainder, menu.getItemInSlot(49))) {
            throw new AssertionError("Real pad ticker did not conserve the admitted fuel");
        }
        // The GUI read is deliberately stale; the real reservation planner must use the live tank.
        Class<?> registry = galactifun.getClass().getClassLoader()
                .loadClass("io.github.addoncommunity.galactifun.core.managers.RocketLaunchRegistry");
        Class<?> reservation = galactifun.getClass().getClassLoader()
                .loadClass(registry.getName() + "$Reservation");
        String key = world.getUID() + ":" + rocket.getX() + ":" + rocket.getY() + ":" + rocket.getZ();
        var reserve = registry.getMethod("reserveAttempt", String.class, java.util.UUID.class);
        var release = registry.getMethod("releaseAttempt", String.class, reservation);
        Object attempt = ((java.util.Optional<?>) reserve.invoke(null, key, java.util.UUID.randomUUID())).orElseThrow();
        try {
            tick.invoke(padItem, pad, menu);
            if (!"8".equals(rocketData.getData("fuel")) || !exact(expectedRemainder, menu.getItemInSlot(49))) {
                throw new AssertionError("Locked pad ticker admitted or removed fuel");
            }
            Class<?> rocketClass = galactifun.getClass().getClassLoader()
                    .loadClass("io.github.addoncommunity.galactifun.api.items.Rocket");
            var planner = rocketClass.getDeclaredMethod("readReservedFuel", Block.class, reservation, double.class);
            planner.setAccessible(true);
            double unit = (double) rocketClass.getMethod("maxDistanceFor", int.class, String.class)
                    .invoke(rocketItem, 1, fuelItem.getId());
            Object plan = ((java.util.Optional<?>) planner.invoke(rocketItem, rocket, attempt, unit * 2.5)).orElseThrow();
            var remaining = plan.getClass().getDeclaredMethod("remaining");
            remaining.setAccessible(true);
            var matches = rocketClass.getDeclaredMethod("matchesReservedFuel", Block.class, reservation, plan.getClass());
            matches.setAccessible(true);
            if (!Integer.valueOf(5).equals(remaining.invoke(plan))
                    || !Boolean.TRUE.equals(matches.invoke(rocketItem, rocket, attempt, plan))) {
                throw new AssertionError("Production planner lost the fuel admitted after the GUI read");
            }
            if (!((java.util.Optional<?>) planner.invoke(rocketItem, rocket, attempt, unit * 8.5)).isEmpty()) {
                throw new AssertionError("Production planner accepted a destination beyond live fuel range");
            }
            rocketData.setData("fuel", "9");
            try {
                if (!Boolean.FALSE.equals(matches.invoke(rocketItem, rocket, attempt, plan))) {
                    throw new AssertionError("Production launch guard accepted a changed tank");
                }
            } finally {
                rocketData.setData("fuel", "8");
            }
            if (!exact(expectedRemainder, menu.getItemInSlot(49))) {
                throw new AssertionError("Fuel planning mutated physical source stack");
            }

            // Exercise the production landing-inventory resolver on an actual placed chest,
            // a replaced destination and a fault-injected native block-state lookup.
            // This is not a connected-player finishLaunch invocation.
            ItemStack cargo = new ItemStack(Material.DIAMOND, 13);
            cargo.editMeta(meta -> meta.getPersistentDataContainer().set(
                    new NamespacedKey(this, "preflight_cargo"), PersistentDataType.LONG, 9007199254741111L));
            menu.replaceExistingItem(0, cargo.clone());
            Block landing = pad.getRelative(BlockFace.EAST, 4);
            landing.setType(Material.CHEST, false);
            var landingInventory = ((org.bukkit.block.Chest) landing.getState()).getBlockInventory();
            ItemStack foreign = new ItemStack(Material.EMERALD, 11);
            landingInventory.setItem(3, foreign.clone());
            var resolve = rocketClass.getDeclaredMethod("resolveLandingInventory", Block.class);
            resolve.setAccessible(true);
            var resolved = (java.util.Optional<?>) resolve.invoke(null, landing);
            if (resolved.isEmpty() || !exact(foreign,
                    ((org.bukkit.inventory.Inventory) resolved.orElseThrow()).getItem(3))) {
                throw new AssertionError("Preflight did not resolve actual placed landing inventory");
            }
            AtomicInteger injected = new AtomicInteger();
            Block failing = (Block) java.lang.reflect.Proxy.newProxyInstance(
                    Block.class.getClassLoader(), new Class<?>[] {Block.class}, (proxy, method, args) -> {
                        if (method.getName().equals("getState")) {
                            injected.incrementAndGet();
                            throw new IllegalStateException("native fixture: landing state unavailable");
                        }
                        return method.invoke(landing, args);
                    });
            if (!((java.util.Optional<?>) resolve.invoke(null, failing)).isEmpty() || injected.get() != 1
                    || !exact(foreign, landingInventory.getItem(3))) {
                throw new AssertionError("Preflight did not fail closed on injected lookup error");
            }
            // Remove only the disposable fixture's own sentinel before replacing its chest.
            landingInventory.clear(3);
            landing.setType(Material.STONE, false);
            if (!((java.util.Optional<?>) resolve.invoke(null, landing)).isEmpty()
                    || !exact(cargo, menu.getItemInSlot(0))
                    || !exact(expectedRemainder, menu.getItemInSlot(49))
                    || !"8".equals(rocketData.getData("fuel"))
                    || rocket.getType() != rocketItem.getItem().getType()) {
                throw new AssertionError("Landing preflight changed source cargo/fuel/rocket or accepted replacement");
            }
            getLogger().info("NATIVE_ROCKET_DESTINATION_PREFLIGHT_PASS actualChest=true injectedRejected=true replacedRejected=true sourceExact=true foreignExact=true");
        } finally {
            if (!Boolean.TRUE.equals(release.invoke(null, key, attempt))) {
                throw new AssertionError("Fixture reservation did not release");
            }
        }
        getLogger().info("NATIVE_ROCKET_FUEL_SNAPSHOT_WITNESS gui=7 selected=8 sourceBefore=3 sourceAfter=2 lockedStable=true remaining=5 changedRejected=true");
    }

    /** Native physical launch cargo, not a connected-player launch or destination delivery test. */
    private void verifyLaunchCargo(Plugin galactifun, World world) throws Exception {
        var controller = Slimefun.getDatabaseManager().getBlockDataController();
        var pad = SlimefunItem.getById("LAUNCH_PAD_CORE");
        if (pad == null) throw new IllegalStateException("Registered launch pad missing");
        var take = galactifun.getClass().getClassLoader()
                .loadClass("io.github.addoncommunity.galactifun.base.items.LaunchPadCore")
                .getMethod("takeVisibleCargoForLaunch", Block.class);
        NamespacedKey owner = new NamespacedKey(this, "launch_owner");
        NamespacedKey ledger = new NamespacedKey(this, "launch_ledger");
        boolean allPassed = true;
        int cycle = Integer.getInteger("galactifun.probe.cycle", 0);
        if (cycle != 1 && cycle != 2) throw new IllegalStateException("Missing native cycle");
        int index = 0;
        for (String variant : List.of("ordinary", "same_owner_noop", "different_owner_noop",
                "same_owner_partial", "different_owner_partial")) {
            Location location = new Location(world, 32 + 16 * index++, Math.max(world.getMinHeight() + 8, 64), 32);
            if (cycle == 2) {
                var oldChunk = location.getChunk();
                oldChunk.addPluginChunkTicket(this);
                controller.getChunkData(oldChunk);
                var oldData = controller.getBlockData(location);
                if (oldData == null || !pad.getId().equals(oldData.getSfId()))
                    throw new IllegalStateException("Previous launch pad missing after restart: " + variant);
                if (!oldData.isDataLoaded()) controller.loadBlockData(oldData);
                var oldMenu = oldData.getBlockMenu();
                if (!oldData.isDataLoaded() || oldMenu == null)
                    throw new IllegalStateException("Previous launch pad menu unavailable: " + variant);
                for (int slot = 0; slot < 36; slot++) {
                    if (!empty(oldMenu.getItemInSlot(slot)))
                        throw new AssertionError("Cargo reappeared after restart: " + variant + " slot " + slot);
                }
                if (!exact(new ItemStack(Material.LAVA_BUCKET), oldMenu.getItemInSlot(49))
                        || !((List<?>) take.invoke(null, location.getBlock().getRelative(BlockFace.UP))).isEmpty())
                    throw new AssertionError("Restart fuel or repeat delivery changed: " + variant);
                getLogger().info("NATIVE_LAUNCH_CARGO_RESTART_PASS " + variant);
                location.add(0, 0, 32);
            }
            var chunk = location.getChunk();
            chunk.addPluginChunkTicket(this);
            controller.getChunkData(chunk);
            Block block = location.getBlock();
            block.setType(pad.getItem().getType(), false);
            var data = controller.createBlock(block.getLocation(), pad.getId());
            var menu = data.getBlockMenu();
            if (!data.isDataLoaded() || menu == null)
                throw new IllegalStateException("Native launch-pad menu not loaded");
            ItemStack incoming = new ItemStack(Material.DIAMOND, 9);
            incoming.editMeta(meta -> {
                meta.displayName(Component.text("Native launch cargo " + variant));
                meta.getPersistentDataContainer().set(owner, PersistentDataType.STRING, "original-owner");
                meta.getPersistentDataContainer().set(ledger, PersistentDataType.LONG, 9007199254741111L);
            });
            AtomicInteger calls = new AtomicInteger();
            boolean virtual = !variant.equals("ordinary");
            if (virtual) {
                String id = "TEST_GALACTIFUN_CARGO_" + variant.toUpperCase(Locale.ROOT);
                SlimefunItem fixture = new SlimefunItem(
                        new ItemGroup(new NamespacedKey(this, "cargo_" + variant), new ItemStack(Material.BOOK)),
                        new SlimefunItemStack(id, Material.DIAMOND, "Native virtual cargo"),
                        RecipeType.ENHANCED_CRAFTING_TABLE, new ItemStack[9]);
                fixture.addItemHandler(new VirtualItemHandler() {
                    @Override public boolean isVirtualItem(ItemStack item) {
                        return item != null && id.equals(Slimefun.getItemDataService().getItemData(item).orElse(null));
                    }
                    @Override public ItemResult consume(ItemStack item, int amount, boolean replace, ConsumeContext context) {
                        calls.incrementAndGet();
                        ItemStack changed = item.clone();
                        if (variant.endsWith("partial")) changed.setAmount(4);
                        if (variant.startsWith("different")) changed.editMeta(meta ->
                                meta.getPersistentDataContainer().set(owner, PersistentDataType.STRING, "different-owner"));
                        return ItemResult.handled(changed);
                    }
                });
                Slimefun.getRegistry().getSlimefunItemIds().put(id, fixture);
                Slimefun.getItemDataService().setItemData(incoming, id);
                // First prove the actual native core resolves and invokes this virtual handler.
                menu.replaceExistingItem(0, incoming.clone());
                menu.consumeItem(0, incoming.getAmount());
                ItemStack expected = incoming.clone();
                if (variant.endsWith("partial")) expected.setAmount(4);
                if (variant.startsWith("different")) expected.editMeta(meta ->
                        meta.getPersistentDataContainer().set(owner, PersistentDataType.STRING, "different-owner"));
                if (calls.get() != 1 || !exact(expected, menu.getItemInSlot(0)))
                    throw new IllegalStateException("Native core virtual control did not reproduce: " + variant);
                calls.set(0);
            }
            ItemStack second = new ItemStack(Material.EMERALD, 7);
            second.editMeta(meta -> meta.getPersistentDataContainer().set(owner, PersistentDataType.STRING, "second"));
            ItemStack fuel = new ItemStack(Material.LAVA_BUCKET);
            menu.replaceExistingItem(0, incoming.clone());
            menu.replaceExistingItem(35, second.clone());
            menu.replaceExistingItem(49, fuel.clone());
            List<ItemStack> expected = List.of(incoming.clone(), second.clone());
            if (variant.equals("ordinary")) {
                var debit = take.getDeclaringClass().getDeclaredMethod("debitVisibleCargo",
                        java.util.function.IntFunction.class, java.util.function.BiConsumer.class);
                debit.setAccessible(true);
                for (boolean afterWrite : new boolean[] {false, true}) {
                    AtomicInteger injected = new AtomicInteger();
                    java.util.function.IntFunction<ItemStack> read = menu::getItemInSlot;
                    java.util.function.BiConsumer<Integer, ItemStack> write = (slot, item) -> {
                        if (slot == 35 && item == null) {
                            injected.incrementAndGet();
                            if (afterWrite) menu.replaceExistingItem(slot, null);
                            throw new IllegalStateException("native fixture: source debit failed");
                        }
                        menu.replaceExistingItem(slot, item);
                    };
                    try {
                        debit.invoke(null, read, write);
                        throw new AssertionError("Failed debit returned a payload");
                    } catch (java.lang.reflect.InvocationTargetException exception) {
                        Throwable cause = exception.getCause();
                        if (!cause.getClass().getSimpleName().equals("CargoDebitException")
                                || !Boolean.TRUE.equals(cause.getClass().getMethod("rollbackComplete").invoke(cause))) {
                            throw new AssertionError("Native cargo rollback not verified", cause);
                        }
                    }
                    if (injected.get() != 1 || !exact(incoming, menu.getItemInSlot(0))
                            || !exact(second, menu.getItemInSlot(35))
                            || !exact(fuel, menu.getItemInSlot(49))) {
                        throw new AssertionError("Source debit fault changed original cargo or fuel");
                    }
                }
                getLogger().info("NATIVE_ROCKET_SOURCE_DEBIT_ROLLBACK_PASS beforeWrite=true afterWrite=true cargoExact=true fuelExact=true");
            }
            @SuppressWarnings("unchecked")
            List<ItemStack> delivered = (List<ItemStack>) take.invoke(null, block.getRelative(BlockFace.UP));
            boolean deliveryExact = delivered.size() == 2 && exact(expected.get(0), delivered.get(0))
                    && exact(expected.get(1), delivered.get(1));
            boolean sourceEmpty = empty(menu.getItemInSlot(0)) && empty(menu.getItemInSlot(35));
            boolean fuelExact = exact(fuel, menu.getItemInSlot(49));
            boolean repeatEmpty = ((List<?>) take.invoke(null, block.getRelative(BlockFace.UP))).isEmpty();
            boolean pass = deliveryExact && sourceEmpty && fuelExact && repeatEmpty && calls.get() == 0;
            allPassed &= pass;
            ItemStack retained = menu.getItemInSlot(0);
            getLogger().info("NATIVE_LAUNCH_CARGO_CASE " + variant + " pass=" + pass
                    + " deliveryExact=" + deliveryExact + " sourceEmpty=" + sourceEmpty
                    + " fuelExact=" + fuelExact + " repeatEmpty=" + repeatEmpty + " virtualCalls=" + calls.get()
                    + " retainedAmount=" + (empty(retained) ? 0 : retained.getAmount()));
            // Disposable fixtures only; never clear real player or server inventories.
        }
        if (!allPassed) throw new AssertionError("Actual LaunchPadCore physical cargo transfer violated exact debit or virtual-handler isolation");
    }

    /** Actual placed inventories, source block data and writer faults; no connected player. */
    private void verifyDestinationTransaction(Plugin galactifun, World world) throws Exception {
        var controller = Slimefun.getDatabaseManager().getBlockDataController();
        SlimefunItem padItem = SlimefunItem.getById("LAUNCH_PAD_CORE");
        SlimefunItem rocketItem = SlimefunItem.getById("ION_ROCKET");
        var transfer = galactifun.getClass().getClassLoader()
                .loadClass("io.github.addoncommunity.galactifun.util.RocketCargoTransfer")
                .getMethod("transfer", Block.class, org.bukkit.inventory.Inventory.class, List.class);
        NamespacedKey owner = new NamespacedKey(this, "transfer_owner");
        NamespacedKey ledger = new NamespacedKey(this, "transfer_ledger");
        NamespacedKey skullKey = new NamespacedKey(this, "rocket_legacy_sentinel");
        int cycle = Integer.getInteger("galactifun.probe.cycle", 0);
        int index = 0;
        for (String variant : List.of("insert_before", "insert_after", "source_before", "source_after", "success", "capacity", "source_replaced", "source_data_after", "source_restore_delivery_conflict", "source_restore_foreign_data")) {
            Location location = new Location(world, 512 + 16 * index++, Math.max(world.getMinHeight() + 8, 64),
                    32 + 32 * cycle);
            location.getChunk().addPluginChunkTicket(this);
            controller.getChunkData(location.getChunk());
            Block pad = location.getBlock();
            pad.setType(padItem.getItem().getType(), false);
            var menu = controller.createBlock(location, padItem.getId()).getBlockMenu();
            if (menu == null) throw new AssertionError("Transfer fixture has no physical pad menu");
            Block rocket = pad.getRelative(BlockFace.UP);
            rocket.setType(rocketItem.getItem().getType(), false);
            var sourceData = controller.createBlock(rocket.getLocation(), rocketItem.getId());
            sourceData.setData("fuel", "8");
            sourceData.setData("fuelType", "HYDROGEN");
            sourceData.setData("unknown-owner-note", "preserve unknown data");
            java.util.Map<String, String> originalData = java.util.Map.copyOf(sourceData.getAllData());
            var foreignData = new java.util.HashMap<>(originalData);
            foreignData.put("unknown-owner-note", "foreign restoration owner");
            foreignData.put("fuel", "3");
            foreignData.put("foreign-extra", "must survive");
            var originalSkull = (org.bukkit.block.Skull) rocket.getState();
            originalSkull.getPersistentDataContainer().set(skullKey, PersistentDataType.STRING, "legacy cargo sentinel");
            if (!originalSkull.update()) throw new AssertionError("Could not seed rocket PDC");
            ItemStack first = new ItemStack(Material.DIAMOND, 9);
            first.editMeta(meta -> {
                meta.displayName(Component.text("Original transfer cargo"));
                meta.getPersistentDataContainer().set(owner, PersistentDataType.STRING, "original-owner");
                meta.getPersistentDataContainer().set(ledger, PersistentDataType.LONG, 9007199254741111L);
            });
            ItemStack second = new ItemStack(Material.EMERALD, 7);
            second.editMeta(meta -> meta.getPersistentDataContainer().set(owner, PersistentDataType.STRING, "second-owner"));
            ItemStack physicalFuel = new ItemStack(Material.LAVA_BUCKET);
            if (cycle == 2) {
                Location oldLocation = location.clone().add(0, 0, -32);
                oldLocation.getChunk().addPluginChunkTicket(this);
                controller.getChunkData(oldLocation.getChunk());
                var oldPad = controller.getBlockData(oldLocation);
                if (oldPad == null || oldLocation.getBlock().getType() != padItem.getItem().getType())
                    throw new AssertionError("Transfer source pad missing or replaced after restart: " + variant);
                if (!oldPad.isDataLoaded()) controller.loadBlockData(oldPad);
                var oldMenu = oldPad.getBlockMenu();
                Block oldRocket = oldLocation.getBlock().getRelative(BlockFace.UP);
                var oldRocketData = controller.getBlockData(oldRocket.getLocation());
                if (oldRocketData != null && !oldRocketData.isDataLoaded()) controller.loadBlockData(oldRocketData);
                var oldChest = (org.bukkit.block.Chest) oldLocation.getBlock().getRelative(BlockFace.SOUTH, 3).getState();
                var oldDestination = oldChest.getBlockInventory();
                if (oldMenu == null) {
                    throw new AssertionError("Restart pad menu absent: " + variant
                            + " dataLoaded=" + oldPad.isDataLoaded()
                            + " menuPresentNow=" + (oldPad.getBlockMenu() != null));
                }
                ItemStack restoredFuel = oldMenu.getItemInSlot(49);
                getLogger().info("NATIVE_ROCKET_DESTINATION_RESTART_OBSERVED " + variant
                        + " dataLoaded=" + oldPad.isDataLoaded()
                        + " menuPresent=true"
                        + " fuel=" + itemReceipt(restoredFuel));
                if (!exact(physicalFuel, restoredFuel)) {
                    throw new AssertionError("Physical fuel bytes changed across transfer restart: " + variant
                            + " expected=" + itemReceipt(physicalFuel)
                            + " actual=" + itemReceipt(restoredFuel));
                }
                if (variant.equals("source_restore_foreign_data")) {
                    if (!empty(oldMenu.getItemInSlot(0)) || !empty(oldMenu.getItemInSlot(35))
                            || oldRocketData == null || !foreignData.equals(oldRocketData.getAllData())
                            || oldRocket.getType() != rocketItem.getItem().getType()
                            || !"legacy cargo sentinel".equals(((org.bukkit.block.Skull) oldRocket.getState())
                                    .getPersistentDataContainer().get(skullKey, PersistentDataType.STRING))) {
                        throw new AssertionError("Foreign source metadata changed across restart");
                    }
                    for (int slot = 0; slot < oldDestination.getSize(); slot++) {
                        if (slot != 8 && !empty(oldDestination.getItem(slot)))
                            throw new AssertionError("Unexpected landing cargo after foreign source restoration");
                    }
                } else if (variant.equals("source_restore_delivery_conflict")) {
                    if (!empty(oldMenu.getItemInSlot(0)) || !empty(oldMenu.getItemInSlot(35))
                            || oldRocketData == null || !originalData.equals(oldRocketData.getAllData())
                            || !exact(first, oldDestination.getItem(9))) {
                        throw new AssertionError("Conflicting delivery evidence changed across restart");
                    }
                    for (int slot = 0; slot < oldDestination.getSize(); slot++) {
                        if (slot != 8 && slot != 9 && !empty(oldDestination.getItem(slot)))
                            throw new AssertionError("Unexpected cargo persisted after delivery conflict");
                    }
                } else if (variant.equals("source_replaced")) {
                    if (!exact(first, oldMenu.getItemInSlot(0)) || !exact(second, oldMenu.getItemInSlot(35))
                            || oldRocket.getType() != Material.OBSIDIAN || oldRocketData == null
                            || !"foreign source".equals(oldRocketData.getData("unknown-owner-note"))) {
                        throw new AssertionError("Foreign source replacement changed across restart");
                    }
                } else if (variant.contains("_")) {
                    if (!exact(first, oldMenu.getItemInSlot(0)) || !exact(second, oldMenu.getItemInSlot(35))
                            || oldRocketData == null || !originalData.equals(oldRocketData.getAllData())
                            || !"legacy cargo sentinel".equals(((org.bukkit.block.Skull) oldRocket.getState())
                                    .getPersistentDataContainer().get(skullKey, PersistentDataType.STRING))) {
                        throw new AssertionError("Rolled back source did not persist exactly: " + variant);
                    }
                    for (int slot = 0; slot < oldDestination.getSize(); slot++) {
                        if (slot != 8 && !empty(oldDestination.getItem(slot)))
                            throw new AssertionError("Rolled back destination cargo reappeared after restart: " + variant);
                    }
                } else if (!empty(oldMenu.getItemInSlot(0)) || !empty(oldMenu.getItemInSlot(35))
                        || oldRocketData != null || !oldRocket.getType().isAir()) {
                    throw new AssertionError("Committed source returned after restart: " + variant);
                } else if (variant.equals("success")) {
                    if (!exact(new ItemStack(Material.REDSTONE, 5), oldDestination.getItem(0))
                            || !exact(rocketItem.getItem(), oldDestination.getItem(1))
                            || !exact(first, oldDestination.getItem(2)) || !exact(second, oldDestination.getItem(3))) {
                        throw new AssertionError("Committed destination changed after restart");
                    }
                } else {
                    if (!exact(new ItemStack(Material.REDSTONE, 64), oldDestination.getItem(0)))
                        throw new AssertionError("Capacity destination changed after restart");
                    for (int slot = 1; slot < oldDestination.getSize(); slot++) {
                        if (!exact(new ItemStack(Material.COBBLESTONE, 64), oldDestination.getItem(slot)))
                            throw new AssertionError("Capacity foreign stock changed after restart");
                    }
                }
                if (!variant.equals("capacity")) {
                    ItemStack oldForeign = new ItemStack(Material.GOLD_INGOT, 4);
                    oldForeign.editMeta(meta -> meta.getPersistentDataContainer().set(owner, PersistentDataType.STRING, "foreign-owner"));
                    if (!exact(oldForeign, oldDestination.getItem(8))) throw new AssertionError("Foreign stock changed across restart");
                }
                getLogger().info("NATIVE_ROCKET_DESTINATION_RESTART_PASS " + variant);
            }
            menu.replaceExistingItem(0, first.clone());
            menu.replaceExistingItem(35, second.clone());
            menu.replaceExistingItem(49, physicalFuel.clone());
            Block chest = pad.getRelative(BlockFace.SOUTH, 3);
            chest.setType(Material.CHEST, false);
            var inventory = ((org.bukkit.block.Chest) chest.getState()).getBlockInventory();
            inventory.clear();
            ItemStack foreign = new ItemStack(Material.GOLD_INGOT, 4);
            foreign.editMeta(meta -> meta.getPersistentDataContainer().set(owner, PersistentDataType.STRING, "foreign-owner"));
            inventory.setItem(8, foreign.clone());
            if (variant.equals("capacity")) {
                for (int slot = 0; slot < inventory.getSize(); slot++) inventory.setItem(slot, new ItemStack(Material.COBBLESTONE, 64));
                inventory.setItem(0, new ItemStack(Material.REDSTONE, 60));
            }
            ItemStack[] destinationBefore = Arrays.stream(inventory.getStorageContents())
                    .map(item -> item == null ? null : item.clone()).toArray(ItemStack[]::new);
            List<ItemStack> payload = List.of(new ItemStack(Material.REDSTONE, 5), rocketItem.getItem().clone());
            AtomicInteger injected = new AtomicInteger();
            org.bukkit.inventory.Inventory destination = inventory;
            if (variant.startsWith("insert_")) {
                destination = (org.bukkit.inventory.Inventory) java.lang.reflect.Proxy.newProxyInstance(
                        org.bukkit.inventory.Inventory.class.getClassLoader(), new Class<?>[] {org.bukkit.inventory.Inventory.class},
                        (proxy, method, arguments) -> {
                            if (method.getName().equals("setItem") && Integer.valueOf(1).equals(arguments[0])
                                    && injected.getAndIncrement() == 0) {
                                if (variant.endsWith("after")) method.invoke(inventory, arguments);
                                throw new IllegalStateException("native fixture: landing writer failed");
                            }
                            try { return method.invoke(inventory, arguments); }
                            catch (java.lang.reflect.InvocationTargetException failure) { throw failure.getCause(); }
                        });
            } else if (variant.equals("source_replaced")) {
                destination = (org.bukkit.inventory.Inventory) java.lang.reflect.Proxy.newProxyInstance(
                        org.bukkit.inventory.Inventory.class.getClassLoader(), new Class<?>[] {org.bukkit.inventory.Inventory.class},
                        (proxy, method, arguments) -> {
                            try {
                                Object result = method.invoke(inventory, arguments);
                                if (method.getName().equals("setItem") && Integer.valueOf(0).equals(arguments[0])
                                        && injected.getAndIncrement() == 0) {
                                    rocket.setType(Material.OBSIDIAN, false);
                                    sourceData.setData("unknown-owner-note", "foreign source");
                                }
                                return result;
                            } catch (java.lang.reflect.InvocationTargetException failure) { throw failure.getCause(); }
                        });
            }
            Block source = rocket;
            if (variant.equals("source_before") || variant.equals("source_after") || variant.equals("source_data_after")
                    || variant.equals("source_restore_delivery_conflict") || variant.equals("source_restore_foreign_data")) {
                source = (Block) java.lang.reflect.Proxy.newProxyInstance(Block.class.getClassLoader(), new Class<?>[] {Block.class},
                        (proxy, method, arguments) -> {
                            if (method.getName().equals("setType") && arguments[0] == Material.AIR
                                    && injected.getAndIncrement() == 0) {
                                if (variant.endsWith("after") || variant.startsWith("source_restore_")) method.invoke(rocket, arguments);
                                if (variant.equals("source_data_after") || variant.equals("source_restore_foreign_data"))
                                    controller.removeBlock(rocket.getLocation());
                                throw new IllegalStateException("native fixture: rocket removal failed");
                            }
                            if (variant.equals("source_restore_delivery_conflict") && method.getName().equals("getState")
                                    && injected.compareAndSet(1, 2)) {
                                // Source restoration occurs after the original delivery rollback.
                                // Simulate a callback returning an exact cargo image to the chest.
                                inventory.setItem(9, first.clone());
                            }
                            if (variant.equals("source_restore_foreign_data") && method.getName().equals("getState")
                                    && injected.compareAndSet(1, 2)) {
                                // A different owner publishes metadata after the original
                                // absence check, during physical skull restoration.
                                var replacement = controller.createBlock(rocket.getLocation(), rocketItem.getId());
                                foreignData.forEach(replacement::setData);
                            }
                            try { return method.invoke(rocket, arguments); }
                            catch (java.lang.reflect.InvocationTargetException failure) { throw failure.getCause(); }
                        });
            }
            boolean fail = variant.contains("_");
            List<?> leftovers = null;
            try {
                leftovers = (List<?>) transfer.invoke(null, source, destination, payload);
                if (fail) throw new AssertionError("Injected transfer fault returned a successful delivery");
            } catch (java.lang.reflect.InvocationTargetException failure) {
                Throwable cause = failure.getCause();
                boolean expectedRelease = !variant.equals("source_replaced") && !variant.startsWith("source_restore_");
                if (!fail || !cause.getClass().getSimpleName().equals("TransferException")
                        || !Boolean.valueOf(expectedRelease).equals(cause.getClass().getMethod("rollbackComplete").invoke(cause))
                        || !Boolean.valueOf(expectedRelease).equals(cause.getClass().getMethod("mayReleaseLaunch").invoke(cause))) {
                    throw new AssertionError("Native transfer rollback/release disposition differed: " + variant, cause);
                }
            }
            if (variant.equals("source_restore_foreign_data")) {
                var replacement = controller.getBlockData(rocket.getLocation());
                if (injected.get() != 2 || replacement == null || !foreignData.equals(replacement.getAllData())
                        || !empty(menu.getItemInSlot(0)) || !empty(menu.getItemInSlot(35))
                        || !exact(physicalFuel, menu.getItemInSlot(49))
                        || !sameInventory(destinationBefore, inventory.getStorageContents())
                        || rocket.getType() != rocketItem.getItem().getType()
                        || !"legacy cargo sentinel".equals(((org.bukkit.block.Skull) rocket.getState())
                                .getPersistentDataContainer().get(skullKey, PersistentDataType.STRING))) {
                    throw new AssertionError("Foreign source data was overwritten during compensation");
                }
                getLogger().info("NATIVE_ROCKET_FOREIGN_RESTORE_DATA_PASS metadataPreserved=true cargoDebitRetained=true releaseDenied=true");
            } else if (variant.equals("source_restore_delivery_conflict")) {
                ItemStack[] conflict = destinationBefore.clone();
                conflict[9] = first.clone();
                if (injected.get() != 2 || !empty(menu.getItemInSlot(0)) || !empty(menu.getItemInSlot(35))
                        || !exact(physicalFuel, menu.getItemInSlot(49)) || !sameInventory(conflict, inventory.getStorageContents())
                        || rocket.getType() != rocketItem.getItem().getType()
                        || !originalData.equals(controller.getBlockData(rocket.getLocation()).getAllData())
                        || !"legacy cargo sentinel".equals(((org.bukkit.block.Skull) rocket.getState())
                                .getPersistentDataContainer().get(skullKey, PersistentDataType.STRING))) {
                    throw new AssertionError("Stale delivery evidence authorized duplicate cargo or overwrote conflict");
                }
                getLogger().info("NATIVE_ROCKET_RESTORATION_CONFLICT_PASS cargoDebitRetained=true returnedImagePreserved=true releaseDenied=true");
            } else if (variant.equals("source_replaced")) {
                if (injected.get() < 1 || rocket.getType() != Material.OBSIDIAN
                        || !"foreign source".equals(sourceData.getData("unknown-owner-note"))
                        || !exact(first, menu.getItemInSlot(0)) || !exact(second, menu.getItemInSlot(35))
                        || !exact(physicalFuel, menu.getItemInSlot(49)) || !sameInventory(destinationBefore, inventory.getStorageContents())) {
                    throw new AssertionError("A replacement rocket was deleted or its metadata was overwritten");
                }
                getLogger().info("NATIVE_ROCKET_REPLACED_SOURCE_PASS cargoRestored=true releaseDenied=true foreignSourcePreserved=true");
            } else if (fail) {
                if (injected.get() < 1 || !exact(first, menu.getItemInSlot(0)) || !exact(second, menu.getItemInSlot(35))
                        || !exact(physicalFuel, menu.getItemInSlot(49)) || !sameInventory(destinationBefore, inventory.getStorageContents())
                        || rocket.getType() != rocketItem.getItem().getType()
                        || !originalData.equals(controller.getBlockData(rocket.getLocation()).getAllData())
                        || !"legacy cargo sentinel".equals(((org.bukkit.block.Skull) rocket.getState())
                                .getPersistentDataContainer().get(skullKey, PersistentDataType.STRING))) {
                    throw new AssertionError("Rollback changed cargo, fuel, foreign stock or source metadata: " + variant);
                }
            } else {
                if (!rocket.getType().isAir() || controller.getBlockData(rocket.getLocation()) != null
                        || !empty(menu.getItemInSlot(0)) || !empty(menu.getItemInSlot(35))
                        || !exact(physicalFuel, menu.getItemInSlot(49))) {
                    throw new AssertionError("Successful transfer did not debit physical source exactly: " + variant);
                }
                if (variant.equals("success")) {
                    if (!leftovers.isEmpty() || !exact(payload.get(0), inventory.getItem(0))
                            || !exact(payload.get(1), inventory.getItem(1)) || !exact(first, inventory.getItem(2))
                            || !exact(second, inventory.getItem(3)) || !exact(foreign, inventory.getItem(8))) {
                        throw new AssertionError("Successful native landing changed metadata or quantity");
                    }
                } else if (leftovers.size() != 4 || !exact(new ItemStack(Material.REDSTONE, 1), (ItemStack) leftovers.get(0))
                        || !exact(payload.get(1), (ItemStack) leftovers.get(1)) || !exact(first, (ItemStack) leftovers.get(2))
                        || !exact(second, (ItemStack) leftovers.get(3)) || inventory.getItem(0).getAmount() != 64) {
                    throw new AssertionError("Capacity leftovers changed physical item quantities");
                }
            }
            getLogger().info("NATIVE_ROCKET_DESTINATION_CASE " + variant + " pass=true");
        }
        // A writer changing a later selected destination slot must never be overwritten.
        // Exercise the production destination plan directly, with no source debit in this control.
        Location controlLocation = new Location(world, 704, Math.max(world.getMinHeight() + 8, 64), 32 + 32 * cycle);
        controlLocation.getChunk().addPluginChunkTicket(this);
        Block controlChest = controlLocation.getBlock();
        controlChest.setType(Material.CHEST, false);
        var controlInventory = ((org.bukkit.block.Chest) controlChest.getState()).getBlockInventory();
        controlInventory.clear();
        ItemStack foreign = new ItemStack(Material.DIAMOND_BLOCK, 42);
        foreign.editMeta(meta -> meta.getPersistentDataContainer().set(owner, PersistentDataType.STRING, "foreign-after-write"));
        var injected = new AtomicInteger();
        var guarded = (org.bukkit.inventory.Inventory) java.lang.reflect.Proxy.newProxyInstance(
                org.bukkit.inventory.Inventory.class.getClassLoader(), new Class<?>[] {org.bukkit.inventory.Inventory.class},
                (proxy, method, arguments) -> {
                    try {
                        Object result = method.invoke(controlInventory, arguments);
                        if (method.getName().equals("setItem") && Integer.valueOf(0).equals(arguments[0])
                                && injected.getAndIncrement() == 0) controlInventory.setItem(1, foreign.clone());
                        return result;
                    } catch (java.lang.reflect.InvocationTargetException failure) { throw failure.getCause(); }
                });
        Class<?> planClass = galactifun.getClass().getClassLoader()
                .loadClass("io.github.addoncommunity.galactifun.util.RocketCargoTransfer$LandingPlan");
        var constructor = planClass.getDeclaredConstructor(org.bukkit.inventory.Inventory.class, List.class);
        constructor.setAccessible(true);
        Object plan = constructor.newInstance(guarded, List.of(new ItemStack(Material.DIAMOND, 2), new ItemStack(Material.EMERALD, 3)));
        var apply = planClass.getDeclaredMethod("apply");
        var rollback = planClass.getDeclaredMethod("rollback", RuntimeException.class);
        apply.setAccessible(true);
        rollback.setAccessible(true);
        try {
            apply.invoke(plan);
            throw new AssertionError("Foreign destination replacement was overwritten");
        } catch (java.lang.reflect.InvocationTargetException failure) {
            if (!(failure.getCause() instanceof RuntimeException cause)
                    || !Boolean.FALSE.equals(rollback.invoke(plan, cause))
                    || !exact(foreign, controlInventory.getItem(1)) || !empty(controlInventory.getItem(0))) {
                throw new AssertionError("Destination rollback did not preserve a foreign replacement", failure);
            }
        }
        getLogger().info("NATIVE_ROCKET_FOREIGN_DESTINATION_PASS laterSlotPreserved=true rollbackRefused=true");
    }

    private static boolean sameInventory(ItemStack[] expected, ItemStack[] actual) {
        if (expected.length != actual.length) return false;
        for (int slot = 0; slot < expected.length; slot++) {
            if (empty(expected[slot]) ? !empty(actual[slot]) : !exact(expected[slot], actual[slot])) return false;
        }
        return true;
    }

    private static String itemReceipt(ItemStack item) throws Exception {
        if (item == null) return "null";
        return item.getType() + ":" + item.getAmount() + ":"
                + java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                        .digest(item.serializeAsBytes()));
    }

    private static boolean empty(ItemStack item) {
        return item == null || item.getType().isAir() || item.getAmount() <= 0;
    }

    private static boolean exact(ItemStack expected, ItemStack actual) {
        return !empty(actual) && Arrays.equals(expected.serializeAsBytes(), actual.serializeAsBytes());
    }

    private static void verifyParticleOverloads(World world) {
        // Match the actual data-free overloads used in Rocket and WorldManager.
        // This is a native API probe, not a real player-driven launch.
        Location location = world.getSpawnLocation().clone().add(1.0, 2.0, 1.0);
        for (Particle particle : new Particle[] {Particle.ASH, Particle.SOUL_FIRE_FLAME}) {
            world.spawnParticle(particle, location, 100, 0.5, 0.5, 0.5);
            world.spawnParticle(particle, location, 10);
        }
        world.spawnParticle(Particle.SMOKE, location, 5);
    }

    private static void verifyAlien(Object alien, World world, boolean expected) throws Exception {
        if (alien == null) {
            throw new IllegalStateException("Expected registered alien is missing");
        }
        Location location = world.getSpawnLocation().clone().add(1.0, 2.0, 1.0);
        Mob mob = (Mob) alien.getClass()
                .getMethod("spawn", Location.class, World.class)
                .invoke(alien, location, world);
        try {
            boolean remove = (boolean) Mob.class.getMethod("getRemoveWhenFarAway").invoke(mob);
            if (remove != expected) {
                throw new AssertionError(
                        "Wrong distance-despawn for " + alien.getClass().getSimpleName()
                                + ": expected=" + expected + " actual=" + remove
                );
            }
        } finally {
            mob.remove();
        }
    }
}
