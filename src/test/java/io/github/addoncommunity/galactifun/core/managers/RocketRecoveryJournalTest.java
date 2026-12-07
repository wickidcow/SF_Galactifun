package io.github.addoncommunity.galactifun.core.managers;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.github.addoncommunity.galactifun.core.managers.RocketRecoveryJournal.Outcome;
import io.github.addoncommunity.galactifun.core.managers.RocketRecoveryJournal.Receipt;
import io.github.addoncommunity.galactifun.core.managers.RocketRecoveryJournal.Site;

class RocketRecoveryJournalTest {
    @TempDir Path directory;
    private final Site source = new Site(UUID.randomUUID(), Integer.MIN_VALUE, -64, Integer.MAX_VALUE);
    private final Site destination = new Site(UUID.randomUUID(), -100, 320, 200);
    private final byte[] bytes = {0, 1, 2, -1, 0, 99};

    private Path pending(Site site) {
        return directory.resolve(site.world() + "_" + site.x() + "_" + site.y() + "_" + site.z() + ".pending");
    }

    @Test
    void reopenedJournalKeepsExactIdentityAndOutcomeDoesNotUnlock() throws Exception {
        var journal = new RocketRecoveryJournal(directory);
        var receipt = new Receipt(source, destination, UUID.randomUUID(), bytes);
        assertFalse(journal.hasPending(source));
        journal.prepare(receipt);
        var reopened = new RocketRecoveryJournal(directory);
        var actual = reopened.readPending(source);
        assertEquals(source, actual.source());
        assertEquals(destination, actual.destination());
        assertEquals(receipt.attempt(), actual.attempt());
        assertArrayEquals(bytes, actual.image());
        assertThrows(FileAlreadyExistsException.class, () -> reopened.prepare(receipt));
        assertThrows(IOException.class, () -> reopened.recordOutcome(
                new Receipt(source, destination, UUID.randomUUID(), bytes), Outcome.COMMITTED_IN_MEMORY));
        reopened.recordOutcome(receipt, Outcome.UNCERTAIN);
        assertThrows(FileAlreadyExistsException.class, () -> reopened.recordOutcome(receipt, Outcome.COMMITTED_IN_MEMORY));
        assertTrue(new RocketRecoveryJournal(directory).hasPending(source));
        assertArrayEquals(bytes, reopened.readPending(source).image());
    }

    @Test
    void offlineDiagnosticRequiresExistingEvidenceAndNeverChangesIt() throws Exception {
        Path absent = directory.resolve("absent");
        assertThrows(IOException.class, () -> RocketRecoveryJournal.inspectExisting(absent));
        assertFalse(Files.exists(absent));
        var journal = new RocketRecoveryJournal(directory);
        var receipt = new Receipt(source, destination, UUID.randomUUID(), bytes);
        journal.prepare(receipt);
        journal.recordOutcome(receipt, Outcome.UNCERTAIN);
        var original = new java.util.TreeMap<Path, byte[]>();
        try (var entries = Files.list(directory)) {
            for (Path file : entries.toList()) original.put(file, Files.readAllBytes(file));
        }
        var summaries = RocketRecoveryJournal.inspectExisting(directory);
        assertEquals(1, summaries.size());
        assertEquals(receipt.attempt(), summaries.getFirst().attempt());
        var detail = RocketRecoveryJournal.inspectExisting(directory, source).orElseThrow();
        assertArrayEquals(bytes, detail.receipt().image());
        assertEquals(Optional.of(Outcome.UNCERTAIN), detail.outcome());
        assertTrue(detail.overflow().isEmpty());
        assertTrue(RocketRecoveryJournal.inspectExisting(directory, destination).isEmpty());
        detail.receipt().image()[0] = 42;
        assertArrayEquals(bytes, detail.receipt().image());
        try (var entries = Files.list(directory)) {
            assertEquals(original.keySet(), new java.util.TreeSet<>(entries.toList()));
        }
        for (var entry : original.entrySet()) assertArrayEquals(entry.getValue(), Files.readAllBytes(entry.getKey()));
        Path orphan = directory.resolve("unrecognized");
        Files.write(orphan, new byte[] {7});
        assertThrows(IOException.class, () -> RocketRecoveryJournal.inspectExisting(directory));
        assertThrows(IOException.class, () -> RocketRecoveryJournal.inspectExisting(directory, source));
        assertThrows(IOException.class, () -> RocketRecoveryJournal.inspectExisting(directory, destination));
        assertArrayEquals(new byte[] {7}, Files.readAllBytes(orphan));
        for (var entry : original.entrySet()) assertArrayEquals(entry.getValue(), Files.readAllBytes(entry.getKey()));
    }

    @Test
    void corruptAndMisnamedEvidenceNeverBecomeFresh() throws Exception {
        var journal = new RocketRecoveryJournal(directory);
        var receipt = new Receipt(source, destination, UUID.randomUUID(), bytes);
        journal.prepare(receipt);
        var other = new Site(source.world(), 1, 2, 3);
        Files.copy(pending(source), pending(other));
        assertTrue(journal.hasPending(other));
        assertThrows(IOException.class, () -> journal.readPending(other));
        byte[] corrupt = Files.readAllBytes(pending(source));
        corrupt[corrupt.length - 1] ^= 1;
        Files.write(pending(source), corrupt);
        assertTrue(journal.hasPending(source));
        assertThrows(IOException.class, () -> journal.readPending(source));
        assertThrows(FileAlreadyExistsException.class, () -> journal.prepare(receipt));
        Files.write(pending(source), new byte[] {0});
        assertTrue(journal.hasPending(source));
        assertThrows(IOException.class, () -> journal.readPending(source));
    }

