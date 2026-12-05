package io.github.addoncommunity.galactifun.util;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/** In-memory, one-shot travel permissions. No player/world persistence is used. */
final class TeleportPermitRegistry {
    private static final long VALIDITY_NANOS = TimeUnit.MINUTES.toNanos(2);
    private final LongSupplier clock;
    private final Map<UUID, Permit> active = new HashMap<>();

    record Destination(UUID world, double x, double y, double z) {
        Destination {
            Objects.requireNonNull(world, "destination world");
        }
    }

    private static final class Permit {
        final UUID owner;
        final Object session;
        final Destination destination;
        final boolean authorized;
        final boolean legacy;
        final long started;
        boolean consumed;

        Permit(UUID owner, Object session, Destination destination, boolean authorized,
               boolean legacy, long started) {
            this.owner = owner;
            this.session = session;
            this.destination = destination;
            this.authorized = authorized;
            this.legacy = legacy;
            this.started = started;
        }
    }

    TeleportPermitRegistry(LongSupplier clock) {
        this.clock = Objects.requireNonNull(clock);
    }

    private boolean expired(Permit permit) {
        return clock.getAsLong() - permit.started >= VALIDITY_NANOS;
    }

    private synchronized Permit begin(UUID owner, Object session, Destination destination,
                                      boolean authorized, boolean legacy) {
        Objects.requireNonNull(owner);
        Objects.requireNonNull(session);
        Permit existing = active.get(owner);
        if (existing != null && existing.legacy && expired(existing)) {
            active.remove(owner, existing);
            existing = null;
        }
        // A scoped operation stays exclusive until it settles or that session quits.
        // Expiration disables permission, not the in-flight operation lock.
        if (existing != null) return null;
        Permit permit = new Permit(owner, session, destination, authorized, legacy, clock.getAsLong());
        active.put(owner, permit);
        return permit;
    }

    CompletableFuture<Boolean> submit(UUID owner, Object session, Destination destination,
                                      boolean authorized, Supplier<CompletableFuture<Boolean>> operation) {
        Objects.requireNonNull(destination);
        Objects.requireNonNull(operation);
        Permit permit = begin(owner, session, destination, authorized, false);
        if (permit == null) return CompletableFuture.completedFuture(false);
        boolean attached = false;
        try {
            // Return a separate result. Cancelling the caller's view must not
            // cancel the cleanup attached to the actual submitted teleport.
            CompletableFuture<Boolean> result = new CompletableFuture<>();
            Objects.requireNonNull(operation.get(), "teleport future").whenComplete((success, failure) -> {
                finish(permit);
                if (failure != null) result.completeExceptionally(failure);
                else result.complete(success);
            });
            attached = true;
            return result;
        } catch (RuntimeException failure) {
            return CompletableFuture.failedFuture(failure);
        } finally {
            if (!attached) finish(permit);
        }
    }

    synchronized boolean consume(UUID owner, Object session, Destination destination) {
        Permit permit = active.get(owner);
        if (permit == null || permit.session != session || !permit.authorized || permit.consumed
                || expired(permit) || (!permit.legacy && !permit.destination.equals(destination))) {
            return false;
        }
        permit.consumed = true;
        if (permit.legacy) active.remove(owner, permit);
        return true;
    }

    // Retain the old public TeleportAccess signatures as explicitly unscoped,
    // process-local compatibility calls; they cannot replace a scoped permit.
    void grantLegacy(UUID owner, Object session) {
        begin(owner, session, null, true, true);
    }

    synchronized void revokeLegacy(UUID owner, Object session) {
        Permit permit = active.get(owner);
        if (permit != null && permit.legacy && permit.session == session) active.remove(owner, permit);
    }

    private synchronized void finish(Permit permit) {
        active.remove(permit.owner, permit);
    }

    synchronized void disconnect(UUID owner, Object session) {
        Permit permit = active.get(owner);
        if (permit != null && permit.session == session) active.remove(owner, permit);
    }

    synchronized void clear() {
        active.clear();
    }
}
