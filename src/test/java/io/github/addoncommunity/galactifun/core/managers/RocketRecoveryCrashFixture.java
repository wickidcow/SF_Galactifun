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
        } else {
            journal.prepare(receipt);
            if (args[1].equals("outcome")) journal.recordOutcome(receipt, RocketRecoveryJournal.Outcome.UNCERTAIN);
            else if (!args[1].equals("prepared")) throw new IllegalArgumentException("Unknown mode");
        }
        Runtime.getRuntime().halt(73);
    }
}