    private static byte[] nativeHeader(Site site) {
        return java.nio.ByteBuffer.allocate(32).putInt(0x47464232)
                .putLong(site.world().getMostSignificantBits()).putLong(site.world().getLeastSignificantBits())
                .putInt(site.x()).putInt(site.y()).putInt(site.z()).array();
    }

    private static byte[] nativePlan(byte[] rocket, byte[] pad, byte[] landing) throws IOException {
        var slots = java.util.stream.IntStream.range(0, 9)
                .mapToObj(i -> new RocketRecoveryImage.Slot(i, new byte[0])).toList();
        return RocketRecoveryImage.encode(new RocketRecoveryImage.Image(
                rocket, pad, landing, java.util.List.of(), slots, slots, java.util.List.of()));
    }

    @Test
    void nativeBlockHeadersMustMatchEveryReservedSiteBeforeAdmission() throws Exception {
        var journal = new RocketRecoveryJournal(directory);
        var pad = new Site(source.world(), source.x(), source.y() - 1, source.z());
        var unrelated = new Site(destination.world(), destination.x() + 1, destination.y(), destination.z());
        byte[] rocket = nativeHeader(source);
        byte[] launchPad = nativeHeader(pad);
        byte[] landing = nativeHeader(destination);
        for (byte[] image : java.util.List.of(
                nativePlan(nativeHeader(unrelated), launchPad, landing),
                nativePlan(rocket, nativeHeader(source), landing),
                nativePlan(rocket, launchPad, nativeHeader(unrelated)),
                nativePlan(rocket, launchPad, new byte[] {1}),
                nativePlan(rocket, launchPad, java.util.Arrays.copyOf(landing, 12)))) {
            assertThrows(IOException.class, () -> journal.prepare(new Receipt(source, destination, UUID.randomUUID(), image)));
            assertFalse(journal.hasPending(source));
            assertTrue(journal.inspectPending().isEmpty());
        }
        byte[] exact = nativePlan(rocket, launchPad, landing);
        assertThrows(IOException.class, () -> journal.prepare(new Receipt(source, unrelated, UUID.randomUUID(), exact)));
        var receipt = new Receipt(source, destination, UUID.randomUUID(), exact);
        journal.prepare(receipt);
        assertArrayEquals(exact, new RocketRecoveryJournal(directory).readPending(source).image());
        assertTrue(journal.isReserved(pad));
        assertTrue(journal.isReserved(destination));
    }

    @Test
    void rechecksummedOuterDestinationSubstitutionFailsClosedAfterReopen() throws Exception {
        var journal = new RocketRecoveryJournal(directory);
        var pad = new Site(source.world(), source.x(), source.y() - 1, source.z());
        var receipt = new Receipt(source, destination, UUID.randomUUID(),
                nativePlan(nativeHeader(source), nativeHeader(pad), nativeHeader(destination)));
        journal.prepare(receipt);
        Path file = pending(source);
        byte[] original = Files.readAllBytes(file);
        byte[] changed = original.clone();
        // GFR1: magic, source (28 bytes), destination world UUID then signed X.
        java.nio.ByteBuffer.wrap(changed).putInt(4 + 28 + 16, destination.x() + 1);
        byte[] body = java.util.Arrays.copyOf(changed, changed.length - 32);
        byte[] checksum = java.security.MessageDigest.getInstance("SHA-256").digest(body);
        System.arraycopy(checksum, 0, changed, body.length, checksum.length);
        Files.write(file, changed);
        var reopened = new RocketRecoveryJournal(directory);
        assertTrue(reopened.hasPending(source));
        assertThrows(IOException.class, () -> reopened.readPending(source));
        assertThrows(IOException.class, reopened::inspectPending);
        assertThrows(IOException.class, () -> reopened.isReserved(destination));
        assertArrayEquals(changed, Files.readAllBytes(file));
        Files.write(file, original);
        assertArrayEquals(receipt.image(), reopened.readPending(source).image());
    }

    @Test
    void competingAttemptsCannotOverwriteEachOther() throws Exception {
        var first = new RocketRecoveryJournal(directory);
        var second = new RocketRecoveryJournal(directory);
        var gate = new CountDownLatch(1);
        var a = new Receipt(source, destination, UUID.randomUUID(), bytes);
        var b = new Receipt(source, destination, UUID.randomUUID(), new byte[] {9});
        try (var executor = Executors.newFixedThreadPool(2)) {
            var x = executor.submit(() -> prepare(first, a, gate));
            var y = executor.submit(() -> prepare(second, b, gate));
            gate.countDown();
            boolean acceptedA = x.get();
            boolean acceptedB = y.get();
            assertNotEquals(acceptedA, acceptedB);
            var stored = first.readPending(source);
            assertEquals(acceptedA ? a.attempt() : b.attempt(), stored.attempt());
            assertArrayEquals(acceptedA ? a.image() : b.image(), stored.image());
        }
    }

    @Test
    void imagesAreDefensiveCopiesAndBounded() {
        var input = bytes.clone();
        var receipt = new Receipt(source, destination, UUID.randomUUID(), input);
        input[0] = 9;
        receipt.image()[1] = 9;
        assertArrayEquals(bytes, receipt.image());
        assertThrows(IllegalArgumentException.class, () -> new Receipt(source, destination, UUID.randomUUID(), new byte[0]));
        assertThrows(IllegalArgumentException.class, () -> new Receipt(source, destination, UUID.randomUUID(),
                new byte[16 * 1024 * 1024 + 1]));
    }

