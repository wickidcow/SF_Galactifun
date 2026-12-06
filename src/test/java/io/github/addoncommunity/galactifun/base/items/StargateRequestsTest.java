package io.github.addoncommunity.galactifun.base.items;

import static org.junit.jupiter.api.Assertions.*;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class StargateRequestsTest {
    @Test
    void cooldownAndActualCompletionAreBothRequiredInEitherOrder() {
        for (boolean cooldownFirst : new boolean[] {true, false}) {
            var registry = new StargateRequests();
            var uuid = UUID.randomUUID();
            var session = new Object();
            var entry = registry.begin(uuid, session);
            assertNotNull(entry);
            assertNull(registry.begin(uuid, session));
            if (cooldownFirst) registry.cooldownElapsed(entry);
            else registry.settle(entry);
            assertTrue(registry.isCurrent(entry));
            assertNull(registry.begin(uuid, session));
            if (cooldownFirst) registry.settle(entry);
            else registry.cooldownElapsed(entry);
            assertFalse(registry.isCurrent(entry));
            assertNotNull(registry.begin(uuid, session));
        }
    }

    @Test
    void retiredSessionAndOldCallbacksCannotUnlockNewEntry() {
        var registry = new StargateRequests();
        var uuid = UUID.randomUUID();
        var original = new Object();
        var next = new Object();
        var old = registry.begin(uuid, original);
        registry.disconnect(uuid, next);
        assertTrue(registry.isCurrent(old));
        registry.disconnect(uuid, original);
        var entry = registry.begin(uuid, next);
        assertNotNull(entry);
        registry.settle(old);
        registry.cooldownElapsed(old);
        registry.disconnect(uuid, original);
        assertTrue(registry.isCurrent(entry));
        registry.clear();
        var afterShutdown = registry.begin(uuid, next);
        registry.cooldownElapsed(entry);
        registry.settle(entry);
        assertTrue(registry.isCurrent(afterShutdown));
    }

    @Test
    void simultaneousEntriesForSameUuidAdmitOnlyOne() throws Exception {
        var registry = new StargateRequests();
        var uuid = UUID.randomUUID();
        var start = new CountDownLatch(1);
        var admitted = new AtomicInteger();
        Runnable attempt = () -> {
            try {
                start.await();
                if (registry.begin(uuid, new Object()) != null) admitted.incrementAndGet();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
        };
        var first = new Thread(attempt);
        var second = new Thread(attempt);
        first.start();
        second.start();
        start.countDown();
        first.join();
        second.join();
        assertEquals(1, admitted.get());
    }
}
