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
        return compareInternal(preparedImage, cargo, landing, false);
    }

    /**
     * Read-only saved-world comparison, using all typed NBT fields instead of
     * serialization order. Malformed/unsupported images fail the entire call.
     * Original exact-byte comparison remains available for live observations.
     * Neither mode authorizes any recovery mutation.
     */
    public static Report compareNative(byte[] preparedImage, Map<Integer, byte[]> cargo,
                                       Map<Integer, byte[]> landing) throws IOException {
        return compareInternal(preparedImage, cargo, landing, true);
    }

    private static Report compareInternal(byte[] preparedImage, Map<Integer, byte[]> cargo,
                                          Map<Integer, byte[]> landing, boolean nativeImages) throws IOException {
        RocketRecoveryImage.Image image = RocketRecoveryImage.decode(preparedImage);
        Map<Integer, byte[]> cargoBefore = byIndex(image.cargo());
        if (cargoBefore.size() != CARGO_SLOTS) throw new IOException("Incomplete physical cargo plan");
        Map<Integer, byte[]> cargoAfter = new LinkedHashMap<>();
        for (int i = 0; i < CARGO_SLOTS; i++) {
            if (!cargoBefore.containsKey(i)) throw new IOException("Invalid physical cargo plan");
            cargoAfter.put(i, new byte[0]);
        }
        return new Report(compareSlots(cargoBefore, cargoAfter, cargo, nativeImages),
                compareSlots(byIndex(image.before()), byIndex(image.after()), landing, nativeImages));
    }

    /**
     * Read-only algebraic check of the prepared native GFI2 plan, not of a
     * live or saved world. Cargo + retained payload + existing landing must
     * equal planned landing + overflow for every full typed unit identity.
     * Only the root count is separated from identity; all nested data remains
     * exact. GFI1 lacks independent retained payload and cannot prove this.
     */
    public static void verifyPreparedConservation(RocketRecoveryImage.Image image) throws IOException {
        var retained = image.retainedPayload().orElseThrow(
                () -> new IOException("Recovery plan lacks explicit retained payload"));
        Map<Integer, byte[]> cargo = byIndex(image.cargo());
        if (cargo.size() != CARGO_SLOTS) throw new IOException("Incomplete physical cargo plan");
        var balance = new ConservationBalance();
        for (int i = 0; i < CARGO_SLOTS; i++) {
            if (!cargo.containsKey(i)) throw new IOException("Invalid physical cargo plan");
            balance.add(cargo.get(i), 1);
        }
        for (byte[] item : retained) balance.add(item, 1);
        for (var slot : image.before()) balance.add(slot.item(), 1);
        for (var slot : image.after()) balance.add(slot.item(), -1);
        for (byte[] item : image.overflow()) balance.add(item, -1);
        if (!balance.quantities.isEmpty()) throw new IOException("Prepared native cargo plan is not conserved");
    }

    private static final class ConservationBalance {
        // The encoded journal is bounded, but compressed item images can expand.
        // Refuse excessive aggregate expansion instead of retaining an unbounded map.
        private static final long MAX_EXPANDED = 32L * 1024 * 1024;
        private long expanded;
        private final Map<Object, Long> quantities = new LinkedHashMap<>();

        void add(byte[] bytes, int sign) throws IOException {
            if (bytes.length == 0) return;
            var item = NativeRecoveryItemImage.counted(bytes);
            expanded += item.expandedBytes();
            if (expanded > MAX_EXPANDED) throw new IOException("Prepared native cargo conservation budget exceeded");
            long next = quantities.getOrDefault(item.identity(), 0L) + sign * (long) item.count();
            if (next == 0) quantities.remove(item.identity());
            else quantities.put(item.identity(), next);
        }
    }

    private static Map<Integer, byte[]> byIndex(List<RocketRecoveryImage.Slot> slots) {
        Map<Integer, byte[]> result = new LinkedHashMap<>();
        for (var slot : slots) result.put(slot.index(), slot.item());
        return result;
    }

    private static Slots compareSlots(Map<Integer, byte[]> before, Map<Integer, byte[]> after,
                                      Map<Integer, byte[]> actual, boolean nativeImages) throws IOException {
        Map<Integer, Match> matches = new LinkedHashMap<>();
        for (int index : before.keySet()) {
            Object beforeImage = nativeImages ? NativeRecoveryItemImage.decode(before.get(index)) : null;
            Object afterImage = nativeImages ? NativeRecoveryItemImage.decode(after.get(index)) : null;
            byte[] observed = actual.get(index);
            if (observed == null) {
                matches.put(index, Match.MISSING);
                continue;
            }
            Object observedImage = nativeImages ? NativeRecoveryItemImage.decode(observed) : null;
            boolean b = nativeImages ? beforeImage.equals(observedImage) : Arrays.equals(before.get(index), observed);
            boolean a = nativeImages ? afterImage.equals(observedImage) : Arrays.equals(after.get(index), observed);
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
