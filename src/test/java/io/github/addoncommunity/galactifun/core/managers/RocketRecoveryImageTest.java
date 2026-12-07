package io.github.addoncommunity.galactifun.core.managers;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.github.addoncommunity.galactifun.core.managers.RocketRecoveryImage.Image;
import io.github.addoncommunity.galactifun.core.managers.RocketRecoveryImage.Slot;
import io.github.addoncommunity.galactifun.core.managers.RocketRecoveryJournal.Receipt;
import io.github.addoncommunity.galactifun.core.managers.RocketRecoveryJournal.Site;

class RocketRecoveryImageTest {
    @TempDir java.nio.file.Path directory;
    private final byte[] payload = {0, -1, 5, 0};
    private final List<Slot> before = IntStream.range(0, 27)
            .mapToObj(i -> new Slot(i, i == 2 ? payload : new byte[0])).toList();
    private final List<Slot> after = IntStream.range(0, 27)
            .mapToObj(i -> new Slot(i, payload)).toList();
    private final List<Slot> cargo = List.of(new Slot(12, payload), new Slot(53, new byte[0]));

    private Image image() {
        return new Image(payload, payload, payload, cargo, before, after, List.of(payload));
    }

    @Test
    void exactPhysicalBytesSurviveAReopenedJournal() throws Exception {
        Image image = image();
        byte[] encoded = RocketRecoveryImage.encode(image);
        payload[0] = 99;
        image.source()[0] = 88;
        image.cargo().get(0).item()[0] = 77;
        image.overflow().get(0)[0] = 66;
        assertArrayEquals(encoded, RocketRecoveryImage.encode(image));
        Site source = new Site(UUID.randomUUID(), Integer.MIN_VALUE, -64, Integer.MAX_VALUE);
        Site destination = new Site(UUID.randomUUID(), -3, 320, 4);
        var journal = new RocketRecoveryJournal(directory);
        journal.prepare(new Receipt(source, destination, UUID.randomUUID(), encoded));
        byte[] restored = new RocketRecoveryJournal(directory).readPending(source).image();
        assertArrayEquals(encoded, RocketRecoveryImage.encode(RocketRecoveryImage.decode(restored)));
        assertEquals(53, RocketRecoveryImage.decode(restored).cargo().get(1).index());
        assertArrayEquals(new byte[0], RocketRecoveryImage.decode(restored).before().get(0).item());
    }

    @Test
    void retainedPayloadIsExplicitExactAndVersioned() throws Exception {
        byte[] first = {1, 2, 3};
        byte[] second = {4, 5};
        Image current = new Image(payload, payload, payload, cargo, before, after, List.of(payload),
                java.util.Optional.of(List.of(first, second)));
        byte[] encoded = RocketRecoveryImage.encode(current);
        assertEquals(0x47464932, ByteBuffer.wrap(encoded).getInt());
        first[0] = 99;
        current.retainedPayload().orElseThrow().getFirst()[0] = 88;
        assertArrayEquals(encoded, RocketRecoveryImage.encode(current));
        Image decoded = RocketRecoveryImage.decode(encoded);
        assertArrayEquals(new byte[] {1, 2, 3}, decoded.retainedPayload().orElseThrow().get(0));
        assertArrayEquals(second, decoded.retainedPayload().orElseThrow().get(1));
        assertArrayEquals(encoded, RocketRecoveryImage.encode(decoded));
        assertEquals(1, RocketRecoveryImage.plannedOverflowCount(encoded));
        assertThrows(IOException.class, () -> RocketRecoveryImage.decode(Arrays.copyOf(encoded, encoded.length - 1)));
        assertThrows(IllegalArgumentException.class, () -> new Image(payload, payload, payload, cargo, before, after,
                List.of(), java.util.Optional.of(List.of(new byte[0]))));
        assertThrows(IllegalArgumentException.class, () -> new Image(payload, payload, payload, cargo, before, after,
                List.of(), java.util.Optional.of(Collections.nCopies(1025, new byte[] {1}))));
        assertThrows(IllegalArgumentException.class, () -> new Image(payload, payload, payload, cargo, before, after,
                List.of(), java.util.Optional.of(Collections.nCopies(1024, new byte[32768]))));
        byte[] legacy = RocketRecoveryImage.encode(image());
        assertEquals(0x47464931, ByteBuffer.wrap(legacy).getInt());
        assertTrue(RocketRecoveryImage.decode(legacy).retainedPayload().isEmpty());
        assertArrayEquals(legacy, RocketRecoveryImage.encode(RocketRecoveryImage.decode(legacy)));
        Image explicitEmpty = new Image(payload, payload, payload, cargo, before, after, List.of(),
                java.util.Optional.of(List.of()));
        assertTrue(RocketRecoveryImage.decode(RocketRecoveryImage.encode(explicitEmpty)).retainedPayload().orElseThrow().isEmpty());
        Site source = new Site(UUID.randomUUID(), -12, 80, 34);
        Site target = new Site(UUID.randomUUID(), 56, 80, -78);
        var journal = new RocketRecoveryJournal(directory);
        // These opaque, deliberately incomplete codec bytes are not a conserved native plan.
        // The codec round-trip above remains valid, but journal admission must fail closed.
        assertThrows(IOException.class, () -> journal.prepare(new Receipt(source, target, UUID.randomUUID(), encoded)));
        assertFalse(journal.hasPending(source));
        assertTrue(journal.inspectPending().isEmpty());
        try (var entries = java.nio.file.Files.list(directory)) {
            assertEquals(0, entries.count());
        }
    }

    @Test
    void rejectsEveryTruncatedPrefixAndInvalidLengths() throws Exception {
        byte[] bytes = RocketRecoveryImage.encode(image());
        for (int length = 0; length < bytes.length; length++) {
            byte[] truncated = Arrays.copyOf(bytes, length);
            assertThrows(IOException.class, () -> RocketRecoveryImage.decode(truncated));
        }
        assertThrows(IOException.class, () -> RocketRecoveryImage.decode(Arrays.copyOf(bytes, bytes.length + 1)));
        byte[] invalid = bytes.clone();
        ByteBuffer.wrap(invalid).putInt(4, Integer.MAX_VALUE);
        assertThrows(IOException.class, () -> RocketRecoveryImage.decode(invalid));
    }

    @Test
    void duplicateOrIncompleteSlotsAndOversizedImagesAreRejected() {
        assertThrows(IllegalArgumentException.class, () -> new Image(payload, payload, payload,
                List.of(cargo.getFirst(), cargo.getFirst()), before, after, List.of()));
        assertThrows(IllegalArgumentException.class, () -> new Image(payload, payload, payload,
                cargo, before.subList(1, 10), after.subList(1, 10), List.of()));
        assertThrows(IllegalArgumentException.class, () -> new Image(payload, payload, payload,
                cargo, before, after, Collections.nCopies(1024, new byte[32768])));
    }
}
