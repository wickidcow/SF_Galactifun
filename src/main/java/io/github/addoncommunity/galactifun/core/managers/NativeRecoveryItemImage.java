package io.github.addoncommunity.galactifun.core.managers;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.CRC32;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

/**
 * Strict, bounded equality of detached native NBT item images. Only compound
 * entry order and the gzip envelope may differ. No data fixer or item rebuild.
 * Raw string bytes, numeric bit patterns, tag types and list order are retained.
 */
final class NativeRecoveryItemImage {
    private static final int LIMIT = 1024 * 1024;
    private static final int MAX_ENTRIES = 65536;

    private NativeRecoveryItemImage() {}

    private record Tag(int type, Object value) {}
    private record Sequence(int type, List<Tag> values) {}

    static Object decode(byte[] bytes) throws IOException {
        if (bytes.length == 0) return ByteBuffer.allocate(0).asReadOnlyBuffer();
        return parse(raw(bytes));
    }

    private static byte[] raw(byte[] bytes) throws IOException {
        if (bytes.length > LIMIT) throw new IOException("Oversized native item image");
        return bytes.length >= 2 && bytes[0] == (byte) 0x1f && bytes[1] == (byte) 0x8b
                ? inflate(bytes) : bytes;
    }

    private static Tag parse(byte[] raw) throws IOException {
        try (var in = new DataInputStream(new ByteArrayInputStream(raw))) {
            if (in.readUnsignedByte() != 10 || in.readUnsignedShort() != 0)
                throw new IOException("Expected unnamed native item compound");
            Tag root = read(in, 10, 0);
            if (in.read() != -1) throw new IOException("Trailing native item data");
            return root;
        }
    }

    // For conservation only, remove the top-level quantity from the identity.
    // No component, nested count, data version, numeric tag type or string is normalized.
    record Counted(Object identity, int count, int expandedBytes) {}

    static Counted counted(byte[] bytes) throws IOException {
        byte[] raw = raw(bytes);
        Tag root = parse(raw);
        if (!(root.value() instanceof Map<?, ?> compound)) throw new IOException("Expected native item compound");
        var countKey = ByteBuffer.wrap(new byte[] {'c', 'o', 'u', 'n', 't'});
        var idKey = ByteBuffer.wrap(new byte[] {'i', 'd'});
        if (!(compound.get(countKey) instanceof Tag count) || count.type() != 3
                || !(count.value() instanceof ByteBuffer value) || value.remaining() != 4
                || value.getInt(value.position()) <= 0) {
            throw new IOException("Invalid native item quantity");
        }
        if (!(compound.get(idKey) instanceof Tag id) || id.type() != 8
                || !(id.value() instanceof ByteBuffer name) || !name.hasRemaining()) {
            throw new IOException("Missing native item identifier");
        }
        var identity = new HashMap<Object, Object>(compound);
        identity.remove(countKey);
        return new Counted(Map.copyOf(identity), value.getInt(value.position()), raw.length);
    }

    // Native Java gzip writer uses a single member and no optional headers.
    // Reject other envelopes rather than allowing a lenient decoder to ignore
    // a concatenated member, trailing bytes or a malformed checksum.
    private static byte[] inflate(byte[] bytes) throws IOException {
        if (bytes.length < 18 || bytes[2] != 8 || bytes[3] != 0)
            throw new IOException("Unsupported native gzip envelope");
        var inflater = new Inflater(true);
        try {
            inflater.setInput(bytes, 10, bytes.length - 18);
            var out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            while (!inflater.finished()) {
                int n = inflater.inflate(buffer);
                if (n == 0 && !inflater.finished()) throw new IOException("Incomplete native gzip stream");
                if (out.size() + n > LIMIT) throw new IOException("Oversized inflated item");
                out.write(buffer, 0, n);
            }
            if (inflater.getRemaining() != 0) throw new IOException("Trailing compressed item data");
            byte[] raw = out.toByteArray();
            var trailer = ByteBuffer.wrap(bytes, bytes.length - 8, 8).order(ByteOrder.LITTLE_ENDIAN);
            var crc = new CRC32();
            crc.update(raw);
            if (Integer.toUnsignedLong(trailer.getInt()) != crc.getValue() || trailer.getInt() != raw.length)
                throw new IOException("Invalid native gzip trailer");
            return raw;
        } catch (DataFormatException invalid) {
            throw new IOException("Invalid native gzip stream", invalid);
        } finally {
            inflater.end();
        }
    }

    private static ByteBuffer exact(DataInputStream in, int length) throws IOException {
        if (length < 0 || length > in.available()) throw new IOException("Truncated native item field");
        return ByteBuffer.wrap(in.readNBytes(length)).asReadOnlyBuffer();
    }

    private static int length(DataInputStream in, int max) throws IOException {
        int length = in.readInt();
        if (length < 0 || length > max) throw new IOException("Invalid native item field length");
        return length;
    }

    private static Tag read(DataInputStream in, int type, int depth) throws IOException {
        if (depth >= 64) throw new IOException("Excessive native item depth");
        Object value = switch (type) {
            case 1 -> exact(in, 1);
            case 2 -> exact(in, 2);
            case 3, 5 -> exact(in, 4);
            case 4, 6 -> exact(in, 8);
            case 7 -> exact(in, length(in, LIMIT));
            case 8 -> exact(in, in.readUnsignedShort());
            case 9 -> {
                int subtype = in.readUnsignedByte();
                int count = length(in, MAX_ENTRIES);
                if (subtype > 12 || (subtype == 0 && count != 0))
                    throw new IOException("Invalid native list type");
                List<Tag> tags = new ArrayList<>();
                for (int i = 0; i < count; i++) tags.add(read(in, subtype, depth + 1));
                yield new Sequence(subtype, List.copyOf(tags));
            }
            case 10 -> {
                Map<ByteBuffer, Tag> tags = new HashMap<>();
                for (;;) {
                    int subtype = in.readUnsignedByte();
                    if (subtype == 0) break;
                    if (tags.size() >= MAX_ENTRIES) throw new IOException("Too many native compound entries");
                    var key = exact(in, in.readUnsignedShort());
                    if (tags.putIfAbsent(key, read(in, subtype, depth + 1)) != null)
                        throw new IOException("Duplicate native compound key");
                }
                yield Map.copyOf(tags);
            }
            case 11 -> exact(in, length(in, MAX_ENTRIES) * 4);
            case 12 -> exact(in, length(in, MAX_ENTRIES) * 8);
            default -> throw new IOException("Unknown native item tag: " + type);
        };
        return new Tag(type, value);
    }
}
