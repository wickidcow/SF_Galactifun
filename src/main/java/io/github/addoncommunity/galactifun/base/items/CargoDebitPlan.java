package io.github.addoncommunity.galactifun.base.items;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.function.BiPredicate;
import java.util.function.BooleanSupplier;
import java.util.function.IntFunction;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;

/** Single-owner, single-use physical cargo debit with a bounded write ledger. */
final class CargoDebitPlan<T> {
    private final Map<Integer, T> before;
    private final List<Integer> attempted = new ArrayList<>();
    private final BooleanSupplier attached;
    private final IntFunction<T> read;
    private final BiConsumer<Integer, T> write;
    private final Predicate<T> empty;
    private final BiPredicate<T, T> same;
    private final UnaryOperator<T> copy;
    private boolean started;
    private boolean rollbackStarted;

    CargoDebitPlan(Map<Integer, T> before, BooleanSupplier attached, IntFunction<T> read,
                   BiConsumer<Integer, T> write, Predicate<T> empty, BiPredicate<T, T> same,
                   UnaryOperator<T> copy) {
        this.before = new LinkedHashMap<>(before);
        this.attached = attached;
        this.read = read;
        this.write = write;
        this.empty = empty;
        this.same = same;
        this.copy = copy;
    }

    void debit() {
        if (started || rollbackStarted) throw new IllegalStateException("Cargo plan already used");
        started = true;
        if (!matchesBefore()) throw new IllegalStateException("Cargo changed after launch preparation");
        for (var entry : before.entrySet()) {
            int slot = entry.getKey();
            if (!attached.getAsBoolean() || !same.test(entry.getValue(), read.apply(slot))) {
                throw new IllegalStateException("Cargo changed before debit: slot " + slot);
            }
            if (empty.test(entry.getValue())) continue;
            if (!attached.getAsBoolean()) throw new IllegalStateException("Launch pad replaced before debit");
            // A writer may throw after changing its slot. Keep this exact attempted set.
            attempted.add(slot);
            write.accept(slot, null);
            if (!attached.getAsBoolean() || !empty.test(read.apply(slot))) {
                throw new IllegalStateException("Cargo debit did not clear slot " + slot);
            }
        }
        if (!matchesDebited()) throw new IllegalStateException("Cargo changed during debit");
    }

    boolean matchesDebited() {
        if (!started || rollbackStarted || !attached.getAsBoolean()) return false;
        for (int slot : before.keySet()) {
            if (!attached.getAsBoolean() || !empty.test(read.apply(slot))) return false;
        }
        return attached.getAsBoolean();
    }

    private boolean matchesBefore() {
        if (!attached.getAsBoolean()) return false;
        for (var entry : before.entrySet()) {
            if (!attached.getAsBoolean() || !same.test(entry.getValue(), read.apply(entry.getKey()))) return false;
        }
        return attached.getAsBoolean();
    }

    /** Only the outer transfer may compensate, once, after destination/drop rollback. */
    boolean restore() {
        if (rollbackStarted) return false;
        rollbackStarted = true;
        boolean restored = true;
        for (int slot : attempted.reversed()) {
            try {
                if (!attached.getAsBoolean()) return false;
                T current = read.apply(slot);
                T original = before.get(slot);
                if (same.test(original, current)) continue;
                if (!empty.test(current)) {
                    restored = false;
                    continue;
                }
                if (!attached.getAsBoolean()) return false;
                write.accept(slot, copy.apply(original));
                if (!attached.getAsBoolean() || !same.test(original, read.apply(slot))) restored = false;
            } catch (RuntimeException failure) {
                restored = false;
            }
        }
        // Unattempted slots are verified, never rewritten. A foreign debit must not
        // become an apparently successful rollback (or mint a second copy).
        try {
            return matchesBefore() && restored;
        } catch (RuntimeException failure) {
            return false;
        }
    }
}
