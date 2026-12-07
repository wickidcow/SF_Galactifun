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

    // Independent portable fixture encoder: simulates an existing incident copy
    // brought from another platform. This is not a journal write or force test.
    private static byte[] pendingCopy(RocketRecoveryJournal.Site source, RocketRecoveryJournal.Site destination,
                                      UUID attempt, byte[] image) throws Exception {
        var bytes = new java.io.ByteArrayOutputStream();
        try (var out = new java.io.DataOutputStream(bytes)) {
            out.writeInt(0x47465231);
            for (var site : List.of(source, destination)) {
                out.writeLong(site.world().getMostSignificantBits());
                out.writeLong(site.world().getLeastSignificantBits());
                out.writeInt(site.x());
                out.writeInt(site.y());
                out.writeInt(site.z());
            }
            out.writeLong(attempt.getMostSignificantBits());
            out.writeLong(attempt.getLeastSignificantBits());
            out.writeInt(image.length);
            out.write(image);
            out.flush();
            out.write(MessageDigest.getInstance("SHA-256").digest(bytes.toByteArray()));
        }
        return bytes.toByteArray();
    }

    private static void diagnosticCopy(Path root, RocketRecoveryJournal.Site source,
                                       RocketRecoveryJournal.Site destination, byte[] image) throws Exception {
        Path directory = root.resolve("diagnostic-copy");
        try {
            RocketRecoveryJournal.inspectExisting(directory);
            throw new AssertionError("Missing diagnostic directory accepted");
        } catch (IOException expected) {
            require(!Files.exists(directory), "Diagnostic created a directory");
        }
        Files.createDirectory(directory);
        UUID attempt = UUID.randomUUID();
        Path pending = directory.resolve(source.world() + "_" + source.x() + "_" + source.y() + "_" + source.z() + ".pending");
        byte[] record = pendingCopy(source, destination, attempt, image);
        Files.write(pending, record);
        var before = hashes(directory);
        var summaries = RocketRecoveryJournal.inspectExisting(directory);
        require(summaries.size() == 1 && summaries.getFirst().attempt().equals(attempt), "Diagnostic identity differs");
        var detail = RocketRecoveryJournal.inspectExisting(directory, source).orElseThrow();
        require(detail.receipt().source().equals(source) && detail.receipt().destination().equals(destination)
                && detail.receipt().attempt().equals(attempt) && Arrays.equals(detail.receipt().image(), image)
                && detail.outcome().isEmpty() && detail.overflow().isEmpty(), "Diagnostic detail differs");
        require(RocketRecoveryJournal.inspectExisting(directory, destination).isEmpty(), "Unexpected source record");
        require(before.equals(hashes(directory)), "Diagnostic changed original evidence");
        byte[] damaged = record.clone();
        damaged[damaged.length - 1] ^= 1;
        Files.write(pending, damaged);
        var damagedBefore = hashes(directory);
        try {
            RocketRecoveryJournal.inspectExisting(directory, destination);
            throw new AssertionError("Site filter concealed corrupt evidence");
        } catch (IOException expected) {
            require(damagedBefore.equals(hashes(directory)), "Diagnostic changed corrupt evidence");
        }
        System.out.println("OFFLINE_DIAGNOSTIC_COPY_VERIFIED");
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
        diagnosticCopy(root, source, destination, payload);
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
            if (!mode.equals("overflow-partial")) {
                var diagnostic = RocketRecoveryJournal.inspectExisting(directory, source).orElseThrow();
                require(Arrays.equals(receipt.image(), diagnostic.receipt().image())
                        && diagnostic.receipt().attempt().equals(attempt)
                        && diagnostic.outcome().equals(journal.readOutcome(receipt))
                        && diagnostic.overflow().equals(journal.readOverflowEvidence(receipt)),
                        "Offline copy inspection differs from strict reopen: " + mode);
            } else {
                try {
                    RocketRecoveryJournal.inspectExisting(directory, source);
                    throw new AssertionError("Diagnostic accepted partial admission");
                } catch (IOException expected) {
                    // Must not hide or change corrupt evidence.
                }
            }
            require(before.equals(hashes(directory)), "Evidence modified: " + mode);
            System.out.println("REOPEN_VERIFIED " + mode + " " + before);
        }
        System.out.println("STRICT_FILESYSTEM_QUALIFIED cases=6");
    }
}