    @Test
    void outcomeInspectionRejectsCorruptionAndNeverUnlocks() throws Exception {
        var journal = new RocketRecoveryJournal(directory);
        var receipt = new Receipt(source, destination, UUID.randomUUID(), bytes);
        journal.prepare(receipt);
        assertTrue(journal.readOutcome(receipt).isEmpty());
        journal.recordOutcome(receipt, Outcome.ROLLED_BACK_IN_MEMORY);
        assertEquals(Outcome.ROLLED_BACK_IN_MEMORY, journal.readOutcome(receipt).orElseThrow());
        Path outcome = directory.resolve(source.world() + "_" + source.x() + "_" + source.y() + "_" + source.z()
                + "_" + receipt.attempt() + ".outcome");
        byte[] original = Files.readAllBytes(outcome);
        for (int length = 0; length < original.length; length++) {
            Files.write(outcome, java.util.Arrays.copyOf(original, length));
            assertThrows(IOException.class, () -> journal.readOutcome(receipt));
        }
        Files.write(outcome, original);
        assertTrue(new RocketRecoveryJournal(directory).hasPending(source));
        assertThrows(IOException.class, () -> journal.readOutcome(
                new Receipt(source, destination, UUID.randomUUID(), bytes)));
    }

    @Test
    void initializationRequiresExistingTrustedParentAndNeverCreatesAncestors() throws Exception {
        Path missing = directory.resolve("unprovisioned");
        Path nested = missing.resolve("journal");
        assertThrows(IOException.class, () -> new RocketRecoveryJournal(nested));
        assertFalse(Files.exists(missing));
        Path file = directory.resolve("not-a-directory");
        byte[] original = {7, 8, 9};
        Files.write(file, original);
        assertThrows(IOException.class, () -> new RocketRecoveryJournal(file.resolve("journal")));
        assertArrayEquals(original, Files.readAllBytes(file));
        Files.createDirectory(missing);
        var journal = new RocketRecoveryJournal(nested);
        var receipt = new Receipt(source, destination, UUID.randomUUID(), bytes);
        journal.prepare(receipt);
        assertArrayEquals(bytes, new RocketRecoveryJournal(nested).readPending(source).image());
    }

    @Test
    void vanishedJournalDirectoryIsNotAnAbsentReservation() throws Exception {
        Path nested = directory.resolve("journal");
        var journal = new RocketRecoveryJournal(nested);
        assertFalse(journal.hasPending(source));
        Files.move(nested, directory.resolve("displaced"));
        assertThrows(IOException.class, () -> journal.hasPending(source));
    }

    @Test
    void startupInventoryValidatesEveryReceiptAndRetainsAllOutcomes() throws Exception {
        var journal = new RocketRecoveryJournal(directory);
        var receipt = new Receipt(source, destination, UUID.randomUUID(), bytes);
        var other = new Receipt(new Site(source.world(), 1, 2, 3),
                new Site(destination.world(), 1, 2, 3), UUID.randomUUID(), bytes);
        assertTrue(journal.inspectPending().isEmpty());
        journal.prepare(receipt);
        journal.prepare(other);
        journal.recordOutcome(receipt, Outcome.COMMITTED_IN_MEMORY);
        var summaries = new RocketRecoveryJournal(directory).inspectPending();
        assertEquals(2, summaries.size());
        assertTrue(summaries.contains(new RocketRecoveryJournal.PendingSummary(
                source, destination, receipt.attempt(), Optional.of(Outcome.COMMITTED_IN_MEMORY))));
        assertTrue(summaries.contains(new RocketRecoveryJournal.PendingSummary(
                other.source(), other.destination(), other.attempt(), Optional.empty())));
        assertTrue(journal.hasPending(source));
        assertTrue(journal.hasPending(other.source()));
        Files.write(pending(other.source()), new byte[] {1});
        assertThrows(IOException.class, journal::inspectPending);
        Files.delete(pending(other.source()));
        Files.delete(pending(source)); // deliberately orphan the outcome on this disposable fixture
        assertThrows(IOException.class, journal::inspectPending);
    }

    @Test
    void crossSiteReservationsSurviveOutcomeAndRejectConflictingAdmissions() throws Exception {
        var journal = new RocketRecoveryJournal(directory);
        var receipt = new Receipt(source, destination, UUID.randomUUID(), bytes);
        var pad = new Site(source.world(), source.x(), source.y() - 1, source.z());
        var unrelated = new Site(source.world(), 10, 20, 30);
        var otherDestination = new Site(destination.world(), 12, 34, 56);
        journal.prepare(receipt);
        journal.recordOutcome(receipt, Outcome.COMMITTED_IN_MEMORY);
        var reopened = new RocketRecoveryJournal(directory);
        for (Site site : java.util.List.of(source, pad, destination)) {
            assertTrue(reopened.isReserved(site));
            assertThrows(FileAlreadyExistsException.class, () -> reopened.prepare(
                    new Receipt(unrelated, site, UUID.randomUUID(), bytes)));
            assertThrows(FileAlreadyExistsException.class, () -> reopened.prepare(
                    new Receipt(site, otherDestination, UUID.randomUUID(), bytes)));
        }
        var aboveDestination = new Site(destination.world(), destination.x(), destination.y() + 1, destination.z());
        assertThrows(FileAlreadyExistsException.class, () -> reopened.prepare(
                new Receipt(aboveDestination, otherDestination, UUID.randomUUID(), bytes)));
        assertThrows(IOException.class, () -> reopened.prepare(
                new Receipt(unrelated, otherDestination, receipt.attempt(), bytes)));
        assertFalse(reopened.isReserved(unrelated));
        assertThrows(IOException.class, () -> reopened.prepare(
                new Receipt(unrelated, unrelated, UUID.randomUUID(), bytes)));
        reopened.prepare(new Receipt(unrelated, otherDestination, UUID.randomUUID(), bytes));
        assertEquals(2, reopened.inspectPending().size());
        assertArrayEquals(bytes, reopened.readPending(source).image());
    }

