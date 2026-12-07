package io.github.addoncommunity.galactifun.core.managers;

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPOutputStream;
import org.junit.jupiter.api.Test;

class NativeRecoveryItemImageTest {
    private static byte[] item(boolean reverse, int count, int tag, int floatBits) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(bytes)) {
            out.writeByte(10); out.writeUTF("");
            if (!reverse) { out.writeByte(3); out.writeUTF("count"); out.writeInt(count); }
            out.writeByte(10); out.writeUTF("components");
            if (!reverse) { out.writeByte(tag); out.writeUTF("number"); out.writeInt(7); }
            out.writeByte(5); out.writeUTF("float"); out.writeInt(floatBits);
            if (reverse) { out.writeByte(tag); out.writeUTF("number"); out.writeInt(7); }
            out.writeByte(0);
            if (reverse) { out.writeByte(3); out.writeUTF("count"); out.writeInt(count); }
            out.writeByte(0);
        }
        return bytes.toByteArray();
    }

    private static byte[] gzip(byte[] bytes) throws IOException {
        var buffer = new ByteArrayOutputStream();
        try (var out = new GZIPOutputStream(buffer)) { out.write(bytes); }
        return buffer.toByteArray();
    }

    @Test
    void orderAndEnvelopeOnlyMayDiffer() throws IOException {
        byte[] a = item(false, 27, 3, 0x80000000);
        byte[] b = gzip(item(true, 27, 3, 0x80000000));
        assertEquals(NativeRecoveryItemImage.decode(a), NativeRecoveryItemImage.decode(b));
        assertNotEquals(NativeRecoveryItemImage.decode(a), NativeRecoveryItemImage.decode(item(true, 28, 3, 0x80000000)));
        assertNotEquals(NativeRecoveryItemImage.decode(a), NativeRecoveryItemImage.decode(item(true, 27, 5, 0x80000000)));
        assertNotEquals(NativeRecoveryItemImage.decode(a), NativeRecoveryItemImage.decode(item(true, 27, 3, 0)));
        assertThrows(IOException.class, () -> NativeRecoveryItemImage.decode(Arrays.copyOf(b, b.length + 1)));
        b[b.length - 8] ^= 1;
        assertThrows(IOException.class, () -> NativeRecoveryItemImage.decode(b));
        assertThrows(IOException.class, () -> NativeRecoveryItemImage.decode(Arrays.copyOf(a, a.length - 1)));
    }

    private static byte[] countedItem(int count, int nestedCount, int tag) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(bytes)) {
            out.writeByte(10); out.writeUTF("");
            out.writeByte(8); out.writeUTF("id"); out.writeUTF("minecraft:stone");
            out.writeByte(3); out.writeUTF("count"); out.writeInt(count);
            out.writeByte(10); out.writeUTF("components");
            out.writeByte(tag); out.writeUTF("count"); out.writeInt(nestedCount);
            out.writeByte(0); out.writeByte(0);
        }
        return bytes.toByteArray();
    }

    @Test
    void preparedNativeConservationIncludesExistingLandingAndRetainedPayload() throws IOException {
        var cargo = empty(36);
        cargo.put(0, countedItem(12, 4, 3));
        var before = empty(9);
        before.put(0, countedItem(5, 4, 3));
        var after = empty(9);
        after.put(0, gzip(countedItem(19, 4, 3)));
        var retained = List.of(countedItem(6, 4, 3));
        var overflow = List.of(countedItem(4, 4, 3));
        RocketRecoveryObservation.verifyPreparedConservation(conservationPlan(cargo, before, after, retained, overflow));

        // Loss, duplication, changed nested count and changed tag type all fail.
        after.put(0, countedItem(18, 4, 3));
        assertThrows(IOException.class, () -> RocketRecoveryObservation.verifyPreparedConservation(
                conservationPlan(cargo, before, after, retained, overflow)));
        after.put(0, countedItem(20, 4, 3));
        assertThrows(IOException.class, () -> RocketRecoveryObservation.verifyPreparedConservation(
                conservationPlan(cargo, before, after, retained, overflow)));
        after.put(0, countedItem(19, 5, 3));
        assertThrows(IOException.class, () -> RocketRecoveryObservation.verifyPreparedConservation(
                conservationPlan(cargo, before, after, retained, overflow)));
        after.put(0, countedItem(19, 4, 5));
        assertThrows(IOException.class, () -> RocketRecoveryObservation.verifyPreparedConservation(
                conservationPlan(cargo, before, after, retained, overflow)));
        after.put(0, countedItem(19, 4, 3));
        assertThrows(IOException.class, () -> RocketRecoveryObservation.verifyPreparedConservation(
                conservationPlan(cargo, before, after, List.of(), overflow)));
        cargo.remove(35);
        assertThrows(IOException.class, () -> RocketRecoveryObservation.verifyPreparedConservation(
                conservationPlan(cargo, before, after, retained, overflow)));
    }

    @Test
    void malformedOrLegacyConservationEvidenceCannotPass() throws IOException {
        var cargo = empty(36);
        var before = empty(9);
        var after = empty(9);
        var legacy = new RocketRecoveryImage.Image(new byte[] {1}, new byte[] {2}, new byte[] {3},
                slots(cargo), slots(before), slots(after), List.of());
        assertThrows(IOException.class, () -> RocketRecoveryObservation.verifyPreparedConservation(legacy));
        RocketRecoveryObservation.verifyPreparedConservation(conservationPlan(cargo, before, after, List.of(), List.of()));
        cargo.put(0, countedItem(0, 4, 3));
        assertThrows(IOException.class, () -> RocketRecoveryObservation.verifyPreparedConservation(
                conservationPlan(cargo, before, after, List.of(), List.of())));
        cargo.put(0, countedItem(-1, 4, 3));
        assertThrows(IOException.class, () -> RocketRecoveryObservation.verifyPreparedConservation(
                conservationPlan(cargo, before, after, List.of(), List.of())));
        cargo.put(0, new byte[] {1, 2});
        assertThrows(IOException.class, () -> RocketRecoveryObservation.verifyPreparedConservation(
                conservationPlan(cargo, before, after, List.of(), List.of())));
    }

    private static RocketRecoveryImage.Image conservationPlan(Map<Integer, byte[]> cargo, Map<Integer, byte[]> before,
            Map<Integer, byte[]> after, List<byte[]> retained, List<byte[]> overflow) {
        return new RocketRecoveryImage.Image(new byte[] {1}, new byte[] {2}, new byte[] {3},
                slots(cargo), slots(before), slots(after), overflow, java.util.Optional.of(retained));
    }

    @Test
    void journalRejectsNonconservedExplicitPayloadBeforeAdmissionAndAfterReopen(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path directory) throws Exception {
        var journal = new RocketRecoveryJournal(directory);
        var source = new RocketRecoveryJournal.Site(java.util.UUID.randomUUID(), 2, 80, -4);
        var destination = new RocketRecoveryJournal.Site(source.world(), 34, 79, -4);
        var attempt = java.util.UUID.randomUUID();
        var cargo = empty(36);
        cargo.put(0, countedItem(12, 4, 3));
        var before = empty(9);
        var after = empty(9);
        after.put(0, countedItem(12, 4, 3));
        byte[] valid = RocketRecoveryImage.encode(conservationPlan(cargo, before, after, List.of(), List.of()));
        after.put(0, countedItem(13, 4, 3));
        byte[] invalid = RocketRecoveryImage.encode(conservationPlan(cargo, before, after, List.of(), List.of()));
        assertThrows(IOException.class, () -> journal.prepare(
                new RocketRecoveryJournal.Receipt(source, destination, attempt, invalid)));
        assertFalse(journal.hasPending(source));
        assertTrue(journal.inspectPending().isEmpty());
        var receipt = new RocketRecoveryJournal.Receipt(source, destination, attempt, valid);
        journal.prepare(receipt);
        assertArrayEquals(valid, journal.readPending(source).image());
        assertEquals(1, RocketRecoveryJournal.inspectExisting(directory).size());

        // A correctly rechecksummed but nonconserved GFI2 plan must not pass
        // startup inspection. Preserve the original incident bytes; never
        // turn invalid evidence into an absent reservation.
        var pending = directory.resolve(source.world() + "_2_80_-4.pending");
        byte[] record = java.nio.file.Files.readAllBytes(pending);
        assertEquals(valid.length, invalid.length);
        int imageOffset = 4 + 2 * (16 + 3 * 4) + 16 + 4;
        assertArrayEquals(valid, Arrays.copyOfRange(record, imageOffset, record.length - 32));
        System.arraycopy(invalid, 0, record, imageOffset, invalid.length);
        byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                .digest(Arrays.copyOf(record, record.length - 32));
        System.arraycopy(digest, 0, record, record.length - 32, 32);
        java.nio.file.Files.write(pending, record);
        var reopened = new RocketRecoveryJournal(directory);
        assertTrue(reopened.hasPending(source));
        assertThrows(IOException.class, () -> reopened.readPending(source));
        assertThrows(IOException.class, () -> RocketRecoveryJournal.inspectExisting(directory));
        assertThrows(IOException.class, () -> reopened.isReserved(destination));
        assertThrows(IOException.class, () -> reopened.prepare(new RocketRecoveryJournal.Receipt(
                new RocketRecoveryJournal.Site(source.world(), 100, 80, 100),
                new RocketRecoveryJournal.Site(source.world(), 132, 79, 100),
                java.util.UUID.randomUUID(), valid)));
        assertArrayEquals(record, java.nio.file.Files.readAllBytes(pending));
        try (var entries = java.nio.file.Files.list(directory)) {
            assertEquals(1, entries.count());
        }
    }

    @Test
    void duplicateCompoundKeyAndExcessiveExpansionAreRejected() throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(bytes)) {
            out.writeByte(10); out.writeUTF("");
            for (int i = 0; i < 2; i++) { out.writeByte(3); out.writeUTF("same"); out.writeInt(i); }
            out.writeByte(0);
        }
        assertThrows(IOException.class, () -> NativeRecoveryItemImage.decode(bytes.toByteArray()));
        assertThrows(IOException.class, () -> NativeRecoveryItemImage.decode(gzip(new byte[1024 * 1024 + 1])));
    }

    private static Map<Integer, byte[]> empty(int n) {
        var result = new LinkedHashMap<Integer, byte[]>();
        for (int i = 0; i < n; i++) result.put(i, new byte[0]);
        return result;
    }

    private static List<RocketRecoveryImage.Slot> slots(Map<Integer, byte[]> values) {
        return values.entrySet().stream().map(e -> new RocketRecoveryImage.Slot(e.getKey(), e.getValue())).toList();
    }

    @Test
    void nativeObservationDoesNotWeakenExactModeOrMissingAndChangedSlots() throws IOException {
        var cargo = empty(36);
        cargo.put(0, item(false, 27, 3, 0));
        var before = empty(9);
        var after = empty(9);
        after.put(0, cargo.get(0));
        byte[] plan = RocketRecoveryImage.encode(new RocketRecoveryImage.Image(
                new byte[] {1}, new byte[] {2}, new byte[] {3}, slots(cargo), slots(before), slots(after), List.of()));
        var actual = empty(9);
        actual.put(0, gzip(item(true, 27, 3, 0)));
        assertEquals(RocketRecoveryObservation.State.DIFFERENT,
                RocketRecoveryObservation.compare(plan, empty(36), actual).landing().state());
        assertEquals(RocketRecoveryObservation.State.AFTER_ONLY,
                RocketRecoveryObservation.compareNative(plan, empty(36), actual).landing().state());
        actual.put(0, item(true, 28, 3, 0));
        assertEquals(RocketRecoveryObservation.State.DIFFERENT,
                RocketRecoveryObservation.compareNative(plan, empty(36), actual).landing().state());
        actual.remove(0);
        assertEquals(RocketRecoveryObservation.State.INCOMPLETE,
                RocketRecoveryObservation.compareNative(plan, empty(36), actual).landing().state());
        actual.put(0, new byte[] {1});
        assertThrows(IOException.class, () -> RocketRecoveryObservation.compareNative(plan, empty(36), actual));
    }
}
