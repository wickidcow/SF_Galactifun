package io.github.addoncommunity.galactifun.core.managers;

import java.io.IOException;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Read-only comparison of detached physical-slot images. This is evidence, not a
 * recovery decision: it cannot prove block identity, saved-world ordering, entity
 * persistence or whether an item was consumed after the recorded transfer.
 */
public final class RocketRecoveryObservation {
    private static final int CARGO_SLOTS = 36;

    private RocketRecoveryObservation() {}

    public enum Match { BEFORE, AFTER, BOTH, DIFFERENT, MISSING, UNEXPECTED }

    public enum State { BEFORE_ONLY, AFTER_ONLY, BEFORE_AND_AFTER, MIXED, DIFFERENT, INCOMPLETE }

    public record Slots(State state, Map<Integer, Match> matches) {
        public Slots {
            matches = Map.copyOf(matches);
        }
    }

    public record Report(Slots cargo, Slots landing) {}

    /**
     * The caller supplies detached snapshots from the owner thread, not a live
     * inventory or an async Bukkit accessor. Empty slots must be explicit zero-length
     * arrays. Missing keys are never equivalent to empty slots. The caller must
     * independently verify source/pad/landing identities and never use this report
     * as authority for replay, refund, completion or unlocking.
     */
    public static Report compare(byte[] preparedImage, Map<Integer, byte[]> cargo,
                                 Map<Integer, byte[]> landing) throws IOException {
        RocketRecoveryImage.Image image = RocketRecoveryImage.decode(preparedImage);
        Map<Integer, byte[]> cargoBefore = byIndex(image.cargo());
        if (cargoBefore.size() != CARGO_SLOTS) throw new IOException("Incomplete physical cargo plan");
        Map<Integer, byte[]> cargoAfter = new LinkedHashMap<>();
        for (int i = 0; i < CARGO_SLOTS; i++) {
            if (!cargoBefore.containsKey(i)) throw new IOException("Invalid physical cargo plan");
            cargoAfter.put(i, new byte[0]);
        }
        return new Report(compareSlots(cargoBefore, cargoAfter, cargo),
                compareSlots(byIndex(image.before()), byIndex(image.after()), landing));
    }

    private static Map<Integer, byte[]> byIndex(List<RocketRecoveryImage.Slot> slots) {
        Map<Integer, byte[]> result = new LinkedHashMap<>();
        for (var slot : slots) result.put(slot.index(), slot.item());
        return result;
    }

    private static Slots compareSlots(Map<Integer, byte[]> before, Map<Integer, byte[]> after,
                                      Map<Integer, byte[]> actual) {
        Map<Integer, Match> matches = new LinkedHashMap<>();
        for (int index : before.keySet()) {
            byte[] observed = actual.get(index);
            if (observed == null) {
                matches.put(index, Match.MISSING);
                continue;
            }
            boolean b = Arrays.equals(before.get(index), observed);
            boolean a = Arrays.equals(after.get(index), observed);
            matches.put(index, b && a ? Match.BOTH : b ? Match.BEFORE : a ? Match.AFTER : Match.DIFFERENT);
        }
        for (Integer index : actual.keySet()) {
            if (!before.containsKey(index)) matches.put(index, Match.UNEXPECTED);
        }
        var values = matches.values();
        State state;
        if (values.contains(Match.MISSING) || values.contains(Match.UNEXPECTED)) state = State.INCOMPLETE;
        else if (values.contains(Match.DIFFERENT)) state = State.DIFFERENT;
        else if (values.contains(Match.BEFORE) && values.contains(Match.AFTER)) state = State.MIXED;
        else if (values.contains(Match.BEFORE)) state = State.BEFORE_ONLY;
        else if (values.contains(Match.AFTER)) state = State.AFTER_ONLY;
        else state = State.BEFORE_AND_AFTER;
        return new Slots(state, matches);
    }
}
