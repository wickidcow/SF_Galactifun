package io.github.addoncommunity.galactifun.core.managers;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.nio.ByteBuffer;
import java.util.UUID;

import io.github.addoncommunity.galactifun.core.managers.RocketRecoveryJournal.Site;

/** Versioned opaque native images. This codec never replays or deserializes Bukkit items. */
public final class RocketRecoveryImage {
    private static final int MAGIC = 0x47464931;
    private static final int MAGIC_WITH_PAYLOAD = 0x47464932;
    private static final int NATIVE_BLOCK_MAGIC = 0x47464232;
    private static final int MAX_BYTES = 16 * 1024 * 1024;
    private static final int MAX_CARGO = 54;
    private static final int MAX_OVERFLOW = 1024;

    private RocketRecoveryImage() {}

    public record Slot(int index, byte[] item) {
        public Slot {
            if (index < 0 || index >= 54) throw new IllegalArgumentException("Invalid physical slot");
            item = copy(item);
        }

        @Override
        public byte[] item() {
            return item.clone();
        }
    }

    public record Image(byte[] source, byte[] pad, byte[] landing, List<Slot> cargo,
                        List<Slot> before, List<Slot> after, List<byte[]> overflow,
                        Optional<List<byte[]>> retainedPayload) {
        // GFI1 remains readable and byte-for-byte re-encodable; absence is not an empty payload.
        public Image(byte[] source, byte[] pad, byte[] landing, List<Slot> cargo,
                     List<Slot> before, List<Slot> after, List<byte[]> overflow) {
            this(source, pad, landing, cargo, before, after, overflow, Optional.empty());
        }

        public Image {
            source = required(source);
            pad = required(pad);
            landing = required(landing);
            cargo = slots(cargo);
            before = slots(before);
            after = slots(after);
            if (before.isEmpty() || before.size() % 9 != 0 || before.size() != after.size()) {
                throw new IllegalArgumentException("Invalid landing slot count");
            }
            for (int i = 0; i < before.size(); i++) {
                if (before.get(i).index() != i || after.get(i).index() != i) {
                    throw new IllegalArgumentException("Landing images must include every physical slot in order");
                }
            }
            if (overflow.size() > MAX_OVERFLOW) throw new IllegalArgumentException("Too many overflow items");
            long size = 4L + 3 * 4 + 4L * 4 + source.length + pad.length + landing.length;
            for (var group : List.of(cargo, before, after)) {
                for (Slot slot : group) size += 8L + slot.item.length;
            }
            for (byte[] item : overflow) {
                if (Objects.requireNonNull(item).length == 0) throw new IllegalArgumentException("Missing overflow image");
                size += 4L + item.length;
            }
            Objects.requireNonNull(retainedPayload);
            if (retainedPayload.isPresent()) {
                var payload = retainedPayload.orElseThrow();
                if (payload.size() > MAX_OVERFLOW) throw new IllegalArgumentException("Too many retained payload items");
                size += 4L;
                for (byte[] item : payload) {
                    if (Objects.requireNonNull(item).length == 0) throw new IllegalArgumentException("Missing retained payload image");
                    size += 4L + item.length;
                }
            }
            if (size > MAX_BYTES) throw new IllegalArgumentException("Recovery image too large");
            retainedPayload = retainedPayload.map(items -> items.stream().map(RocketRecoveryImage::required).toList());
            overflow = overflow.stream().map(RocketRecoveryImage::required).toList();
        }

        @Override public byte[] source() { return source.clone(); }
        @Override public byte[] pad() { return pad.clone(); }
        @Override public byte[] landing() { return landing.clone(); }
        @Override public List<byte[]> overflow() { return overflow.stream().map(byte[]::clone).toList(); }
        @Override public Optional<List<byte[]>> retainedPayload() {
            return retainedPayload.map(items -> items.stream().map(byte[]::clone).toList());
        }
    }

