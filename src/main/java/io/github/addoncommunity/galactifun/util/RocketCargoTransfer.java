package io.github.addoncommunity.galactifun.util;

import io.github.addoncommunity.galactifun.base.items.LaunchPadCore;
import io.github.addoncommunity.galactifun.Galactifun;
import java.io.IOException;
import java.io.UncheckedIOException;
import io.github.addoncommunity.galactifun.core.managers.RocketRecoveryJournal;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.TreeMap;
import io.github.addoncommunity.galactifun.core.managers.RocketRecoveryImage;
import io.papermc.paper.datacomponent.DataComponentTypes;
import org.bukkit.block.BlockFace;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.LinkedHashMap;
import java.util.UUID;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.Chest;
import org.bukkit.block.Skull;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.BlockStateMeta;
import org.bukkit.entity.Item;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.ItemSpawnEvent;

/**
 * Bounded synchronous Paper delivery. The launch entry point also observes native overflow
 * admission and conditionally removes its own emitted entities on failure. Arbitrary listener
 * side effects, teleportation, persistent recovery and Folia cross-region atomicity are excluded.
 */
public final class RocketCargoTransfer {
    private RocketCargoTransfer() {}

    /** Returns ordinary capacity leftovers only after source removal and destination commit. */
    public static List<ItemStack> transfer(Block rocket, Inventory destination, List<ItemStack> retainedPayload) {
        return transferPrepared(rocket, destination, retainedPayload, null, null, null);
    }

    /** Preserves overflow gameplay while guarding native admission before source removal. */
    public static void transferWithDrops(Block rocket, Block landingBlock, Inventory destination,
                                         List<ItemStack> retainedPayload) {
        transferPrepared(rocket, destination, retainedPayload, landingBlock,
                landingBlock.getLocation().add(0.5, 1, 0.5), null);
    }

    // Isolated until durable normal completion and startup reservation enforcement are implemented.
    private static void transferWithRecovery(Block rocket, Block landingBlock, Inventory destination,
                                             List<ItemStack> retainedPayload, RocketRecoveryJournal journal) {
        if (!Bukkit.isPrimaryThread()) throw new IllegalStateException("Recovery requires the Paper owner thread");
        java.util.Objects.requireNonNull(journal);
        transferPrepared(rocket, destination, retainedPayload, landingBlock,
                landingBlock.getLocation().add(0.5, 1, 0.5), journal);
    }

    private static RocketRecoveryJournal.Site site(Block block) {
        return new RocketRecoveryJournal.Site(block.getWorld().getUID(), block.getX(), block.getY(), block.getZ());
    }

    private record Recovery(RocketRecoveryJournal journal, RocketRecoveryJournal.Receipt receipt) {
        void outcome(RocketRecoveryJournal.Outcome result) {
            try { journal.recordOutcome(receipt, result); }
            catch (IOException failure) { throw new UncheckedIOException(failure); }
        }

        void overflow(int index, Item item, boolean admitted) {
            try {
                byte[] bytes = itemBytes(item.getItemStack());
                if (admitted) journal.recordOverflowAdmission(receipt, index, item.getWorld().getUID(), item.getUniqueId(), bytes);
                else journal.recordOverflowIntent(receipt, index, item.getWorld().getUID(), item.getUniqueId(), bytes);
            } catch (IOException failure) {
                throw new UncheckedIOException(failure);
            }
        }
    }