    @Test
    void competingDifferentSourcesForSameDestinationAdmitExactlyOne() throws Exception {
        var first = new RocketRecoveryJournal(directory);
        var second = new RocketRecoveryJournal(directory);
        var gate = new CountDownLatch(1);
        var other = new Site(source.world(), 10, 20, 30);
        var a = new Receipt(source, destination, UUID.randomUUID(), bytes);
        var b = new Receipt(other, destination, UUID.randomUUID(), new byte[] {9});
        try (var executor = Executors.newFixedThreadPool(2)) {
            var x = executor.submit(() -> prepare(first, a, gate));
            var y = executor.submit(() -> prepare(second, b, gate));
            gate.countDown();
            boolean acceptedA = x.get();
            boolean acceptedB = y.get();
            assertNotEquals(acceptedA, acceptedB);
            assertEquals(1, first.inspectPending().size());
            assertEquals(acceptedA, first.hasPending(source));
            assertEquals(acceptedB, first.hasPending(other));
            assertTrue(second.isReserved(destination));
        }
    }

    @Test
    void conflictingLegacyRecordsAndCorruptForeignReceiptsFailClosed() throws Exception {
        Path main = Files.createDirectory(directory.resolve("main"));
        Path independent = Files.createDirectory(directory.resolve("independent"));
        var journal = new RocketRecoveryJournal(main);
        var otherJournal = new RocketRecoveryJournal(independent);
        var other = new Site(source.world(), 10, 20, 30);
        var fresh = new Site(source.world(), 40, 50, 60);
        var remote = new Site(destination.world(), 12, 34, 56);
        journal.prepare(new Receipt(source, destination, UUID.randomUUID(), bytes));
        otherJournal.prepare(new Receipt(other, destination, UUID.randomUUID(), bytes));
        Path conflict = main.resolve(pending(other).getFileName());
        Files.copy(independent.resolve(conflict.getFileName()), conflict);
        assertThrows(IOException.class, journal::inspectPending);
        assertThrows(IOException.class, () -> journal.isReserved(fresh));
        assertThrows(IOException.class, () -> journal.prepare(new Receipt(fresh, remote, UUID.randomUUID(), bytes)));
        assertFalse(journal.hasPending(fresh));
        Files.write(conflict, new byte[] {1});
        assertThrows(IOException.class, () -> journal.prepare(new Receipt(fresh, remote, UUID.randomUUID(), bytes)));
        assertFalse(journal.hasPending(fresh));
        assertTrue(journal.hasPending(other));
    }

    @Test
    void oversizedInspectionFailsClosedWithoutDeletingOrAdmitting() throws Exception {
        var journal = new RocketRecoveryJournal(directory);
        var receipt = new Receipt(source, destination, UUID.randomUUID(), bytes);
        journal.prepare(receipt);
        byte[] original = Files.readAllBytes(pending(source));
        for (int i = 0; i < RocketRecoveryJournal.MAX_INSPECTION_ENTRIES; i++) {
            Files.createFile(directory.resolve("extra-" + i));
        }
        var fresh = new Site(source.world(), 11, 22, 33);
        assertThrows(IOException.class, journal::inspectPending);
        assertThrows(IOException.class, () -> journal.isReserved(fresh));
        assertThrows(IOException.class, () -> journal.prepare(new Receipt(fresh, destination, UUID.randomUUID(), bytes)));
        assertFalse(journal.hasPending(fresh));
        assertArrayEquals(original, Files.readAllBytes(pending(source)));
        try (var entries = Files.list(directory)) {
            assertEquals(RocketRecoveryJournal.MAX_INSPECTION_ENTRIES + 1L, entries.count());
        }
    }

    private Receipt projectedReceipt(int overflowCount) throws IOException {
        var slots = java.util.stream.IntStream.range(0, 9)
                .mapToObj(i -> new RocketRecoveryImage.Slot(i, new byte[0])).toList();
        var overflow = java.util.stream.IntStream.range(0, overflowCount)
                .mapToObj(i -> new byte[] {7}).toList();
        return new Receipt(source, destination, UUID.randomUUID(), RocketRecoveryImage.encode(
                new RocketRecoveryImage.Image(bytes, bytes, bytes, java.util.List.of(), slots, slots, overflow)));
    }

