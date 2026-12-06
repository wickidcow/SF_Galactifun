package io.github.addoncommunity.galactifun.core.managers;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/** Write-once recovery evidence. An outcome is not proof that independent world stores were saved. */
public final class RocketRecoveryJournal {
    private static final int MAGIC = 0x47465231;
    private static final int MAX_IMAGE = 16 * 1024 * 1024;
    private static final int MAX_RECORD = MAX_IMAGE + 256;
    private static final int DIGEST_SIZE = 32;
    private final Path directory;
    private final Object directoryKey;

    public record Site(UUID world, int x, int y, int z) {
        public Site {
            Objects.requireNonNull(world);
        }

        private String fileKey() {
            return world + "_" + x + "_" + y + "_" + z;
        }
    }

    public enum Outcome { COMMITTED_IN_MEMORY, ROLLED_BACK_IN_MEMORY, UNCERTAIN }

    public record Receipt(Site source, Site destination, UUID attempt, byte[] image) {
        public Receipt {
            Objects.requireNonNull(source);
            Objects.requireNonNull(destination);
            Objects.requireNonNull(attempt);
            Objects.requireNonNull(image);
            if (image.length == 0 || image.length > MAX_IMAGE) throw new IllegalArgumentException("Invalid recovery image size");
            image = image.clone();
        }

        @Override
        public byte[] image() {
            return image.clone();
        }
    }

    public RocketRecoveryJournal(Path directory) throws IOException {
        this.directory = directory.toAbsolutePath().normalize();
        Files.createDirectories(this.directory);
        var attributes = Files.readAttributes(this.directory, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!attributes.isDirectory()) throw new IOException("Invalid journal directory");
        this.directoryKey = attributes.fileKey();
        // A platform that cannot force directory metadata must not admit a durable write.
        forceDirectory(this.directory);
        forceDirectory(this.directory.getParent());
        requireDirectory();
    }

    private Path pending(Site source) {
        return directory.resolve(source.fileKey() + ".pending");
    }

    private void requireDirectory() throws IOException {
        var attributes = Files.readAttributes(directory, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!attributes.isDirectory() || (directoryKey != null && !directoryKey.equals(attributes.fileKey()))) {
            throw new IOException("Recovery journal directory is unavailable or was replaced");
        }
    }

    /** The image is validated but not retained in the inventory of outstanding attempts. */
    public record PendingSummary(Site source, Site destination, UUID attempt, Optional<Outcome> outcome) {}

    /**
     * Read-only startup inventory of outstanding attempts. Call only while admissions and
     * outcome writes are quiescent. An unreadable, unknown or orphan record fails the entire
     * inspection, never becoming an empty registry. An outcome never releases a reservation.
     */
    public List<PendingSummary> inspectPending() throws IOException {
        Set<String> names = entryNames();
        Set<String> recognized = new HashSet<>();
        List<PendingSummary> summaries = new ArrayList<>();
        for (String name : names) {
            if (!name.endsWith(".pending")) continue;
            Site source = parsePendingName(name);
            Receipt receipt = readPending(source);
            Optional<Outcome> outcome = readOutcome(receipt);
            recognized.add(name);
            if (outcome.isPresent()) recognized.add(outcomePath(receipt).getFileName().toString());
            summaries.add(new PendingSummary(source, receipt.destination(), receipt.attempt(), outcome));
        }
        if (!recognized.equals(names) || !names.equals(entryNames())) {
            throw new IOException("Unknown, orphaned or changing recovery journal entries");
        }
        return List.copyOf(summaries);
    }

    private Set<String> entryNames() throws IOException {
        requireDirectory();
        Set<String> names = new TreeSet<>();
        try (var entries = Files.newDirectoryStream(directory)) {
            for (Path entry : entries) names.add(entry.getFileName().toString());
        } catch (java.nio.file.DirectoryIteratorException failure) {
            throw failure.getCause();
        }
        requireDirectory();
        return names;
    }

    private static Site parsePendingName(String name) throws IOException {
        String[] fields = name.substring(0, name.length() - ".pending".length()).split("_", -1);
        if (fields.length != 4) throw new IOException("Invalid pending filename");
        try {
            Site site = new Site(UUID.fromString(fields[0]), Integer.parseInt(fields[1]),
                    Integer.parseInt(fields[2]), Integer.parseInt(fields[3]));
            if (!name.equals(site.fileKey() + ".pending")) throw new IOException("Noncanonical pending filename");
            return site;
        } catch (IllegalArgumentException failure) {
            throw new IOException("Invalid pending filename", failure);
        }
    }