    private static List<ItemStack> transferPrepared(Block rocket, Inventory destination, List<ItemStack> retainedPayload,
                                                    Block landingBlock, Location dropLocation, RocketRecoveryJournal journal) {
        SourceSnapshot source;
        LaunchPadCore.CargoSnapshot cargo;
        LandingPlan landing;
        DropPlan drops;
        Recovery recovery = null;
        try {
            source = new SourceSnapshot(rocket);
            cargo = LaunchPadCore.snapshotVisibleCargo(rocket);
            List<ItemStack> retained = retainedPayload.stream().map(ItemStack::clone).toList();
            List<ItemStack> delivery = new ArrayList<>(retained);
            delivery.addAll(cargo.items());
            landing = new LandingPlan(destination, delivery, landingBlock);
            if (journal != null) {
                byte[] image = capturePreparedImage(rocket, landingBlock, destination, source, cargo, landing, retained);
                var receipt = new RocketRecoveryJournal.Receipt(site(rocket), site(landingBlock), UUID.randomUUID(), image);
                journal.prepare(receipt);
                recovery = new Recovery(journal, receipt);
            }
            drops = dropLocation == null ? null : new DropPlan(dropLocation, landing.leftovers, recovery);
        } catch (IOException | RuntimeException preparationFailure) {
            // A failed journal write may have created a partial reservation; do not authorize unlock.
            RuntimeException cause = preparationFailure instanceof RuntimeException runtime ? runtime : new UncheckedIOException((IOException) preparationFailure);
            throw new TransferException(cause, journal == null);
        }
        boolean removingSource = false;
        try {
            if (!source.matches()) throw new IllegalStateException("Rocket changed after launch preparation");
            cargo.debit();
            landing.apply();
            if (drops != null) drops.apply();
            landing.verifyAfter();
            if (!cargo.matchesDebited()) throw new IllegalStateException("Debited cargo changed during overflow delivery");
            if (drops != null) drops.verifyAdmitted();
            if (!source.matches()) throw new IllegalStateException("Rocket changed during destination insertion");
            removingSource = true;
            rocket.setType(Material.AIR);
            if (!rocket.getType().isAir() || !source.dataMatches()) {
                throw new IllegalStateException("Rocket changed during source removal");
            }
            SFStorage.remove(rocket);
            if (!rocket.getType().isAir() || SFStorage.hasData(rocket)) {
                throw new IllegalStateException("Rocket source was not removed");
            }
            landing.verifyAfter();
            if (!cargo.matchesDebited()) throw new IllegalStateException("Debited cargo changed during source removal");
            if (drops != null) drops.verifyAdmitted();
        } catch (RuntimeException failure) {
            boolean dropsRestored = drops == null || drops.rollback(failure);
            boolean restored = landing.rollback(failure) && dropsRestored;
            if (restored) restored = deliveryStillRolledBack(landing, drops, failure);
            // Restoring source while a destination write is unaccounted for can duplicate cargo.
            // Keep the launch locked for operator inspection if any rollback is uncertain.
            if (restored) {
                boolean sourceOwned = !removingSource || source.restore(failure);
                if (sourceOwned) {
                    try {
                        sourceOwned = source.matches();
                    } catch (RuntimeException verificationFailure) {
                        failure.addSuppressed(verificationFailure);
                        sourceOwned = false;
                    }
                }
                boolean cargoRestored = false;
                // Before source removal, the cargo belongs to the independently
                // guarded original pad/menu, not the possibly replaced skull.
                // Restore only our attempted debits after proven delivery rollback.
                // A source conflict must still deny launch release, even when
                // the pad cargo is restored. After an attempted source removal,
                // retain the stricter requirement to recover the original source.
                if ((sourceOwned || !removingSource) && deliveryStillRolledBack(landing, drops, failure)) {
                    try {
                        cargoRestored = cargo.restore();
                    } catch (RuntimeException rollbackFailure) {
                        failure.addSuppressed(rollbackFailure);
                    }
                }
                restored = sourceOwned && cargoRestored;
                if (restored) {
                    try {
                        // Cargo compensation may itself invoke external code.
                        restored = source.matches() && deliveryStillRolledBack(landing, drops, failure);
                    } catch (RuntimeException verificationFailure) {
                        failure.addSuppressed(verificationFailure);
                        restored = false;
                    }
                }
            }
            if (recovery != null) {
                try {
                    recovery.outcome(restored ? RocketRecoveryJournal.Outcome.ROLLED_BACK_IN_MEMORY : RocketRecoveryJournal.Outcome.UNCERTAIN);
                } catch (RuntimeException journalFailure) {
                    failure.addSuppressed(journalFailure);
                }
                // Physical rollback is not durable completion. Even a successful
                // rollback outcome retains a pending reservation across restart.
                // Never let this path authorize releaseLaunch or a new attempt.
                throw new TransferException(failure, restored, false);
            }
            throw new TransferException(failure, restored);
        } finally {
            if (drops != null) drops.close();
        }
        // A result-write failure after physical commit must never trigger physical rollback.
        if (recovery != null) {
            try { recovery.outcome(RocketRecoveryJournal.Outcome.COMMITTED_IN_MEMORY); }
            catch (RuntimeException failure) { throw new TransferException(failure, false); }
        }
        return landing.leftovers;
    }