    @Test
    void projectedOverflowCapacityIsReservedBeforeAnyWrite() throws Exception {
        var journal = new RocketRecoveryJournal(directory);
        var oversized = projectedReceipt(RocketRecoveryJournal.MAX_INSPECTION_ENTRIES / 2);
        IOException rejected = assertThrows(IOException.class, () -> journal.prepare(oversized));
        assertTrue(rejected.getMessage().contains("projected capacity"));
        assertFalse(journal.hasPending(source));
        assertTrue(journal.inspectPending().isEmpty());
        try (var entries = Files.list(directory)) { assertEquals(0, entries.count()); }

        var exact = projectedReceipt((RocketRecoveryJournal.MAX_INSPECTION_ENTRIES - 2) / 2);
        journal.prepare(exact);
        byte[] original = Files.readAllBytes(pending(source));
        var reopened = new RocketRecoveryJournal(directory);
        var fresh = new Site(source.world(), 11, 22, 33);
        var remote = new Site(destination.world(), 21, 32, 43);
        IOException blocked = assertThrows(IOException.class, () -> reopened.prepare(
                new Receipt(fresh, remote, UUID.randomUUID(), bytes)));
        assertTrue(blocked.getMessage().contains("projected capacity"));
        assertFalse(reopened.hasPending(fresh));
        var entity = UUID.randomUUID();
        reopened.recordOverflowIntent(exact, 0, destination.world(), entity, new byte[] {7});
        reopened.recordOverflowAdmission(exact, 0, destination.world(), entity, new byte[] {7});
        reopened.recordOutcome(exact, Outcome.UNCERTAIN);
        assertEquals(1, reopened.inspectPending().size());
        assertEquals(1, reopened.readOverflowEvidence(exact).size());
        assertArrayEquals(original, Files.readAllBytes(pending(source)));
        assertThrows(IOException.class, () -> reopened.prepare(new Receipt(fresh, remote, UUID.randomUUID(), bytes)));
    }

    @Test
    void malformedRecognizedPlanDoesNotAdmit() throws Exception {
        var journal = new RocketRecoveryJournal(directory);
        var malformed = new Receipt(source, destination, UUID.randomUUID(), new byte[] {0x47, 0x46, 0x49, 0x31});
        assertThrows(IOException.class, () -> journal.prepare(malformed));
        assertFalse(journal.hasPending(source));
        assertTrue(journal.inspectPending().isEmpty());
    }

    @Test
    void unknownAndMisnamedEntriesFailStartupInspection() throws Exception {
        var journal = new RocketRecoveryJournal(directory);
        Path unknown = directory.resolve("unexpected");
        Files.writeString(unknown, "unknown");
        assertThrows(IOException.class, journal::inspectPending);
        Files.delete(unknown);
        Files.writeString(directory.resolve("not-a-site.pending"), "invalid");
        assertThrows(IOException.class, journal::inspectPending);
    }

    @Test
    void replacedDirectoryDoesNotSilentlyLoseReservationOnIdentityAwareFilesystem() throws Exception {
        Path nested = directory.resolve("journal");
        var journal = new RocketRecoveryJournal(nested);
        org.junit.jupiter.api.Assumptions.assumeTrue(Files.readAttributes(nested,
                java.nio.file.attribute.BasicFileAttributes.class).fileKey() != null);
        journal.prepare(new Receipt(source, destination, UUID.randomUUID(), bytes));
        Files.move(nested, directory.resolve("displaced"));
        Files.createDirectory(nested);
        assertThrows(IOException.class, () -> journal.hasPending(source));
        assertThrows(IOException.class, journal::inspectPending);
    }

    @Test
    void abruptIndependentJvmExitRetainsPreparedAndObservedOutcomeRecords() throws Exception {
        for (String mode : new String[] {"prepared", "outcome", "partial"}) {
            Path journalDir = Files.createDirectory(directory.resolve(mode));
            var attempt = UUID.randomUUID();
            String cp = Path.of(RocketRecoveryJournal.class.getProtectionDomain().getCodeSource().getLocation().toURI())
                    + java.io.File.pathSeparator
                    + Path.of(RocketRecoveryCrashFixture.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            Path log = directory.resolve(mode + ".log");
            var process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-cp", cp, RocketRecoveryCrashFixture.class.getName(), journalDir.toString(), mode,
                    source.world().toString(), destination.world().toString(), attempt.toString())
                    .redirectErrorStream(true).redirectOutput(log.toFile()).start();
            try {
                assertTrue(process.waitFor(30, TimeUnit.SECONDS), "Crash fixture did not terminate");
                assertEquals(73, process.exitValue(), Files.readString(log));
            } finally {
                if (process.isAlive()) process.destroyForcibly();
            }
            var journal = new RocketRecoveryJournal(journalDir);
            assertTrue(journal.hasPending(source));
            assertThrows(FileAlreadyExistsException.class,
                    () -> journal.prepare(new Receipt(source, destination, UUID.randomUUID(), bytes)));
            if (mode.equals("partial")) {
                assertThrows(IOException.class, journal::inspectPending);
            } else {
                var actual = journal.readPending(source);
                assertArrayEquals(bytes, actual.image());
                assertEquals(attempt, actual.attempt());
                assertEquals(destination, actual.destination());
                assertEquals(mode.equals("outcome") ? Optional.of(Outcome.UNCERTAIN) : Optional.empty(),
                        journal.readOutcome(actual));
                assertEquals(1, journal.inspectPending().size());
            }
        }
    }

    private Receipt overflowReceipt() throws IOException {
        var slots = java.util.stream.IntStream.range(0, 9)
                .mapToObj(i -> new RocketRecoveryImage.Slot(i, new byte[0])).toList();
        byte[] image = RocketRecoveryImage.encode(new RocketRecoveryImage.Image(
                bytes, bytes, bytes, java.util.List.of(), slots, slots,
                java.util.List.of(new byte[] {7}, new byte[] {8})));
        return new Receipt(source, destination, UUID.randomUUID(), image);
    }

