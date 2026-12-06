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