    // A later native callback can invalidate earlier rollback observations. Never
    // compensate source cargo against stale delivery evidence or repeat delivery writes.
    private static boolean deliveryStillRolledBack(LandingPlan landing, DropPlan drops, RuntimeException failure) {
        try {
            return landing.matchesBefore() && (drops == null || drops.matchesRolledBack());
        } catch (RuntimeException verificationFailure) {
            failure.addSuppressed(verificationFailure);
            return false;
        }
    }

    /**
     * Read-only preparation exercised by the native recovery probe. Not yet used for
     * live admission: the persistent journal and entity receipts must be integrated first.
     */
    private static byte[] captureRecoveryImage(Block rocket, Block landingBlock, Inventory destination,
                                               List<ItemStack> retainedPayload) throws IOException {
        if (!Bukkit.isPrimaryThread()) throw new IllegalStateException("Recovery capture requires the Paper owner thread");
        SourceSnapshot source = new SourceSnapshot(rocket);
        LaunchPadCore.CargoSnapshot cargo = LaunchPadCore.snapshotVisibleCargo(rocket);
        List<ItemStack> retained = retainedPayload.stream().map(ItemStack::clone).toList();
        List<ItemStack> delivery = new ArrayList<>(retained);
        delivery.addAll(cargo.items());
        LandingPlan landing = new LandingPlan(destination, delivery, landingBlock);
        return capturePreparedImage(rocket, landingBlock, destination, source, cargo, landing, retained);
    }

    private static byte[] capturePreparedImage(Block rocket, Block landingBlock, Inventory destination,
                                               SourceSnapshot source, LaunchPadCore.CargoSnapshot cargo,
                                               LandingPlan landing, List<ItemStack> retained) throws IOException {
        Block pad = rocket.getRelative(BlockFace.DOWN);
        ItemStack visual = new ItemStack(source.skull.getType());
        if (source.skull.getProfile() != null) {
            visual.setData(DataComponentTypes.PROFILE, source.skull.getProfile());
        }
        byte[] sourceImage = blockImage(rocket, source.id, source.data,
                source.skull.getPersistentDataContainer().serializeToBytes(), itemBytes(visual));
        byte[] padImage = capturePadImage(pad);
        byte[] landingImage = captureLandingImage(landingBlock);
        var image = new RocketRecoveryImage.Image(sourceImage, padImage, landingImage, cargo.recoverySlots(),
                indexed(landing.before), indexed(landing.after),
                landing.leftovers.stream().map(RocketCargoTransfer::itemBytes).toList(),
                java.util.Optional.of(retained.stream().map(RocketCargoTransfer::itemBytes).toList()));
        if (!source.matches() || !landing.attached() || !cargo.matchesPrepared()) {
            throw new IllegalStateException("Recovery capture changed during preparation");
        }
        for (int i = 0; i < landing.before.length; i++) {
            if (!same(landing.before[i], destination.getItem(i))) {
                throw new IllegalStateException("Landing changed during recovery capture");
            }
        }
        // Cargo attachment alone does not verify the non-cargo fuel slot or block metadata.
        // Never accept a mixed before-image if a native reader changes those during capture.
        if (!Arrays.equals(padImage, capturePadImage(pad))
                || !Arrays.equals(landingImage, captureLandingImage(landingBlock))) {
            throw new IllegalStateException("Pad or landing metadata changed during recovery capture");
        }
        // Validate the complete typed plan before journaling or any debit.
        // This is not proof of physical delivery or durable completion.
        io.github.addoncommunity.galactifun.core.managers.RocketRecoveryObservation.verifyPreparedConservation(image);
        return RocketRecoveryImage.encode(image);
    }