    /** Even a truncated file or symlink is pending, never an absent reservation. */
    public boolean hasPending(Site source) throws IOException {
        requireDirectory();
        try {
            Files.readAttributes(pending(source), BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            return true;
        } catch (NoSuchFileException missing) {
            requireDirectory();
            return false;
        }
    }

    /** Must succeed before any physical debit. Existing or partially written evidence is never replaced. */
    public void prepare(Receipt receipt) throws IOException {
        writeOnce(pending(receipt.source()), encode(receipt));
    }

    public Receipt readPending(Site source) throws IOException {
        requireDirectory();
        byte[] bytes = readBounded(pending(source));
        byte[] body = verify(bytes);
        try (var in = new DataInputStream(new ByteArrayInputStream(body))) {
            if (in.readInt() != MAGIC) throw new IOException("Unknown recovery record");
            Site storedSource = readSite(in);
            Site destination = readSite(in);
            UUID attempt = readUuid(in);
            int length = in.readInt();
            if (!source.equals(storedSource) || length <= 0 || length > MAX_IMAGE || length != in.available()) {
                throw new IOException("Invalid recovery record identity or image length");
            }
            return new Receipt(storedSource, destination, attempt, in.readNBytes(length));
        }
    }

    /** Records a single observed result without clearing the pending receipt or permitting replay. */
    public void recordOutcome(Receipt expected, Outcome outcome) throws IOException {
        requireDirectory();
        Objects.requireNonNull(outcome);
        byte[] prepared = encode(expected);
        if (!Arrays.equals(prepared, readBounded(pending(expected.source())))) {
            throw new IOException("Recovery receipt changed or belongs to another attempt");
        }
        byte[] body;
        try (var buffer = new ByteArrayOutputStream(); var out = new DataOutputStream(buffer)) {
            out.writeInt(MAGIC);
            writeUuid(out, expected.attempt());
            out.writeUTF(outcome.name());
            out.write(digest(prepared));
            out.flush();
            body = buffer.toByteArray();
        }
        writeOnce(outcomePath(expected), checked(body));
    }

    private Path outcomePath(Receipt receipt) {
        return directory.resolve(receipt.source().fileKey() + "_" + receipt.attempt() + ".outcome");
    }

    /** Read-only result inspection. Missing is distinct from corrupt, and never authorizes unlocking. */
    public Optional<Outcome> readOutcome(Receipt expected) throws IOException {
        requireDirectory();
        byte[] prepared = encode(expected);
        if (!Arrays.equals(prepared, readBounded(pending(expected.source())))) {
            throw new IOException("Recovery receipt changed or belongs to another attempt");
        }
        Path path = outcomePath(expected);
        try {
            Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        } catch (NoSuchFileException missing) {
            requireDirectory();
            return Optional.empty();
        }
        byte[] body = verify(readBounded(path));
        try (var in = new DataInputStream(new ByteArrayInputStream(body))) {
            if (in.readInt() != MAGIC || !expected.attempt().equals(readUuid(in))) {
                throw new IOException("Invalid recovery outcome identity");
            }
            Outcome outcome = Outcome.valueOf(in.readUTF());
            if (in.available() != DIGEST_SIZE || !MessageDigest.isEqual(digest(prepared), in.readNBytes(DIGEST_SIZE))) {
                throw new IOException("Recovery outcome does not bind the prepared receipt");
            }
            return Optional.of(outcome);
        } catch (IllegalArgumentException invalid) {
            throw new IOException("Unknown recovery outcome", invalid);
        }
    }

    private void writeOnce(Path path, byte[] bytes) throws IOException {
        requireDirectory();
        try (var channel = FileChannel.open(path, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE,
                LinkOption.NOFOLLOW_LINKS)) {
            var buffer = ByteBuffer.wrap(bytes);
            while (buffer.hasRemaining()) channel.write(buffer);
            channel.force(true);
        }
        requireDirectory();
        forceDirectory(directory);
        requireDirectory();
    }

    private static void forceDirectory(Path path) throws IOException {
        if (path == null) throw new IOException("Missing journal parent");
        try (var channel = FileChannel.open(path, StandardOpenOption.READ)) {
            channel.force(true);
        }
    }

    private static byte[] readBounded(Path path) throws IOException {
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Missing or invalid journal file");
        try (var channel = FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            long length = channel.size();
            if (length <= DIGEST_SIZE || length > MAX_RECORD) throw new IOException("Invalid journal file size");
            var buffer = ByteBuffer.allocate((int) length);
            while (buffer.hasRemaining()) {
                if (channel.read(buffer) < 0) throw new IOException("Truncated journal file");
            }
            if (channel.size() != length) throw new IOException("Journal changed during read");
            return buffer.array();
        }
    }

    private static byte[] encode(Receipt receipt) throws IOException {
        try (var buffer = new ByteArrayOutputStream(); var out = new DataOutputStream(buffer)) {
            out.writeInt(MAGIC);
            writeSite(out, receipt.source());
            writeSite(out, receipt.destination());
            writeUuid(out, receipt.attempt());
            out.writeInt(receipt.image.length);
            out.write(receipt.image);
            out.flush();
            return checked(buffer.toByteArray());
        }
    }

    private static byte[] checked(byte[] body) throws IOException {
        try (var buffer = new ByteArrayOutputStream()) {
            buffer.write(body);
            buffer.write(digest(body));
            return buffer.toByteArray();
        }
    }

    private static byte[] verify(byte[] bytes) throws IOException {
        int end = bytes.length - DIGEST_SIZE;
        byte[] body = Arrays.copyOf(bytes, end);
        if (!MessageDigest.isEqual(digest(body), Arrays.copyOfRange(bytes, end, bytes.length))) {
            throw new IOException("Recovery record checksum mismatch");
        }
        return body;
    }

    private static byte[] digest(byte[] bytes) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(bytes);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static void writeSite(DataOutputStream out, Site site) throws IOException {
        writeUuid(out, site.world());
        out.writeInt(site.x());
        out.writeInt(site.y());
        out.writeInt(site.z());
    }

    private static Site readSite(DataInputStream in) throws IOException {
        return new Site(readUuid(in), in.readInt(), in.readInt(), in.readInt());
    }

    private static void writeUuid(DataOutputStream out, UUID uuid) throws IOException {
        out.writeLong(uuid.getMostSignificantBits());
        out.writeLong(uuid.getLeastSignificantBits());
    }

    private static UUID readUuid(DataInputStream in) throws IOException {
        return new UUID(in.readLong(), in.readLong());
    }
}
