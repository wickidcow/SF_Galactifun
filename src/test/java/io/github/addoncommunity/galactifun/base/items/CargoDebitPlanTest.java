package io.github.addoncommunity.galactifun.base.items;

import static org.junit.jupiter.api.Assertions.*;

import java.util.LinkedHashMap;
import java.util.Objects;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.Test;

class CargoDebitPlanTest {
    private static CargoDebitPlan<String> plan(String[] live, BooleanSupplier owner, BiConsumer<Integer, String> write) {
        var before = new LinkedHashMap<Integer, String>();
        for (int i = 0; i < live.length; i++) before.put(i, live[i]);
        return new CargoDebitPlan<>(before, owner, i -> live[i], write, Objects::isNull, Objects::equals,
                UnaryOperator.identity());
    }

    @Test
    void ordinaryDebitAndRollbackAreSingleUse() {
        String[] live = {"a", "b", null};
        var plan = plan(live, () -> true, (i, value) -> live[i] = value);
        plan.debit();
        assertTrue(plan.matchesDebited());
        assertTrue(plan.restore());
        assertArrayEquals(new String[] {"a", "b", null}, live);
        assertFalse(plan.restore());
        assertThrows(IllegalStateException.class, plan::debit);
    }

    @Test
    void foreignRemovalOfUnattemptedSlotIsNeverRefunded() {
        String[] live = {"a", "b", null};
        var plan = plan(live, () -> true, (i, value) -> {
            live[i] = value;
            if (i == 0 && value == null) {
                live[1] = null;
                throw new IllegalStateException("writer failed after clearing own slot; foreign debit elsewhere");
            }
        });
        assertThrows(IllegalStateException.class, plan::debit);
        assertFalse(plan.restore());
        assertArrayEquals(new String[] {"a", null, null}, live);
    }

    @Test
    void foreignReplacementOfAttemptedSlotIsNeverOverwritten() {
        String[] live = {"a", "b", null};
        var plan = plan(live, () -> true, (i, value) -> live[i] = value);
        plan.debit();
        live[1] = "foreign";
        assertFalse(plan.restore());
        assertArrayEquals(new String[] {"a", "foreign", null}, live);
    }

    @Test
    void replacedPadDoesNotReceiveAnyCompensatingWrite() {
        String[] live = {"a", "b", null};
        boolean[] owner = {true};
        var plan = plan(live, () -> owner[0], (i, value) -> {
            live[i] = value;
            owner[0] = false;
        });
        assertThrows(IllegalStateException.class, plan::debit);
        assertFalse(plan.restore());
        assertArrayEquals(new String[] {null, "b", null}, live);
    }

    @Test
    void changedPreparationDoesNotRefundAnything() {
        String[] live = {"a", "b", null};
        var plan = plan(live, () -> true, (i, value) -> live[i] = value);
        live[1] = null;
        assertThrows(IllegalStateException.class, plan::debit);
        assertFalse(plan.restore());
        assertArrayEquals(new String[] {"a", null, null}, live);
    }

    @Test
    void writerThatThrowsAfterOwnDebitCanBeCompensatedOnce() {
        String[] live = {"a", "b", null};
        var plan = plan(live, () -> true, (i, value) -> {
            live[i] = value;
            if (i == 0 && value == null) throw new IllegalStateException("after write");
        });
        assertThrows(IllegalStateException.class, plan::debit);
        assertTrue(plan.restore());
        assertArrayEquals(new String[] {"a", "b", null}, live);
    }
}
