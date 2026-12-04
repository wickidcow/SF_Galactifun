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

    @Override
    public void onEnable() {
        Bukkit.getScheduler().runTaskLater(this, this::verify, 40L);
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
        } catch (Throwable failure) {
            getLogger().log(Level.SEVERE, stage + "_FAIL", failure);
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