    public static byte[] encode(Image image) throws IOException {
        var buffer = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(buffer)) {
            out.writeInt(image.retainedPayload.isPresent() ? MAGIC_WITH_PAYLOAD : MAGIC);
            write(out, image.source);
            write(out, image.pad);
            write(out, image.landing);
            writeSlots(out, image.cargo);
            writeSlots(out, image.before);
            writeSlots(out, image.after);
            out.writeInt(image.overflow.size());
            for (byte[] item : image.overflow) write(out, item);
            if (image.retainedPayload.isPresent()) {
                var payload = image.retainedPayload.orElseThrow();
                out.writeInt(payload.size());
                for (byte[] item : payload) write(out, item);
            }
        }
        return buffer.toByteArray();
    }

    /**
     * An explicit GFI2 payload claims complete typed conservation. Verify that
     * claim at the journal boundary as well as at the transfer caller. A valid
     * checksum is not evidence that the planned quantities are conserved.
     * Historical GFI1 and opaque foundation receipts keep their original scope.
     */
    static void validatePreparedPayload(byte[] bytes) throws IOException {
        if (hasMagic(ByteBuffer.wrap(bytes), MAGIC_WITH_PAYLOAD)) {
            RocketRecoveryObservation.verifyPreparedConservation(decode(bytes));
        }
    }

    /** Opaque foundation receipts have no structured drop plan; recognized GFI1/GFI2 images must decode exactly. */
    static int plannedOverflowCount(byte[] bytes) throws IOException {
        ByteBuffer header = ByteBuffer.wrap(bytes);
        if (!hasMagic(header, MAGIC) && !hasMagic(header, MAGIC_WITH_PAYLOAD)) return 0;
        return decode(bytes).overflow.size();
    }

    /**
     * Bind the three captured GFB2 block headers to the outer receipt. This is a
     * structural check, not proof that a matching block still exists in a world.
     * Opaque foundation fixtures remain readable; mixed native/opaque headers are invalid.
     * Read only the bounded header slices, without copying or decoding the item payload.
     */
    static void validateNativeSiteBinding(byte[] bytes, Site source, Site destination) throws IOException {
        ByteBuffer envelope = ByteBuffer.wrap(bytes);
        if (!hasMagic(envelope, MAGIC) && !hasMagic(envelope, MAGIC_WITH_PAYLOAD)) return;
        envelope.getInt();
        ByteBuffer rocket = blockField(envelope);
        ByteBuffer pad = blockField(envelope);
        ByteBuffer landing = blockField(envelope);
        if (!hasMagic(rocket, NATIVE_BLOCK_MAGIC) && !hasMagic(pad, NATIVE_BLOCK_MAGIC)
                && !hasMagic(landing, NATIVE_BLOCK_MAGIC)) return;
        if (source.y() == Integer.MIN_VALUE) throw new IOException("Invalid native launch pad coordinate");
        verifySite(rocket, source);
        verifySite(pad, new Site(source.world(), source.x(), source.y() - 1, source.z()));
        verifySite(landing, destination);
    }

    private static boolean hasMagic(ByteBuffer bytes, int magic) {
        return bytes.remaining() >= Integer.BYTES && bytes.getInt(bytes.position()) == magic;
    }

    private static ByteBuffer blockField(ByteBuffer envelope) throws IOException {
        if (envelope.remaining() < Integer.BYTES) throw new IOException("Truncated recovery block length");
        int length = envelope.getInt();
        if (length <= 0 || length > MAX_BYTES || length > envelope.remaining()) {
            throw new IOException("Invalid recovery block length");
        }
        ByteBuffer field = envelope.slice();
        field.limit(length);
        envelope.position(envelope.position() + length);
        return field;
    }

    private static void verifySite(ByteBuffer block, Site expected) throws IOException {
        if (block.remaining() < 32 || !hasMagic(block, NATIVE_BLOCK_MAGIC)) {
            throw new IOException("Missing or truncated native recovery block header");
        }
        block.getInt();
        Site actual = new Site(new UUID(block.getLong(), block.getLong()),
                block.getInt(), block.getInt(), block.getInt());
        if (!expected.equals(actual)) throw new IOException("Native recovery block site differs from receipt");
    }

    public static Image decode(byte[] bytes) throws IOException {
        if (bytes.length > MAX_BYTES) throw new IOException("Recovery image too large");
        try (var in = new DataInputStream(new ByteArrayInputStream(bytes))) {
            int magic = in.readInt();
            if (magic != MAGIC && magic != MAGIC_WITH_PAYLOAD) throw new IOException("Unknown recovery image version");
            byte[] source = read(in);
            byte[] pad = read(in);
            byte[] landing = read(in);
            List<Slot> cargo = readSlots(in);
            List<Slot> before = readSlots(in);
            List<Slot> after = readSlots(in);
            int count = count(in, MAX_OVERFLOW);
            List<byte[]> overflow = new ArrayList<>(count);
            for (int i = 0; i < count; i++) overflow.add(read(in));
            Optional<List<byte[]>> retained = Optional.empty();
            if (magic == MAGIC_WITH_PAYLOAD) {
                int payloadCount = count(in, MAX_OVERFLOW);
                List<byte[]> payload = new ArrayList<>(payloadCount);
                for (int i = 0; i < payloadCount; i++) payload.add(read(in));
                retained = Optional.of(payload);
            }
            if (in.available() != 0) throw new IOException("Trailing recovery image data");
            return new Image(source, pad, landing, cargo, before, after, overflow, retained);
        } catch (IllegalArgumentException invalid) {
            throw new IOException("Invalid recovery image", invalid);
        }
    }

    private static List<Slot> slots(List<Slot> values) {
        if (values.size() > MAX_CARGO) throw new IllegalArgumentException("Too many physical slots");
        var seen = new HashSet<Integer>();
        for (Slot slot : values) {
            if (!seen.add(slot.index())) throw new IllegalArgumentException("Duplicate physical slot");
        }
        return List.copyOf(values);
    }

    private static byte[] copy(byte[] bytes) {
        Objects.requireNonNull(bytes);
        if (bytes.length > MAX_BYTES) throw new IllegalArgumentException("Native image too large");
        return bytes.clone();
    }

    private static byte[] required(byte[] bytes) {
        if (Objects.requireNonNull(bytes).length == 0) throw new IllegalArgumentException("Missing native image");
        return copy(bytes);
    }

    private static void write(DataOutputStream out, byte[] bytes) throws IOException {
        out.writeInt(bytes.length);
        out.write(bytes);
    }

    private static byte[] read(DataInputStream in) throws IOException {
        int length = count(in, MAX_BYTES);
        if (length > in.available()) throw new IOException("Truncated native image");
        return in.readNBytes(length);
    }

    private static int count(DataInputStream in, int max) throws IOException {
        int count = in.readInt();
        if (count < 0 || count > max) throw new IOException("Invalid recovery image count");
        return count;
    }

    private static void writeSlots(DataOutputStream out, List<Slot> slots) throws IOException {
        out.writeInt(slots.size());
        for (Slot slot : slots) {
            out.writeInt(slot.index());
            write(out, slot.item);
        }
    }

    private static List<Slot> readSlots(DataInputStream in) throws IOException {
        int count = count(in, MAX_CARGO);
        List<Slot> slots = new ArrayList<>(count);
        for (int i = 0; i < count; i++) slots.add(new Slot(in.readInt(), read(in)));
        return slots;
    }
}