    private static byte[] capturePadImage(Block pad) throws IOException {
        var data = SFStorage.data(pad.getLocation());
        var menu = SFStorage.menu(pad);
        if (data == null || menu == null) throw new IllegalStateException("Recovery capture requires attached pad");
        var extra = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(extra)) {
            out.writeInt(0x47465031); // GFP1: indexed non-cargo menu slots, including physical fuel.
            out.writeInt(18);
            for (int slot = 36; slot < 54; slot++) {
                out.writeInt(slot);
                writeBytes(out, itemBytes(menu.getItemInSlot(slot)));
            }
        }
        byte[] pdc = pad.getState() instanceof org.bukkit.block.TileState tile
                ? tile.getPersistentDataContainer().serializeToBytes() : new byte[0];
        return blockImage(pad, data.getSfId(), Map.copyOf(data.getAllData()), pdc, extra.toByteArray());
    }

    private static byte[] captureLandingImage(Block landing) throws IOException {
        if (!(landing.getState() instanceof Chest chest) || !chest.isPlaced()) {
            throw new IllegalStateException("Recovery capture requires attached chest");
        }
        // Preserve a native detached block-state image rather than flattening typed locks
        // into deprecated string keys or guessing at the server's NBT representation.
        ItemStack snapshot = new ItemStack(chest.getType());
        if (!(snapshot.getItemMeta() instanceof BlockStateMeta meta)) {
            throw new IllegalStateException("Landing chest has no native block-state item representation");
        }
        meta.setBlockState(chest);
        if (!snapshot.setItemMeta(meta)) throw new IllegalStateException("Landing snapshot metadata rejected");
        return blockImage(landing, "", Map.of(), chest.getPersistentDataContainer().serializeToBytes(), itemBytes(snapshot));
    }

    private static byte[] blockImage(Block block, String id, Map<String, String> data,
                                     byte[] pdc, byte[] extra) throws IOException {
        var buffer = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(buffer)) {
            out.writeInt(0x47464232); // GFB2: identity, block data, SF strings, PDC, complete scoped extra image.
            UUID world = block.getWorld().getUID();
            out.writeLong(world.getMostSignificantBits());
            out.writeLong(world.getLeastSignificantBits());
            out.writeInt(block.getX());
            out.writeInt(block.getY());
            out.writeInt(block.getZ());
            writeBytes(out, block.getBlockData().getAsString().getBytes(StandardCharsets.UTF_8));
            writeBytes(out, id.getBytes(StandardCharsets.UTF_8));
            out.writeInt(data.size());
            for (var entry : new TreeMap<>(data).entrySet()) {
                writeBytes(out, entry.getKey().getBytes(StandardCharsets.UTF_8));
                writeBytes(out, entry.getValue().getBytes(StandardCharsets.UTF_8));
            }
            writeBytes(out, pdc);
            writeBytes(out, extra);
        }
        return buffer.toByteArray();
    }

    private static void writeBytes(DataOutputStream out, byte[] bytes) throws IOException {
        out.writeInt(bytes.length);
        out.write(bytes);
    }

    private static byte[] itemBytes(ItemStack item) {
        return empty(item) ? new byte[0] : item.serializeAsBytes();
    }

    private static List<RocketRecoveryImage.Slot> indexed(ItemStack[] items) {
        var slots = new ArrayList<RocketRecoveryImage.Slot>(items.length);
        for (int i = 0; i < items.length; i++) {
            slots.add(new RocketRecoveryImage.Slot(i, itemBytes(items[i])));
        }
        return slots;
    }

    public static final class TransferException extends IllegalStateException {
        private final boolean physicalRollbackComplete;
        private final boolean releaseAllowed;

        private TransferException(RuntimeException cause, boolean rollbackComplete) {
            this(cause, rollbackComplete, rollbackComplete);
        }

        private TransferException(RuntimeException cause, boolean physicalRollbackComplete, boolean releaseAllowed) {
            super("Rocket cargo transfer failed; rollback complete=" + releaseAllowed, cause);
            this.physicalRollbackComplete = physicalRollbackComplete;
            this.releaseAllowed = releaseAllowed;
        }

        /**
         * Historical release-safety predicate. Remains equivalent to physical
         * rollback on the ordinary non-journal path; never grants release for
         * an outstanding durable reservation.
         */
        public boolean rollbackComplete() {
            return mayReleaseLaunch();
        }

        /** In-memory restoration evidence only, not permission to retry or unlock. */
        public boolean physicalRollbackComplete() {
            return physicalRollbackComplete;
        }

        public boolean mayReleaseLaunch() {
            return releaseAllowed;
        }
    }

    private static final class LandingPlan {
        private final Inventory destination;
        private final Block block;
        private final org.bukkit.block.data.BlockData blockState;
        private final ItemStack[] before;
        private final ItemStack[] after;
        private final List<ItemStack> leftovers = new ArrayList<>();
        private final List<Integer> attempted = new ArrayList<>();

        private LandingPlan(Inventory destination, List<ItemStack> delivery) {
            this(destination, delivery, null);
        }

        private LandingPlan(Inventory destination, List<ItemStack> delivery, Block block) {
            this.destination = destination;
            this.block = block;
            blockState = block == null ? null : block.getBlockData().clone();
            if (!attached()) throw new IllegalStateException("Landing chest changed before preparation");
            before = copy(destination.getStorageContents());
            if (before.length == 0 || before.length > 54 || before.length % 9 != 0) {
                throw new IllegalStateException("Unsupported rocket landing inventory");
            }
            // Use the native chest insertion semantics on a detached inventory before any debit.
            Inventory staging = Bukkit.createInventory(null, before.length);
            staging.setMaxStackSize(destination.getMaxStackSize());
            staging.setStorageContents(copy(before));
            for (ItemStack stack : delivery) {
                staging.addItem(stack.clone()).values().forEach(item -> leftovers.add(item.clone()));
            }
            after = copy(staging.getStorageContents());
        }

        private void apply() {
            if (!attached()) throw new IllegalStateException("Landing chest changed after preparation");
            for (int slot = 0; slot < before.length; slot++) {
                if (!same(before[slot], destination.getItem(slot))) {
                    throw new IllegalStateException("Landing inventory changed after preparation");
                }
            }
            for (int slot = 0; slot < before.length; slot++) {
                if (same(before[slot], after[slot])) continue;
                if (!attached() || !same(before[slot], destination.getItem(slot))) {
                    throw new IllegalStateException("Landing slot changed before insertion");
                }
                // Record before writing because an inventory writer may fail after changing the slot.
                attempted.add(slot);
                destination.setItem(slot, cloneItem(after[slot]));
                if (!same(after[slot], destination.getItem(slot))) {
                    throw new IllegalStateException("Landing inventory did not accept exact cargo");
                }
            }
            verifyAfter();
        }

        private void verifyAfter() {
            if (!attached()) throw new IllegalStateException("Landing chest was detached or replaced");
            for (int slot = 0; slot < after.length; slot++) {
                if (!same(after[slot], destination.getItem(slot))) {
                    throw new IllegalStateException("Landing inventory changed during insertion");
                }
            }
        }

        private boolean matchesBefore() {
            if (!attached()) return false;
            for (int slot = 0; slot < before.length; slot++) {
                if (!same(before[slot], destination.getItem(slot))) return false;
            }
            return attached();
        }

        private boolean attached() {
            if (block == null) return true; // Preserve the existing inventory-only transfer API.
            return block.getType() == Material.CHEST && blockState.equals(block.getBlockData())
                    && block.getState() instanceof Chest chest && chest.isPlaced()
                    && chest.getBlockInventory().equals(destination);
        }

        private boolean rollback(RuntimeException failure) {
            try {
                if (!attached()) return false;
            } catch (RuntimeException ownershipFailure) {
                failure.addSuppressed(ownershipFailure);
                return false;
            }
            boolean restored = true;
            for (int slot : attempted.reversed()) {
                try {
                    if (!attached()) return false;
                    ItemStack current = destination.getItem(slot);
                    if (same(before[slot], current)) continue;
                    if (!same(after[slot], current)) {
                        restored = false;
                        continue;
                    }
                    destination.setItem(slot, cloneItem(before[slot]));
                } catch (RuntimeException rollbackFailure) {
                    failure.addSuppressed(rollbackFailure);
                    restored = false;
                }
            }
            for (int slot = 0; slot < before.length; slot++) {
                try {
                    if (!attached()) return false;
                    if (!same(before[slot], destination.getItem(slot))) restored = false;
                } catch (RuntimeException verificationFailure) {
                    failure.addSuppressed(verificationFailure);
                    restored = false;
                }
            }
            return restored;
        }
    }

    private static final class DropPlan implements Listener {
        private final Location location;
        private final List<Drop> planned;
        private final Map<UUID, Drop> captured = new LinkedHashMap<>();

        private final Recovery recovery;

        private DropPlan(Location location, List<ItemStack> leftovers) {
            this(location, leftovers, null);
        }

        private DropPlan(Location location, List<ItemStack> leftovers, Recovery recovery) {
            this.location = location.clone();
            this.recovery = recovery;
            planned = leftovers.stream().map(Drop::new).toList();
            if (!planned.isEmpty()) Bukkit.getPluginManager().registerEvents(this, Galactifun.instance());
        }

        @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = false)
        public void onSpawn(ItemSpawnEvent event) {
            Drop drop = captured.get(event.getEntity().getUniqueId());
            if (drop != null && drop.item == event.getEntity()) {
                // Keep the event itself: a later listener can still change cancellation.
                drop.event = event;
            }
        }

        private void apply() {
            for (int index = 0; index < planned.size(); index++) {
                Drop drop = planned.get(index);
                final int receiptIndex = index;
                drop.started = true;
                Item returned = location.getWorld().dropItemNaturally(location.clone(), drop.expected.clone(), item -> {
                    if (drop.item != null) {
                        drop.uncertain = true;
                        throw new IllegalStateException("Native overflow capture occurred more than once");
                    }
                    drop.item = item;
                    drop.world = item.getWorld();
                    drop.id = item.getUniqueId();
                    captured.put(drop.id, drop);
                    if (recovery != null) recovery.overflow(receiptIndex, item, false);
                });
                if (returned != drop.item || drop.item == null
                        || !location.getWorld().getUID().equals(drop.world.getUID())) {
                    drop.uncertain = true;
                    throw new IllegalStateException("Native overflow writer returned a different item");
                }
                drop.verifyAdmitted();
                drop.admitted = true;
                if (recovery != null) recovery.overflow(receiptIndex, drop.item, true);
            }
        }

        private void verifyAdmitted() {
            for (Drop drop : planned) drop.verifyAdmitted();
        }

        private boolean rollback(RuntimeException failure) {
            boolean restored = true;
            for (Drop drop : planned.reversed()) {
                try {
                    if (!drop.rollback()) restored = false;
                } catch (RuntimeException rollbackFailure) {
                    failure.addSuppressed(rollbackFailure);
                    restored = false;
                }
            }
            return restored;
        }

        private boolean matchesRolledBack() {
            for (Drop drop : planned) {
                if (!drop.matchesRolledBack()) return false;
            }
            return true;
        }

        private void close() {
            HandlerList.unregisterAll(this);
        }
    }

    private static final class Drop {
        private final ItemStack expected;
        private Item item;
        private World world;
        private UUID id;
        private ItemSpawnEvent event;
        private boolean started;
        private boolean admitted;
        private boolean uncertain;
        private boolean rollbackVerified;

        private Drop(ItemStack expected) {
            this.expected = expected.clone();
        }

        private boolean liveExact() {
            return item != null && id.equals(item.getUniqueId()) && world.getUID().equals(item.getWorld().getUID())
                    && item.isValid() && !item.isDead() && world.getEntity(id) == item
                    && same(expected, item.getItemStack());
        }

        private void verifyAdmitted() {
            if (event == null || event.isCancelled() || !liveExact() || uncertain) {
                throw new IllegalStateException("Native overflow item was not admitted exactly");
            }
        }

        private boolean absent() {
            return !item.isValid() && world.getEntity(id) == null;
        }

        private boolean matchesRolledBack() {
            return rollbackVerified && !uncertain
                    && (item == null || (absent() && (!admitted || item.isDead())));
        }

        private boolean rollback() {
            rollbackVerified = rollbackOnce();
            return rollbackVerified;
        }

        private boolean rollbackOnce() {
            if (!started) return true;
            if (item == null) return !uncertain; // Native pre-spawn consumer was never reached.
            if (liveExact()) {
                item.remove();
                return absent() && item.isDead() && !uncertain;
            }
            // Only a never-admitted native rejection is safely absent. A formerly admitted
            // item can have been delivered elsewhere; never recreate its source copy.
            return !uncertain && !admitted && absent()
                    && (event == null || event.isCancelled());
        }
    }

    private static final class SourceSnapshot {
        private final Block block;
        private final Skull skull;
        private final String id;
        private final Map<String, String> data;

        private SourceSnapshot(Block block) {
            this.block = block;
            if (!(block.getState() instanceof Skull state)) {
                throw new IllegalStateException("Rocket source is no longer a skull");
            }
            skull = state;
            var source = SFStorage.data(block.getLocation());
            if (source == null) throw new IllegalStateException("Rocket source data is unavailable");
            id = source.getSfId();
            data = Map.copyOf(source.getAllData());
        }

        private boolean restore(RuntimeException failure) {
            try {
                var current = SFStorage.data(block.getLocation());
                if (current != null && (!id.equals(current.getSfId()) || !data.equals(current.getAllData()))) {
                    return false;
                }
                if (block.getType().isAir()) {
                    if (!skull.update(true, false)) return false;
                }
                if (!(block.getState() instanceof Skull actual)
                        || !skull.getBlockData().equals(actual.getBlockData())
                        || !java.util.Objects.equals(skull.getProfile(), actual.getProfile())
                        || !Arrays.equals(skull.getPersistentDataContainer().serializeToBytes(),
                                actual.getPersistentDataContainer().serializeToBytes())) {
                    return false;
                }
                // Skull update and native state reads can invoke external callbacks. Do
                // not recreate data using the ownership observation made before them.
                var observed = SFStorage.data(block.getLocation());
                if (observed != current) return false;
                if (observed != null) return id.equals(observed.getSfId())
                        && data.equals(observed.getAllData());
                var created = SFStorage.createRecoveryData(block, id);
                for (var entry : data.entrySet()) {
                    if (SFStorage.data(block.getLocation()) != created || !id.equals(created.getSfId())) {
                        return false;
                    }
                    String existing = created.getData(entry.getKey());
                    if (existing != null && !existing.equals(entry.getValue())) return false;
                    if (existing == null) created.setData(entry.getKey(), entry.getValue());
                }
                var restored = SFStorage.data(block.getLocation());
                return restored == created && id.equals(restored.getSfId()) && data.equals(restored.getAllData());
            } catch (RuntimeException | IOException rollbackFailure) {
                failure.addSuppressed(rollbackFailure);
                return false;
            }
        }

        private boolean dataMatches() {
            var current = SFStorage.data(block.getLocation());
            return current != null && id.equals(current.getSfId()) && data.equals(current.getAllData());
        }

        private boolean matches() {
            try {
                return dataMatches() && block.getState() instanceof Skull actual
                        && skull.getBlockData().equals(actual.getBlockData())
                        && java.util.Objects.equals(skull.getProfile(), actual.getProfile())
                        && Arrays.equals(skull.getPersistentDataContainer().serializeToBytes(),
                                actual.getPersistentDataContainer().serializeToBytes());
            } catch (IOException readFailure) {
                throw new IllegalStateException("Unable to verify rocket source metadata", readFailure);
            }
        }
    }

    private static ItemStack[] copy(ItemStack[] source) {
        return Arrays.stream(source).map(RocketCargoTransfer::cloneItem).toArray(ItemStack[]::new);
    }

    private static ItemStack cloneItem(ItemStack item) {
        return empty(item) ? null : item.clone();
    }

    private static boolean empty(ItemStack item) {
        return item == null || item.getType().isAir() || item.getAmount() <= 0;
    }

    private static boolean same(ItemStack expected, ItemStack actual) {
        if (empty(expected) || empty(actual)) return empty(expected) && empty(actual);
        return Arrays.equals(expected.serializeAsBytes(), actual.serializeAsBytes());
    }
}
