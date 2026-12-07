package io.github.addoncommunity.galactifun.core.managers;

import static org.junit.jupiter.api.Assertions.*;
import static io.github.addoncommunity.galactifun.core.managers.RocketRecoveryObservation.State.*;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class RocketRecoveryObservationTest {
    private static Map<Integer, byte[]> slots(int count, byte value) {
        var result = new LinkedHashMap<Integer, byte[]>();
        for (int i = 0; i < count; i++) result.put(i, value == 0 ? new byte[0] : new byte[] {value, (byte) i});
        return result;
    }

    private static List<RocketRecoveryImage.Slot> images(Map<Integer, byte[]> values) {
        var result = new ArrayList<RocketRecoveryImage.Slot>();
        values.forEach((index, item) -> result.add(new RocketRecoveryImage.Slot(index, item)));
        return result;
    }

    private static byte[] plan(Map<Integer, byte[]> cargo, Map<Integer, byte[]> before,
                               Map<Integer, byte[]> after) throws IOException {
        return RocketRecoveryImage.encode(new RocketRecoveryImage.Image(
                new byte[] {1}, new byte[] {2}, new byte[] {3},
                images(cargo), images(before), images(after), List.of()));
    }

    @Test
    void exactBeforeAfterAndMixedRemainDistinct() throws IOException {
        var cargo = slots(36, (byte) 1);
        var empty = slots(36, (byte) 0);
        var before = slots(27, (byte) 0);
        var after = slots(27, (byte) 2);
        byte[] image = plan(cargo, before, after);
        var initial = RocketRecoveryObservation.compare(image, cargo, before);
        assertEquals(BEFORE_ONLY, initial.cargo().state());
        assertEquals(BEFORE_ONLY, initial.landing().state());
        var delivered = RocketRecoveryObservation.compare(image, empty, after);
        assertEquals(AFTER_ONLY, delivered.cargo().state());
        assertEquals(AFTER_ONLY, delivered.landing().state());
        empty.put(7, cargo.get(7));
        after.put(15, before.get(15));
        var partial = RocketRecoveryObservation.compare(image, empty, after);
        assertEquals(MIXED, partial.cargo().state());
        assertEquals(MIXED, partial.landing().state());
        assertEquals(RocketRecoveryObservation.Match.BEFORE, partial.cargo().matches().get(7));
        assertEquals(RocketRecoveryObservation.Match.AFTER, partial.landing().matches().get(14));
        assertThrows(UnsupportedOperationException.class, () -> partial.cargo().matches().clear());
    }

    @Test
    void missingExtraAndForeignNeverCountAsEmptyOrMatching() throws IOException {
        var cargo = slots(36, (byte) 0);
        var before = slots(27, (byte) 0);
        var after = slots(27, (byte) 0);
        byte[] image = plan(cargo, before, after);
        var unchanged = RocketRecoveryObservation.compare(image, cargo, after);
        assertEquals(BEFORE_AND_AFTER, unchanged.cargo().state());
        assertEquals(BEFORE_AND_AFTER, unchanged.landing().state());
        cargo.remove(7);
        cargo.put(36, new byte[0]);
        after.put(12, new byte[] {99});
        var foreign = RocketRecoveryObservation.compare(image, cargo, after);
        assertEquals(INCOMPLETE, foreign.cargo().state());
        assertEquals(DIFFERENT, foreign.landing().state());
        assertEquals(RocketRecoveryObservation.Match.MISSING, foreign.cargo().matches().get(7));
        assertEquals(RocketRecoveryObservation.Match.UNEXPECTED, foreign.cargo().matches().get(36));
        assertEquals(RocketRecoveryObservation.Match.DIFFERENT, foreign.landing().matches().get(12));
        assertThrows(IOException.class, () -> RocketRecoveryObservation.compare(
                plan(cargo, before, before), cargo, before));
    }
}
