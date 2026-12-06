package io.github.addoncommunity.galactifun.core.managers;

import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.UUID;

/** Test-only separate JVM; bypasses shutdown hooks deliberately. */
public final class RocketRecoveryCrashFixture {
    private RocketRecoveryCrashFixture() {}

    public static void main(String[] args) throws Exception {
        Path directory = Path.of(args[0]);
        var source = new RocketRecoveryJournal.Site(UUID.fromString(args[2]), Integer.MIN_VALUE, -64, Integer.MAX_VALUE);
        var destination = new RocketRecoveryJournal.Site(UUID.fromString(args[3]), -100, 320, 200);
        var receipt = new RocketRecoveryJournal.Receipt(source, destination, UUID.fromString(args[4]), new byte[] {0, 1, 2, -1, 0, 99});
        var journal = new RocketRecoveryJournal(directory);
        if (args[1].equals("partial")) {
            // Simulate the state after an interrupted write, not a real power loss.
            Path pending = directory.resolve(source.world() + "_" + source.x() + "_" + source.y() + "_" + source.z() + ".pending");
            try (var file = FileChannel.open(pending, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                file.write(ByteBuffer.wrap(new byte[] {0x47, 0x46}));
                file.force(true);
            }
        } else if (args[1].startsWith("overflow-")) {
            var slots = java.util.stream.IntStream.range(0, 9)
                    .mapToObj(i -> new RocketRecoveryImage.Slot(i, new byte[0])).toList();
            var image = RocketRecoveryImage.encode(new RocketRecoveryImage.Image(
                    receipt.image(), receipt.image(), receipt.image(), java.util.List.of(), slots, slots,
                    java.util.List.of(new byte[] {7}, new byte[] {8})));
            var structured = new RocketRecoveryJournal.Receipt(source, destination, receipt.attempt(), image);
            var entity = UUID.fromString(args[5]);
            journal.prepare(structured);
            journal.recordOverflowIntent(structured, 0, destination.world(), entity, new byte[] {7});
            if (args[1].equals("overflow-admitted") || args[1].equals("overflow-outcome")) {
                journal.recordOverflowAdmission(structured, 0, destination.world(), entity, new byte[] {7});
            }
            if (args[1].equals("overflow-outcome")) {
                journal.recordOutcome(structured, RocketRecoveryJournal.Outcome.UNCERTAIN);
            } else if (args[1].equals("overflow-partial")) {
                String prefix = source.world() + "_" + source.x() + "_" + source.y() + "_" + source.z()
                        + "_" + receipt.attempt() + "_overflow_";
                try (var file = FileChannel.open(directory.resolve(prefix + "0.admitted"),
                        StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                    file.write(ByteBuffer.wrap(new byte[] {0x47, 0x46}));
                    file.force(true);
                }
            } else if (!args[1].equals("overflow-intent") && !args[1].equals("overflow-admitted")) {
                throw new IllegalArgumentException("Unknown overflow mode");
            }
        } else {
            journal.prepare(receipt);
            if (args[1].equals("outcome")) journal.recordOutcome(receipt, RocketRecoveryJournal.Outcome.UNCERTAIN);
            else if (!args[1].equals("prepared")) throw new IllegalArgumentException("Unknown mode");
        }
        Runtime.getRuntime().halt(73);
    }
}
