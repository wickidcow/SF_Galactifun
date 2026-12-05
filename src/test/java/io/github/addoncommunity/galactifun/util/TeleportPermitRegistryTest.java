package io.github.addoncommunity.galactifun.util;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class TeleportPermitRegistryTest {
    private final AtomicLong clock = new AtomicLong();
    private final TeleportPermitRegistry permits = new TeleportPermitRegistry(clock::get);
    private final UUID owner = UUID.randomUUID();
    private final Object session = new Object();
    private final TeleportPermitRegistry.Destination target =
            new TeleportPermitRegistry.Destination(UUID.randomUUID(), 1.5, 64, -3.5);

    @Test
    void permissionMatchesSessionWorldAndCoordinatesAndIsConsumedOnce() {
        var nativeFuture = new CompletableFuture<Boolean>();
        var result = permits.submit(owner, session, target, true, () -> nativeFuture);
        assertFalse(permits.consume(owner, new Object(), target));
        assertFalse(permits.consume(owner, session,
                new TeleportPermitRegistry.Destination(UUID.randomUUID(), 1.5, 64, -3.5)));
        assertFalse(permits.consume(owner, session,
                new TeleportPermitRegistry.Destination(target.world(), 1.5, 65, -3.5)));
        assertFalse(permits.consume(owner, session, null));
        assertTrue(permits.consume(owner, session, target));
        assertFalse(permits.consume(owner, session, target));
        assertFalse(permits.submit(owner, session, target, true, () -> {
            throw new AssertionError("overlapping teleport submitted");
        }).join());
        nativeFuture.complete(true);
        assertTrue(result.join());
        assertFalse(permits.consume(owner, session, target));
    }

    @Test
    void synchronousThrowNullFutureAndExceptionalCompletionReleaseOnlyTheirPermit() {
        assertThrows(CompletionException.class, () -> permits.submit(owner, session, target, true,
                () -> { throw new IllegalStateException("submission failed"); }).join());
        assertFalse(permits.consume(owner, session, target));
        assertThrows(CompletionException.class, () ->
                permits.submit(owner, session, target, true, () -> null).join());
        assertFalse(permits.consume(owner, session, target));
        var nativeFuture = new CompletableFuture<Boolean>();
        var result = permits.submit(owner, session, target, true, () -> nativeFuture);
        nativeFuture.completeExceptionally(new IllegalStateException("native failure"));
        assertThrows(CompletionException.class, result::join);
        assertFalse(permits.consume(owner, session, target));
        assertTrue(permits.submit(owner, session, target, true,
                () -> CompletableFuture.completedFuture(true)).join());
    }

    @Test
    void expirationDisablesAccessWithoutAllowingOverlappingSubmission() {
        var nativeFuture = new CompletableFuture<Boolean>();
        permits.submit(owner, session, target, true, () -> nativeFuture);
        clock.addAndGet(TimeUnit.MINUTES.toNanos(2));
        assertFalse(permits.consume(owner, session, target));
        assertFalse(permits.submit(owner, session, target, true, () -> {
            throw new AssertionError("expired but unsettled teleport submitted");
        }).join());
        nativeFuture.complete(false);
        assertTrue(permits.submit(owner, session, target, true,
                () -> CompletableFuture.completedFuture(true)).join());
    }

    @Test
    void oldCompletionAndQuitCannotClearNewSession() {
        var old = new CompletableFuture<Boolean>();
        permits.submit(owner, session, target, true, () -> old);
        permits.disconnect(owner, session);
        Object reconnect = new Object();
        var current = new CompletableFuture<Boolean>();
        permits.submit(owner, reconnect, target, true, () -> current);
        old.complete(false);
        permits.disconnect(owner, session);
        assertFalse(permits.consume(owner, session, target));
        assertTrue(permits.consume(owner, reconnect, target));
        current.complete(true);
    }

    @Test
    void callerCancellationDoesNotCancelCleanupOnNativeCompletion() {
        var nativeFuture = new CompletableFuture<Boolean>();
        var result = permits.submit(owner, session, target, true, () -> nativeFuture);
        assertTrue(result.cancel(false));
        assertFalse(nativeFuture.isCancelled());
        assertFalse(permits.submit(owner, session, target, true, () -> {
            throw new AssertionError("cancelled view does not settle native operation");
        }).join());
        nativeFuture.complete(false);
        assertFalse(permits.consume(owner, session, target));
        assertTrue(permits.submit(owner, session, target, true,
                () -> CompletableFuture.completedFuture(true)).join());
    }

    @Test
    void legacyMethodsCannotReplaceOrRevokeScopedPermitAndShutdownClearsIt() {
        var future = new CompletableFuture<Boolean>();
        permits.submit(owner, session, target, true, () -> future);
        permits.grantLegacy(owner, session);
        permits.revokeLegacy(owner, session);
        assertFalse(permits.consume(owner, session, null));
        assertTrue(permits.consume(owner, session, target));
        permits.clear();
        permits.grantLegacy(owner, session);
        future.complete(false);
        assertTrue(permits.consume(owner, session, null));
        assertFalse(permits.consume(owner, session, null));
    }

    @Test
    void unprivilegedTravelDoesNotAuthorizePlanetaryAdmission() {
        var nativeFuture = new CompletableFuture<Boolean>();
        var result = permits.submit(owner, session, target, false, () -> nativeFuture);
        assertFalse(permits.consume(owner, session, target));
        nativeFuture.complete(false);
        assertFalse(result.join());
    }
}
