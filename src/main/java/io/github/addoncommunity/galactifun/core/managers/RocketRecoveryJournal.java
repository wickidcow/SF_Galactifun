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
    private static final int PENDING_OVERHEAD = 4 + 2 * (16 + 3 * 4) + 16 + 4 + DIGEST_SIZE;
    // Conservative upper bound on the current fixed-size GFO1 and observed-outcome receipts.
    private static final int FOLLOWUP_RECORD_BUDGET = 256;
    private static final int OVERFLOW_MAGIC = 0x47464f31;
    // Draft safety limits: refuse oversized recovery sets, never truncate or discard evidence.
    static final int MAX_INSPECTION_ENTRIES = 1024;
    static final long MAX_INSPECTION_BYTES = 128L * 1024 * 1024;
    // Serialize inspection and mutation across instances in one plugin classloader.
    // No cross-process writer support; callers must not use this synchronous API on a live tick thread.
    private static final Object JOURNAL_LOCK = new Object();
    private final Path directory;
    private final Object directoryKey;
    private final boolean writable;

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
        this(directory, true);
    }

    private RocketRecoveryJournal(Path directory, boolean writable) throws IOException {
        this.writable = writable;
        this.directory = directory.toAbsolutePath().normalize();
        Path parent = this.directory.getParent();
        if (parent == null) throw new IOException("Missing trusted journal parent");
        var parentBefore = Files.readAttributes(parent, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!parentBefore.isDirectory()) throw new IOException("Invalid trusted journal parent");
        // Do not recursively create unforced ancestors. The caller must provision an
        // existing trusted parent; verify directory-force support before creating a leaf.
        if (writable) {
            forceDirectory(parent);
            try {
                Files.createDirectory(this.directory);
            } catch (java.nio.file.FileAlreadyExistsException existing) {
                // Reopening existing evidence is permitted; never replace a file or link.
            }
        }
        var attributes = Files.readAttributes(this.directory, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!attributes.isDirectory()) throw new IOException("Invalid journal directory");
        this.directoryKey = attributes.fileKey();
        if (writable) {
            forceDirectory(this.directory);
            forceDirectory(parent);
        }
        var parentAfter = Files.readAttributes(parent, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!parentAfter.isDirectory() || (parentBefore.fileKey() != null && !parentBefore.fileKey().equals(parentAfter.fileKey()))) {
            throw new IOException("Trusted journal parent changed during initialization");
        }
        requireDirectory();
    }

    /**
     * Inspect an already existing, offline incident copy even when the filesystem
     * does not support the writer's strict directory force. Never creates a path
     * or exposes a writable journal. A missing directory is an error, not an
     * empty journal. Results are diagnostic only: no admission, replay, refund,
     * completion, unlock or durability decision may be based on them.
     */
    public static List<PendingSummary> inspectExisting(Path directory) throws IOException {
        synchronized (JOURNAL_LOCK) {
            return new RocketRecoveryJournal(directory, false).inspectPending();
        }
    }

    public record Diagnostic(Receipt receipt, Optional<Outcome> outcome, List<OverflowEvidence> overflow) {
        public Diagnostic {
            Objects.requireNonNull(receipt);
            Objects.requireNonNull(outcome);
            overflow = List.copyOf(overflow);
        }
    }

    /**
     * Read the exact prepared image and its outcome/overflow evidence from an
     * existing offline copy. Validate the complete outstanding index first so
     * orphaned, corrupt or overlapping evidence is not hidden by a site filter.
     * An absent source in a valid copy is not authority to admit a new launch.
     */
    public static Optional<Diagnostic> inspectExisting(Path directory, Site source) throws IOException {
        Objects.requireNonNull(source);
        synchronized (JOURNAL_LOCK) {
            var journal = new RocketRecoveryJournal(directory, false);
            var index = journal.inspectIndex();
            if (index.summaries().stream().noneMatch(summary -> summary.source().equals(source))) {
                return Optional.empty();
            }
            Receipt receipt = journal.readPending(source);
            return Optional.of(new Diagnostic(receipt, journal.readOutcome(receipt),
                    journal.readOverflowEvidence(receipt)));
        }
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
     * Read-only startup inventory of outstanding attempts. In-process writers are serialized
     * with this inspection. An unreadable, unknown or orphan record fails the entire
     * inspection, never becoming an empty registry. An outcome never releases a reservation.
     */
    public List<PendingSummary> inspectPending() throws IOException {
        synchronized (JOURNAL_LOCK) {
            return inspectIndex().summaries();
        }
    }

    private record Inspection(List<PendingSummary> summaries, Set<Site> sites, Set<UUID> attempts,
                              Set<UUID> overflowEntities, long reservedEntries, long reservedBytes) {}

    private record Budget(long entries, long bytes) {}

    /** Reserve room for the entire attempt before the first physical debit, not just its pending file. */
    private static Budget budget(Receipt receipt) throws IOException {
        int overflowCount = RocketRecoveryImage.plannedOverflowCount(receipt.image);
        long followups = 1L + 2L * overflowCount; // one outcome, intent and admission for every possible drop
        return new Budget(1L + followups,
                PENDING_OVERHEAD + (long) receipt.image.length + followups * FOLLOWUP_RECORD_BUDGET);
    }

    private Inspection inspectIndex() throws IOException {
        Set<String> names = entryNames();
        Set<String> recognized = new HashSet<>();
        List<PendingSummary> summaries = new ArrayList<>();
        Set<Site> reservedSites = new HashSet<>();
        Set<UUID> attempts = new HashSet<>();
        Set<UUID> overflowEntities = new HashSet<>();
        long reservedEntries = 0;
        long reservedBytes = 0;
        for (String name : names) {
            if (!name.endsWith(".pending")) continue;
            Site source = parsePendingName(name);
            Receipt receipt = readPending(source);
            Budget reservation = budget(receipt);
            reservedEntries += reservation.entries();
            reservedBytes += reservation.bytes();
            if (!attempts.add(receipt.attempt())) throw new IOException("Duplicate outstanding recovery attempt");
            for (Site site : occupiedSites(source, receipt.destination())) {
                if (!reservedSites.add(site)) throw new IOException("Overlapping outstanding rocket recovery sites");
            }
            Optional<Outcome> outcome = readOutcomeRecord(receipt);
            recognized.add(name);
            if (outcome.isPresent()) recognized.add(outcomePath(receipt).getFileName().toString());
            List<OverflowEvidence> overflow = inspectOverflow(receipt, names);
            if (outcome.orElse(null) == Outcome.COMMITTED_IN_MEMORY) {
                requireCompleteOverflow(receipt, overflow);
            }
            for (OverflowEvidence evidence : overflow) {
                if (!overflowEntities.add(evidence.entity())) {
                    throw new IOException("Duplicate overflow entity identity across outstanding attempts");
                }
                recognized.add(overflowPath(receipt, evidence.index(), false).getFileName().toString());
                if (evidence.admitted()) {
                    recognized.add(overflowPath(receipt, evidence.index(), true).getFileName().toString());
                }
            }
            summaries.add(new PendingSummary(source, receipt.destination(), receipt.attempt(), outcome));
        }
        if (!recognized.equals(names) || !names.equals(entryNames())) {
            throw new IOException("Unknown, orphaned or changing recovery journal entries");
        }
        return new Inspection(List.copyOf(summaries), Set.copyOf(reservedSites), Set.copyOf(attempts),
                Set.copyOf(overflowEntities), reservedEntries, reservedBytes);
    }

    private Set<String> entryNames() throws IOException {
        requireDirectory();
        Set<String> names = new TreeSet<>();
        long totalBytes = 0;
        try (var entries = Files.newDirectoryStream(directory)) {
            for (Path entry : entries) {
                if (names.size() >= MAX_INSPECTION_ENTRIES) throw new IOException("Recovery journal entry inspection limit exceeded");
                var attributes = Files.readAttributes(entry, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (!attributes.isRegularFile()) throw new IOException("Invalid recovery journal entry: " + entry.getFileName());
                long size = attributes.size();
                if (size < 0 || size > MAX_RECORD || size > MAX_INSPECTION_BYTES - totalBytes) {
                    throw new IOException("Recovery journal byte inspection limit exceeded");
                }
                totalBytes += size;
                names.add(entry.getFileName().toString());
            }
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
        synchronized (JOURNAL_LOCK) {
            requireDirectory();
            try {
                Files.readAttributes(pending(source), BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                return true;
            } catch (NoSuchFileException missing) {
                requireDirectory();
                return false;
            }
        }
    }

    private static Set<Site> occupiedSites(Site source, Site destination) throws IOException {
        Set<Site> sites = new HashSet<>();
        sites.add(source);
        if (source.y() != Integer.MIN_VALUE) {
            sites.add(new Site(source.world(), source.x(), source.y() - 1, source.z()));
        }
        if (!sites.add(destination)) throw new IOException("Rocket destination overlaps source or launch pad");
        return sites;
    }

    /** Read-only, fail-closed check of source, physical pad and landing sites. Outcomes do not unlock. */
    public boolean isReserved(Site site) throws IOException {
        synchronized (JOURNAL_LOCK) {
            Objects.requireNonNull(site);
            return inspectIndex().sites().contains(site);
        }
    }

    /**
     * Must succeed before any physical debit. Serialize admission within this plugin classloader,
     * including distinct journal instances. Cross-process writers are not supported.
     * Existing or partially written evidence is never replaced.
     */
    public void prepare(Receipt receipt) throws IOException {
        Objects.requireNonNull(receipt);
        synchronized (JOURNAL_LOCK) {
            if (hasPending(receipt.source())) {
                throw new java.nio.file.FileAlreadyExistsException(pending(receipt.source()).toString());
            }
            RocketRecoveryImage.validateNativeSiteBinding(receipt.image, receipt.source(), receipt.destination());
            RocketRecoveryImage.validatePreparedPayload(receipt.image);
            Set<Site> requested = occupiedSites(receipt.source(), receipt.destination());
            Inspection index = inspectIndex();
            for (Site site : requested) {
                if (index.sites().contains(site)) {
                    throw new java.nio.file.FileAlreadyExistsException("Recovery site already reserved: " + site);
                }
            }
            if (index.attempts().contains(receipt.attempt())) {
                throw new IOException("Recovery attempt identity already exists");
            }
            Budget reservation = budget(receipt);
            if (reservation.entries() > MAX_INSPECTION_ENTRIES - index.reservedEntries()
                    || reservation.bytes() > MAX_INSPECTION_BYTES - index.reservedBytes()) {
                throw new IOException("Recovery journal projected capacity exceeded before admission");
            }
            writeOnce(pending(receipt.source()), encode(receipt));
        }
    }

    public Receipt readPending(Site source) throws IOException {
        synchronized (JOURNAL_LOCK) {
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
                byte[] image = in.readNBytes(length);
                RocketRecoveryImage.validateNativeSiteBinding(image, storedSource, destination);
                RocketRecoveryImage.validatePreparedPayload(image);
                return new Receipt(storedSource, destination, attempt, image);
            }
        }
    }

    /** Records a single observed result without clearing the pending receipt or permitting replay. */
    public void recordOutcome(Receipt expected, Outcome outcome) throws IOException {
        synchronized (JOURNAL_LOCK) {
            requireDirectory();
            Objects.requireNonNull(outcome);
            byte[] prepared = encode(expected);
            if (!Arrays.equals(prepared, readBounded(pending(expected.source())))) {
                throw new IOException("Recovery receipt changed or belongs to another attempt");
            }
            if (Files.exists(outcomePath(expected), LinkOption.NOFOLLOW_LINKS)) {
                throw new java.nio.file.FileAlreadyExistsException(outcomePath(expected).toString());
            }
            // An in-memory commit cannot be recorded without every planned overflow
            // admission. Uncertain/rollback results may legitimately have partial evidence.
            if (outcome == Outcome.COMMITTED_IN_MEMORY) {
                inspectIndex();
                requireCompleteOverflow(expected, inspectOverflow(expected, entryNames()));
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
    }

    private Path outcomePath(Receipt receipt) {
        return directory.resolve(receipt.source().fileKey() + "_" + receipt.attempt() + ".outcome");
    }

    /** Read-only result inspection. Missing is distinct from corrupt, and never authorizes unlocking. */
    public Optional<Outcome> readOutcome(Receipt expected) throws IOException {
        synchronized (JOURNAL_LOCK) {
            Optional<Outcome> result = readOutcomeRecord(expected);
            if (result.orElse(null) == Outcome.COMMITTED_IN_MEMORY) {
                Set<String> names = entryNames();
                requireCompleteOverflow(expected, inspectOverflow(expected, names));
                if (!names.equals(entryNames())) throw new IOException("Overflow evidence changed during inspection");
            }
            return result;
        }
    }

    private static void requireCompleteOverflow(Receipt receipt, List<OverflowEvidence> evidence) throws IOException {
        int expectedCount = RocketRecoveryImage.plannedOverflowCount(receipt.image);
        if (evidence.size() != expectedCount || evidence.stream().anyMatch(entry -> !entry.admitted())) {
            throw new IOException("Committed outcome lacks complete planned overflow admissions");
        }
    }

    private Optional<Outcome> readOutcomeRecord(Receipt expected) throws IOException {
        synchronized (JOURNAL_LOCK) {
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
    }

    /**
     * A forced pre-spawn identity is not proof of admission. Even an admitted identity
     * does not prove the item is still present or was saved. Neither permits replay.
     */
    public record OverflowEvidence(int index, UUID world, UUID entity, boolean admitted) {}

    private Path overflowPath(Receipt receipt, int index, boolean admitted) {
        return directory.resolve(overflowPrefix(receipt) + index + (admitted ? ".admitted" : ".intent"));
    }

    private static String overflowPrefix(Receipt receipt) {
        return receipt.source().fileKey() + "_" + receipt.attempt() + "_overflow_";
    }

    private byte[] exactPrepared(Receipt receipt) throws IOException {
        requireDirectory();
        byte[] prepared = encode(receipt);
        if (!Arrays.equals(prepared, readBounded(pending(receipt.source())))) {
            throw new IOException("Overflow evidence does not bind the prepared attempt");
        }
        return prepared;
    }

    private static byte[] plannedOverflow(List<byte[]> planned, int index) throws IOException {
        if (index < 0 || index >= planned.size()) throw new IOException("Invalid planned overflow index");
        return planned.get(index);
    }

    private static byte[] overflowRecord(Receipt receipt, byte[] preparedDigest, int index, UUID world,
                                         UUID entity, byte[] planned, boolean admitted) throws IOException {
        if (!receipt.destination().world().equals(world) || entity == null) {
            throw new IOException("Invalid overflow entity identity");
        }
        try (var buffer = new ByteArrayOutputStream(); var out = new DataOutputStream(buffer)) {
            out.writeInt(OVERFLOW_MAGIC);
            out.writeBoolean(admitted);
            writeUuid(out, receipt.attempt());
            out.writeInt(index);
            writeUuid(out, world);
            writeUuid(out, entity);
            out.write(preparedDigest);
            out.write(digest(planned));
            out.flush();
            return checked(buffer.toByteArray());
        }
    }

    private OverflowEvidence readOverflowRecord(Receipt receipt, byte[] preparedDigest, byte[] planned,
                                               int index, boolean admitted) throws IOException {
        byte[] body = verify(readBounded(overflowPath(receipt, index, admitted)));
        try (var in = new DataInputStream(new ByteArrayInputStream(body))) {
            if (in.readInt() != OVERFLOW_MAGIC || in.readUnsignedByte() != (admitted ? 1 : 0)
                    || !receipt.attempt().equals(readUuid(in)) || in.readInt() != index) {
                throw new IOException("Invalid overflow receipt identity");
            }
            UUID world = readUuid(in);
            UUID entity = readUuid(in);
            if (!receipt.destination().world().equals(world) || in.available() != 2 * DIGEST_SIZE
                    || !MessageDigest.isEqual(preparedDigest, in.readNBytes(DIGEST_SIZE))
                    || !MessageDigest.isEqual(digest(planned), in.readNBytes(DIGEST_SIZE))) {
                throw new IOException("Overflow receipt digest or world mismatch");
            }
            return new OverflowEvidence(index, world, entity, admitted);
        }
    }

    /**
     * Called by a future owner-thread pre-spawn callback, before native admission.
     * The journal serializes evidence writes and inspections within its classloader. Failure to force
     * this receipt must abort admission; a partial receipt is intentionally not replaced.
     */
    public void recordOverflowIntent(Receipt receipt, int index, UUID world, UUID entity,
                                     byte[] nativeItem) throws IOException {
        synchronized (JOURNAL_LOCK) {
            if (readOutcome(receipt).isPresent()) throw new IOException("Overflow receipt follows terminal observed outcome");
            byte[] prepared = exactPrepared(receipt);
            byte[] planned = plannedOverflow(RocketRecoveryImage.decode(receipt.image()).overflow(), index);
            if (!Arrays.equals(planned, nativeItem)) throw new IOException("Overflow item differs from plan");
            // Preserve CREATE_NEW duplicate-slot semantics, but reject a reused entity
            // anywhere in the outstanding recovery set before creating new evidence.
            if (Files.exists(overflowPath(receipt, index, false), LinkOption.NOFOLLOW_LINKS)) {
                throw new java.nio.file.FileAlreadyExistsException(overflowPath(receipt, index, false).toString());
            }
            if (inspectIndex().overflowEntities().contains(entity)) {
                throw new IOException("Overflow entity already assigned to an outstanding attempt");
            }
            writeOnce(overflowPath(receipt, index, false),
                    overflowRecord(receipt, digest(prepared), index, world, entity, planned, false));
        }
    }

    /**
     * Called only after the native spawn event and exact live item verification succeed.
     * A missing, different or malformed intent cannot be promoted into admission.
     */
    public void recordOverflowAdmission(Receipt receipt, int index, UUID world, UUID entity,
                                        byte[] nativeItem) throws IOException {
        synchronized (JOURNAL_LOCK) {
            if (readOutcome(receipt).isPresent()) throw new IOException("Overflow receipt follows terminal observed outcome");
            byte[] prepared = exactPrepared(receipt);
            byte[] planned = plannedOverflow(RocketRecoveryImage.decode(receipt.image()).overflow(), index);
            if (!Arrays.equals(planned, nativeItem)) throw new IOException("Admitted overflow item differs from plan");
            // A corrupt or conflicting outstanding record cannot authorize admission.
            inspectIndex();
            OverflowEvidence intent = readOverflowRecord(receipt, digest(prepared), planned, index, false);
            if (!intent.world().equals(world) || !intent.entity().equals(entity)) {
                throw new IOException("Admitted overflow entity differs from intent");
            }
            writeOnce(overflowPath(receipt, index, true),
                    overflowRecord(receipt, digest(prepared), index, world, entity, planned, true));
        }
    }

    /** Read-only consistent in-process inspection. Missing admission remains uncertain. */
    public List<OverflowEvidence> readOverflowEvidence(Receipt receipt) throws IOException {
        synchronized (JOURNAL_LOCK) {
            exactPrepared(receipt);
            Set<String> names = entryNames();
            List<OverflowEvidence> evidence = inspectOverflow(receipt, names);
            if (!names.equals(entryNames())) throw new IOException("Overflow evidence changed during inspection");
            return evidence;
        }
    }

    private List<OverflowEvidence> inspectOverflow(Receipt receipt, Set<String> names) throws IOException {
        String prefix = overflowPrefix(receipt);
        Set<String> related = new HashSet<>();
        for (String name : names) if (name.startsWith(prefix)) related.add(name);
        if (related.isEmpty()) return List.of();
        byte[] preparedDigest = digest(exactPrepared(receipt));
        List<byte[]> planned = RocketRecoveryImage.decode(receipt.image()).overflow();
        Set<UUID> entities = new HashSet<>();
        List<OverflowEvidence> result = new ArrayList<>();
        for (int i = 0; i < planned.size(); i++) {
            boolean intentExists = related.remove(overflowPath(receipt, i, false).getFileName().toString());
            boolean admissionExists = related.remove(overflowPath(receipt, i, true).getFileName().toString());
            if (!intentExists) {
                if (admissionExists) throw new IOException("Orphaned overflow admission");
                continue;
            }
            OverflowEvidence intent = readOverflowRecord(receipt, preparedDigest, planned.get(i), i, false);
            if (!entities.add(intent.entity())) throw new IOException("Duplicate overflow entity identity");
            if (admissionExists) {
                OverflowEvidence admission = readOverflowRecord(receipt, preparedDigest, planned.get(i), i, true);
                if (!intent.world().equals(admission.world()) || !intent.entity().equals(admission.entity())) {
                    throw new IOException("Overflow admission differs from intent");
                }
                result.add(admission);
            } else {
                result.add(intent);
            }
        }
        if (!related.isEmpty()) throw new IOException("Unknown or misnamed overflow receipt");
        return List.copyOf(result);
    }

    private void writeOnce(Path path, byte[] bytes) throws IOException {
        if (!writable) throw new IOException("Diagnostic journal cannot write evidence");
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
        RocketRecoveryImage.validateNativeSiteBinding(receipt.image, receipt.source(), receipt.destination());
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
