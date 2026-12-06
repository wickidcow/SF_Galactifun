package io.github.addoncommunity.galactifun.core.managers;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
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
    void vanishedJournalDirectoryIsNotAnAbsentReservation() throws Exception {
        Path nested = directory.resolve("journal");
        var journal = new RocketRecoveryJournal(nested);
        assertFalse(journal.hasPending(source));
        Files.move(nested, directory.resolve("displaced"));
        assertThrows(IOException.class, () -> journal.hasPending(source));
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