    @Test
    void overflowIntentAndAdmissionSurviveReopeningWithoutUnlocking() throws Exception {
        var journal = new RocketRecoveryJournal(directory);
        var receipt = overflowReceipt();
        var first = UUID.randomUUID();
        var second = UUID.randomUUID();
        journal.prepare(receipt);
        assertThrows(IOException.class, () -> journal.recordOverflowAdmission(receipt, 0, destination.world(), first, new byte[] {7}));
        assertThrows(IOException.class, () -> journal.recordOverflowIntent(receipt, 0, source.world(), first, new byte[] {7}));
        assertThrows(IOException.class, () -> journal.recordOverflowIntent(receipt, 0, destination.world(), first, new byte[] {8}));
        assertThrows(IOException.class, () -> journal.recordOverflowIntent(receipt, 2, destination.world(), first, new byte[] {7}));
        journal.recordOverflowIntent(receipt, 0, destination.world(), first, new byte[] {7});
        var reopened = new RocketRecoveryJournal(directory);
        assertEquals(java.util.List.of(new RocketRecoveryJournal.OverflowEvidence(0, destination.world(), first, false)),
                reopened.readOverflowEvidence(receipt));
        assertThrows(FileAlreadyExistsException.class, () -> reopened.recordOverflowIntent(receipt, 0, destination.world(), second, new byte[] {7}));
        assertThrows(IOException.class, () -> reopened.recordOverflowIntent(receipt, 1, destination.world(), first, new byte[] {8}));
        assertThrows(IOException.class, () -> reopened.recordOverflowAdmission(receipt, 0, destination.world(), second, new byte[] {7}));
        reopened.recordOverflowAdmission(receipt, 0, destination.world(), first, new byte[] {7});
        assertThrows(FileAlreadyExistsException.class, () -> reopened.recordOverflowAdmission(receipt, 0, destination.world(), first, new byte[] {7}));
        reopened.recordOverflowIntent(receipt, 1, destination.world(), second, new byte[] {8});
        reopened.recordOutcome(receipt, Outcome.UNCERTAIN);
        assertThrows(IOException.class, () -> reopened.recordOverflowAdmission(receipt, 1, destination.world(), second, new byte[] {8}));
        var restarted = new RocketRecoveryJournal(directory);
        assertEquals(java.util.List.of(
                new RocketRecoveryJournal.OverflowEvidence(0, destination.world(), first, true),
                new RocketRecoveryJournal.OverflowEvidence(1, destination.world(), second, false)),
                restarted.readOverflowEvidence(receipt));
        assertEquals(1, restarted.inspectPending().size());
        assertTrue(restarted.hasPending(source));
    }

    @Test
    void corruptOrOrphanedOverflowEvidenceBlocksInspection() throws Exception {
        var journal = new RocketRecoveryJournal(directory);
        var receipt = overflowReceipt();
        var entity = UUID.randomUUID();
        journal.prepare(receipt);
        journal.recordOverflowIntent(receipt, 0, destination.world(), entity, new byte[] {7});
        journal.recordOverflowAdmission(receipt, 0, destination.world(), entity, new byte[] {7});
        String prefix = source.world() + "_" + source.x() + "_" + source.y() + "_" + source.z()
                + "_" + receipt.attempt() + "_overflow_";
        Path intent = directory.resolve(prefix + "0.intent");
        Path admission = directory.resolve(prefix + "0.admitted");
        byte[] original = Files.readAllBytes(admission);
        Files.write(admission, new byte[] {1});
        assertThrows(IOException.class, journal::inspectPending);
        Files.write(admission, original);
        Files.copy(intent, directory.resolve(prefix + "01.intent"));
        assertThrows(IOException.class, journal::inspectPending);
        Files.delete(directory.resolve(prefix + "01.intent"));
        Files.delete(intent);
        assertThrows(IOException.class, journal::inspectPending);
        assertTrue(journal.hasPending(source));
    }


