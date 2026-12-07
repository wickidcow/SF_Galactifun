package io.github.addoncommunity.galactifun.core.managers;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** Strict standalone filesystem witness, not a Minecraft runtime or power-loss test. */
public final class RocketRecoveryFilesystemQualification {
    private RocketRecoveryFilesystemQualification() {}

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static Map<String, String> hashes(Path directory) throws Exception {
        Map<String, String> result = new TreeMap<>();
        try (var entries = Files.list(directory)) {
            for (Path file : entries.toList()) {
                result.put(file.getFileName().toString(),
                        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file))));
            }
        }
        return result;
    }

    public static void main(String[] args) throws Exception {
        Path root = Path.of(args[0]).toAbsolutePath();
        Files.createDirectory(root);
        System.out.println("OS=" + System.getProperty("os.name") + " Java=" + System.getProperty("java.version")
                + " filesystem=" + Files.getFileStore(root).type());
        Path missing = root.resolve("missing-parent");
        try {
            new RocketRecoveryJournal(missing.resolve("journal"));
            throw new AssertionError("Missing parent accepted");
        } catch (IOException expected) {
            require(!Files.exists(missing), "Unforced parent created");
        }
        var source = new RocketRecoveryJournal.Site(UUID.fromString("9aaec217-42c2-4796-b633-2a066c421a19"),
                Integer.MIN_VALUE, -64, Integer.MAX_VALUE);
        var destination = new RocketRecoveryJournal.Site(UUID.fromString("714f8c83-962a-46be-bac0-625e1b235579"),
                -100, 320, 200);
        byte[] payload = {0, 1, 2, -1, 0, 99};
        var slots = java.util.stream.IntStream.range(0, 9)
                .mapToObj(i -> new RocketRecoveryImage.Slot(i, new byte[0])).toList();
        byte[] structured = RocketRecoveryImage.encode(new RocketRecoveryImage.Image(payload, payload, payload,
                List.of(), slots, slots, List.of(new byte[] {7}, new byte[] {8})));
        // Strict preflight. Failure is a failed qualification, never an allowed fallback.
        new RocketRecoveryJournal(root.resolve("preflight"));
        System.out.println("STRICT_DIRECTORY_FORCE_PASSED");
        for (String mode : List.of("prepared", "outcome", "overflow-intent", "overflow-admitted", "overflow-outcome", "overflow-partial")) {
            Path directory = root.resolve(mode);
            UUID attempt = UUID.randomUUID();
            UUID entity = UUID.randomUUID();
            Path log = root.resolve(mode + ".log");
            var child = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-cp", System.getProperty("java.class.path"), RocketRecoveryCrashFixture.class.getName(),
                    directory.toString(), mode, source.world().toString(), destination.world().toString(),
                    attempt.toString(), entity.toString()).redirectErrorStream(true).redirectOutput(log.toFile()).start();
            try {
                require(child.waitFor(30, TimeUnit.SECONDS), "Child did not terminate: " + mode);
                require(child.exitValue() == 73, "Wrong child exit: " + mode + " " + Files.readString(log));
            } finally {
                if (child.isAlive()) {
                    child.destroyForcibly();
                    child.waitFor(15, TimeUnit.SECONDS);
                }
            }
            Map<String, String> before = hashes(directory);
            var journal = new RocketRecoveryJournal(directory);
            var receipt = journal.readPending(source);
            require(receipt.source().equals(source) && receipt.destination().equals(destination)
                    && receipt.attempt().equals(attempt)
                    && Arrays.equals(receipt.image(), mode.startsWith("overflow-") ? structured : payload),
                    "Reopened receipt differs: " + mode);
            require(journal.hasPending(source), "Reservation lost");
            if (mode.equals("overflow-partial")) {
                try {
                    journal.inspectPending();
                    throw new AssertionError("Partial evidence accepted");
                } catch (IOException expected) {
                    // Retain corrupt evidence; no replay or automatic deletion.
                }
            } else {
                var outcome = mode.endsWith("outcome") ? Optional.of(RocketRecoveryJournal.Outcome.UNCERTAIN)
                        : Optional.<RocketRecoveryJournal.Outcome>empty();
                require(journal.readOutcome(receipt).equals(outcome), "Outcome mismatch: " + mode);
                require(journal.isReserved(destination) && journal.inspectPending().size() == 1, "Site reservation lost");
                if (mode.startsWith("overflow-")) {
                    require(journal.readOverflowEvidence(receipt).equals(List.of(
                            new RocketRecoveryJournal.OverflowEvidence(0, destination.world(), entity,
                                    !mode.equals("overflow-intent")))), "Overflow receipt differs: " + mode);
                }
            }
            try {
                journal.prepare(receipt);
                throw new AssertionError("Duplicate pending accepted");
            } catch (java.nio.file.FileAlreadyExistsException expected) {
                // Exact prior evidence must remain untouched.
            }
            require(before.equals(hashes(directory)), "Evidence modified: " + mode);
            System.out.println("REOPEN_VERIFIED " + mode + " " + before);
        }
        System.out.println("STRICT_FILESYSTEM_QUALIFIED cases=6");
    }
}
