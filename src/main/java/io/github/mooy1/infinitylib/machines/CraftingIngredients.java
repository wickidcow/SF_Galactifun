package io.github.mooy1.infinitylib.machines;

import io.github.thebusybiscuit.slimefun4.utils.SlimefunUtils;
import io.github.thebusybiscuit.slimefun4.libraries.dough.items.ItemStackSnapshot;
import io.github.thebusybiscuit.slimefun4.utils.itemstack.ItemStackWrapper;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import io.github.mooy1.infinitylib.common.StackUtils;
import org.bukkit.Material;
import org.bukkit.inventory.ItemStack;

/** Only for recipe inputs. Stored stacks and live slot snapshots still need exact comparisons. */
final class CraftingIngredients {
    private static final MethodHandle OVERRIDE = findOverride();

    private CraftingIngredients() {}

    // Released cores without the optional hook retain the addon's original comparison.
    private static MethodHandle findOverride() {
        try {
            return MethodHandles.publicLookup().findStatic(SlimefunUtils.class, "getCraftingIngredientOverride",
                MethodType.methodType(Boolean.class, ItemStack.class, ItemStack.class, boolean.class));
        } catch (NoSuchMethodException | IllegalAccessException unavailable) {
            return null;
        }
    }

    static boolean matches(ItemStack actual, ItemStack expected, boolean checkAmount) {
        if (OVERRIDE != null && actual != null && expected != null && actual.getType() == expected.getType()) {
            try {
                // This table stores detached Dough snapshots. Expose their cached metadata
                // through Legacy's read-only wrapper only for possible tool and potion inputs.
                ItemStack supplied = actual;
                if (actual instanceof ItemStackSnapshot && actual.hasItemMeta()
                        && (actual.getType() == Material.POTION || actual.getType().getMaxDurability() > 0)) {
                    supplied = ItemStackWrapper.wrap(actual);
                }
                Boolean decision = (Boolean) OVERRIDE.invokeExact(supplied, expected, checkAmount);
                if (decision != null) {
                    return decision;
                }
            } catch (RuntimeException | Error failure) {
                throw failure;
            } catch (Throwable failure) {
                throw new IllegalStateException("Cannot check crafting ingredient", failure);
            }
        }
        return StackUtils.isSimilar(actual, expected);
    }
}
