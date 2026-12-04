package io.github.addoncommunity.galactifun.util;

import io.github.addoncommunity.galactifun.base.items.LaunchPadCore;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.block.Skull;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;

/**
 * Bounded synchronous Paper inventory transaction. No world drops, teleport callbacks, or
 * player events occur here. This is not a persistent journal or a Folia cross-region transaction.
 */
public final class RocketCargoTransfer {
    private RocketCargoTransfer() {}

    /** Returns ordinary capacity leftovers only after source removal and destination commit. */
    public static List<ItemStack> transfer(Block rocket, Inventory destination, List<ItemStack> retainedPayload) {
        try {
            return transferPrepared(rocket, destination, retainedPayload);
        } catch (TransferException failure) {
            throw failure;
        } catch (RuntimeException preparationFailure) {
            // All constructors/preparation precede the guarded first physical mutation.
            throw new TransferException(preparationFailure, true);
        }
    }

    private static List<ItemStack> transferPrepared(Block rocket, Inventory destination, List<ItemStack> retainedPayload) {
        SourceSnapshot source = new SourceSnapshot(rocket);
        var cargo = LaunchPadCore.snapshotVisibleCargo(rocket);
        List<ItemStack> delivery = new ArrayList<>();
        retainedPayload.forEach(item -> delivery.add(item.clone()));
        delivery.addAll(cargo.items());
        LandingPlan landing = new LandingPlan(destination, delivery);
        boolean removingSource = false;
        try {
            if (!source.matches()) throw new IllegalStateException("Rocket changed after launch preparation");
            cargo.debit();
            landing.apply();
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
            return landing.leftovers;
        } catch (RuntimeException failure) {
            boolean restored = landing.rollback(failure);
            // Restoring source while a destination write is unaccounted for can duplicate cargo.
            // Keep the launch locked for operator inspection if any rollback is uncertain.
            if (restored) {
                if (removingSource) restored = source.restore(failure);
                if (restored) {
                    try {
                        restored = cargo.restore();
                    } catch (RuntimeException rollbackFailure) {
                        failure.addSuppressed(rollbackFailure);
                        restored = false;
                    }
                }
            }
            throw new TransferException(failure, restored);
        }
    }

    public static final class TransferException extends IllegalStateException {
        private final boolean rollbackComplete;

        private TransferException(RuntimeException cause, boolean rollbackComplete) {
            super("Rocket cargo transfer failed; rollback complete=" + rollbackComplete, cause);
            this.rollbackComplete = rollbackComplete;
        }

        public boolean rollbackComplete() {
            return rollbackComplete;
        }
    }

    private static final class LandingPlan {
        private final Inventory destination;
        private final ItemStack[] before;
        private final ItemStack[] after;
        private final List<ItemStack> leftovers = new ArrayList<>();
        private final List<Integer> attempted = new ArrayList<>();

        private LandingPlan(Inventory destination, List<ItemStack> delivery) {
            this.destination = destination;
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
            for (int slot = 0; slot < before.length; slot++) {
                if (!same(before[slot], destination.getItem(slot))) {
                    throw new IllegalStateException("Landing inventory changed after preparation");
                }
            }
            for (int slot = 0; slot < before.length; slot++) {
                if (same(before[slot], after[slot])) continue;
                if (!same(before[slot], destination.getItem(slot))) {
                    throw new IllegalStateException("Landing slot changed before insertion");
                }
                // Record before writing because an inventory writer may fail after changing the slot.
                attempted.add(slot);
                destination.setItem(slot, cloneItem(after[slot]));
                if (!same(after[slot], destination.getItem(slot))) {
                    throw new IllegalStateException("Landing inventory did not accept exact cargo");
                }
            }
            for (int slot = 0; slot < after.length; slot++) {
                if (!same(after[slot], destination.getItem(slot))) {
                    throw new IllegalStateException("Landing inventory changed during insertion");
                }
            }
        }

        private boolean rollback(RuntimeException failure) {
            boolean restored = true;
            for (int slot : attempted.reversed()) {
                try {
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
                    if (!same(before[slot], destination.getItem(slot))) restored = false;
                } catch (RuntimeException verificationFailure) {
                    failure.addSuppressed(verificationFailure);
                    restored = false;
                }
            }
            return restored;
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
                if (current == null) {
                    SFStorage.create(block, id);
                    for (var entry : data.entrySet()) SFStorage.setData(block, entry.getKey(), entry.getValue());
                }
                var restored = SFStorage.data(block.getLocation());
                return restored != null && id.equals(restored.getSfId()) && data.equals(restored.getAllData());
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