    @Test
    void concurrentInspectionAndFollowupWritesAcrossInstancesStayConsistent() throws Exception {
        var writer = new RocketRecoveryJournal(directory);
        var reader = new RocketRecoveryJournal(directory);
        var receipt = projectedReceipt(32);
        writer.prepare(receipt);
        var gate = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var writes = executor.submit(() -> {
                gate.await();
                for (int i = 0; i < 32; i++) {
                    var entity = UUID.randomUUID();
                    writer.recordOverflowIntent(receipt, i, destination.world(), entity, new byte[] {7});
                    writer.recordOverflowAdmission(receipt, i, destination.world(), entity, new byte[] {7});
                }
                writer.recordOutcome(receipt, Outcome.COMMITTED_IN_MEMORY);
                return null;
            });
            var reads = executor.submit(() -> {
                gate.await();
                for (int i = 0; i < 64; i++) {
                    assertEquals(1, reader.inspectPending().size());
                    assertTrue(reader.isReserved(destination));
                    var evidence = reader.readOverflowEvidence(receipt);
                    assertTrue(evidence.size() <= 32);
                    for (int index = 0; index < evidence.size(); index++) {
                        assertEquals(index, evidence.get(index).index());
                        if (index + 1 < evidence.size()) assertTrue(evidence.get(index).admitted());
                    }
                }
                return null;
            });
            gate.countDown();
            writes.get(60, TimeUnit.SECONDS);
            reads.get(60, TimeUnit.SECONDS);
        }
        assertEquals(32, reader.readOverflowEvidence(receipt).size());
        assertTrue(reader.readOverflowEvidence(receipt).stream().allMatch(RocketRecoveryJournal.OverflowEvidence::admitted));
        assertEquals(Outcome.COMMITTED_IN_MEMORY, reader.readOutcome(receipt).orElseThrow());
        assertThrows(IOException.class, () -> writer.recordOverflowIntent(receipt, 0, destination.world(),
                UUID.randomUUID(), new byte[] {7}));
    }

    @Test
    void largePreparedImageStillBindsEveryOverflowRecord() throws Exception {
        var slots = java.util.stream.IntStream.range(0, 9)
                .mapToObj(i -> new RocketRecoveryImage.Slot(i, new byte[0])).toList();
        byte[] large = new byte[2 * 1024 * 1024];
        large[large.length - 1] = 17;
        var receipt = new Receipt(source, destination, UUID.randomUUID(), RocketRecoveryImage.encode(
                new RocketRecoveryImage.Image(large, bytes, bytes, java.util.List.of(), slots, slots,
                        java.util.List.of(new byte[] {7}, new byte[] {8}))));
        var journal = new RocketRecoveryJournal(directory);
        journal.prepare(receipt);
        for (int i = 0; i < 2; i++) {
            var entity = UUID.randomUUID();
            byte[] item = {(byte) (7 + i)};
            journal.recordOverflowIntent(receipt, i, destination.world(), entity, item);
            journal.recordOverflowAdmission(receipt, i, destination.world(), entity, item);
        }
        assertEquals(2, journal.readOverflowEvidence(receipt).size());
        assertEquals(1, journal.inspectPending().size());
        byte[] original = Files.readAllBytes(pending(source));
        byte[] changed = original.clone();
        changed[changed.length - 33] ^= 1;
        byte[] checksum = java.security.MessageDigest.getInstance("SHA-256")
                .digest(java.util.Arrays.copyOf(changed, changed.length - 32));
        System.arraycopy(checksum, 0, changed, changed.length - 32, 32);
        Files.write(pending(source), changed);
        assertThrows(IOException.class, journal::inspectPending);
        Files.write(pending(source), original);
        assertEquals(2, journal.readOverflowEvidence(receipt).size());
        assertEquals(1, journal.inspectPending().size());
    }


    @Test
    void crossAttemptEntityIdentityCannotBeReusedEvenAfterOutcome() throws Exception {
        var journal = new RocketRecoveryJournal(directory);
        var first = overflowReceipt();
        var second = new Receipt(new Site(source.world(), 11, 22, 33),
                new Site(destination.world(), 44, 55, 66), UUID.randomUUID(), first.image());
        var entity = UUID.randomUUID();
        journal.prepare(first);
        journal.prepare(second);
        journal.recordOverflowIntent(first, 0, destination.world(), entity, new byte[] {7});
        journal.recordOverflowAdmission(first, 0, destination.world(), entity, new byte[] {7});
        journal.recordOutcome(first, Outcome.UNCERTAIN);
        var reopened = new RocketRecoveryJournal(directory);
        assertThrows(IOException.class, () -> reopened.recordOverflowIntent(
                second, 0, second.destination().world(), entity, new byte[] {7}));
        assertTrue(reopened.readOverflowEvidence(second).isEmpty());
        assertEquals(2, reopened.inspectPending().size());
        // Reconstruct validly checksummed conflicting evidence from an independent directory.
        Path foreign = Files.createTempDirectory(directory.getParent(), "rocket-foreign-");
        var independent = new RocketRecoveryJournal(foreign);
        independent.prepare(second);
        independent.recordOverflowIntent(second, 0, second.destination().world(), entity, new byte[] {7});
        String prefix = second.source().world() + "_" + second.source().x() + "_" + second.source().y()
                + "_" + second.source().z() + "_" + second.attempt() + "_overflow_";
        Path conflicting = directory.resolve(prefix + "0.intent");
        Files.copy(foreign.resolve(conflicting.getFileName()), conflicting);
        byte[] retained = Files.readAllBytes(conflicting);
        assertThrows(IOException.class, reopened::inspectPending);
        assertThrows(IOException.class, () -> reopened.recordOverflowAdmission(
                second, 0, second.destination().world(), entity, new byte[] {7}));
        assertArrayEquals(retained, Files.readAllBytes(conflicting));
        assertTrue(reopened.hasPending(first.source()));
        assertTrue(reopened.hasPending(second.source()));
    }

    @Test
    void abruptJvmExitPreservesOverflowBoundariesAndRejectsPartialAdmission() throws Exception {
        for (String mode : new String[] {"overflow-intent", "overflow-admitted", "overflow-outcome", "overflow-partial"}) {
            Path journalDir = Files.createDirectory(directory.resolve(mode));
            var attempt = UUID.randomUUID();
            var entity = UUID.randomUUID();
            String cp = Path.of(RocketRecoveryJournal.class.getProtectionDomain().getCodeSource().getLocation().toURI())
                    + java.io.File.pathSeparator
                    + Path.of(RocketRecoveryCrashFixture.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            Path log = directory.resolve(mode + ".log");
            var process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-cp", cp, RocketRecoveryCrashFixture.class.getName(), journalDir.toString(), mode,
                    source.world().toString(), destination.world().toString(), attempt.toString(), entity.toString())
                    .redirectErrorStream(true).redirectOutput(log.toFile()).start();
            try {
                assertTrue(process.waitFor(30, TimeUnit.SECONDS), "Overflow crash fixture did not terminate");
                assertEquals(73, process.exitValue(), Files.readString(log));
            } finally {
                if (process.isAlive()) process.destroyForcibly();
            }
            var reopened = new RocketRecoveryJournal(journalDir);
            var receipt = reopened.readPending(source);
            assertEquals(attempt, receipt.attempt());
            assertArrayEquals(overflowReceipt().image(), receipt.image());
            assertTrue(reopened.hasPending(source));
            if (mode.equals("overflow-partial")) {
                assertThrows(IOException.class, reopened::inspectPending);
                assertThrows(IOException.class, () -> reopened.readOverflowEvidence(receipt));
                assertThrows(IOException.class, () -> reopened.recordOverflowAdmission(
                        receipt, 0, destination.world(), entity, new byte[] {7}));
            } else {
                assertEquals(java.util.List.of(new RocketRecoveryJournal.OverflowEvidence(
                        0, destination.world(), entity, !mode.equals("overflow-intent"))),
                        reopened.readOverflowEvidence(receipt));
                assertEquals(mode.equals("overflow-outcome") ? Optional.of(Outcome.UNCERTAIN) : Optional.empty(),
                        reopened.readOutcome(receipt));
                assertTrue(reopened.isReserved(destination));
                assertEquals(1, reopened.inspectPending().size());
            }
            assertThrows(FileAlreadyExistsException.class, () -> reopened.prepare(receipt));
        }
    }

    @Test
    void committedOutcomeRequiresAllPlannedAdmissionsAndDetectsMissingEvidenceAfterRestart() throws Exception {
        var journal = new RocketRecoveryJournal(directory);
        var receipt = projectedReceipt(2);
        journal.prepare(receipt);
        byte[] original = Files.readAllBytes(pending(source));
        assertThrows(IOException.class, () -> journal.recordOutcome(receipt, Outcome.COMMITTED_IN_MEMORY));
        assertTrue(journal.readOutcome(receipt).isEmpty());
        var first = UUID.randomUUID();
        var second = UUID.randomUUID();
        journal.recordOverflowIntent(receipt, 0, destination.world(), first, new byte[] {7});
        assertThrows(IOException.class, () -> journal.recordOutcome(receipt, Outcome.COMMITTED_IN_MEMORY));
        journal.recordOverflowAdmission(receipt, 0, destination.world(), first, new byte[] {7});
        assertThrows(IOException.class, () -> journal.recordOutcome(receipt, Outcome.COMMITTED_IN_MEMORY));
        journal.recordOverflowIntent(receipt, 1, destination.world(), second, new byte[] {7});
        assertThrows(IOException.class, () -> journal.recordOutcome(receipt, Outcome.COMMITTED_IN_MEMORY));
        assertTrue(journal.readOutcome(receipt).isEmpty());
        journal.recordOverflowAdmission(receipt, 1, destination.world(), second, new byte[] {7});
        journal.recordOutcome(receipt, Outcome.COMMITTED_IN_MEMORY);
        var reopened = new RocketRecoveryJournal(directory);
        assertEquals(Outcome.COMMITTED_IN_MEMORY, reopened.readOutcome(receipt).orElseThrow());
        assertTrue(reopened.isReserved(destination));
        String prefix = source.world() + "_" + source.x() + "_" + source.y() + "_" + source.z()
                + "_" + receipt.attempt();
        Path outcome = directory.resolve(prefix + ".outcome");
        byte[] recordedOutcome = Files.readAllBytes(outcome);
        Path admission = directory.resolve(prefix + "_overflow_1.admitted");
        byte[] admitted = Files.readAllBytes(admission);
        // Disposable corruption fixture: a validly checksummed outcome cannot stand alone.
        Files.delete(admission);
        assertThrows(IOException.class, () -> reopened.readOutcome(receipt));
        assertThrows(IOException.class, reopened::inspectPending);
        assertThrows(IOException.class, () -> reopened.isReserved(destination));
        assertArrayEquals(original, Files.readAllBytes(pending(source)));
        assertArrayEquals(recordedOutcome, Files.readAllBytes(outcome));
        Files.write(admission, admitted, java.nio.file.StandardOpenOption.CREATE_NEW);
        assertEquals(Outcome.COMMITTED_IN_MEMORY, reopened.readOutcome(receipt).orElseThrow());
        assertTrue(reopened.isReserved(destination));
    }

    @Test
    void partialOverflowEvidenceCanStillRecordNonCommitOutcomeWithoutUnlocking() throws Exception {
        var journal = new RocketRecoveryJournal(directory);
        var receipt = projectedReceipt(2);
        journal.prepare(receipt);
        journal.recordOverflowIntent(receipt, 0, destination.world(), UUID.randomUUID(), new byte[] {7});
        journal.recordOutcome(receipt, Outcome.UNCERTAIN);
        var reopened = new RocketRecoveryJournal(directory);
        assertEquals(Outcome.UNCERTAIN, reopened.readOutcome(receipt).orElseThrow());
        assertTrue(reopened.isReserved(destination));
        assertEquals(1, reopened.readOverflowEvidence(receipt).size());
        assertFalse(reopened.readOverflowEvidence(receipt).getFirst().admitted());
    }

    private static boolean prepare(RocketRecoveryJournal journal, Receipt receipt, CountDownLatch gate) throws Exception {
        gate.await();
        try {
            journal.prepare(receipt);
            return true;
        } catch (FileAlreadyExistsException expected) {
            return false;
        }
    }
}
