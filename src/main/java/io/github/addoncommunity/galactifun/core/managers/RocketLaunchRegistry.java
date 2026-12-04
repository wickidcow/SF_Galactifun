package io.github.addoncommunity.galactifun.core.managers;

import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.annotation.Nonnull;

/**
 * Process-local reservation registry for rocket launches.
 *
 * <p>The persistent Slimefun block data is still used for player-visible state, but this registry is the
 * atomic source of truth that prevents two callbacks from reserving the same rocket at the same time.</p>
 */
public final class RocketLaunchRegistry {

    private static final Map<String, Reservation> RESERVATIONS = new ConcurrentHashMap<>();

    private RocketLaunchRegistry() {
    }

    public enum State {
        RESERVED,
        LAUNCHING
    }

    public record Reservation(@Nonnull UUID owner, @Nonnull State state) {
    }

    public static boolean reserve(@Nonnull String rocketKey, @Nonnull UUID owner) {
        return reserveAttempt(rocketKey, owner).isPresent();
    }

    /**
     * Returns an opaque, process-local attempt identity. Callbacks must carry the exact
     * returned object rather than reconstructing it from owner and state.
     */
    @Nonnull
    public static Optional<Reservation> reserveAttempt(@Nonnull String rocketKey, @Nonnull UUID owner) {
        Reservation attempt = new Reservation(owner, State.RESERVED);
        return RESERVATIONS.putIfAbsent(rocketKey, attempt) == null ? Optional.of(attempt) : Optional.empty();
    }

    public static boolean isCurrentAttempt(@Nonnull String rocketKey, @Nonnull Reservation attempt) {
        return RESERVATIONS.get(rocketKey) == attempt;
    }

    /** Advances the exact reserved attempt once, returning its new launching identity. */
    @Nonnull
    public static Optional<Reservation> advanceAttempt(@Nonnull String rocketKey, @Nonnull Reservation attempt) {
        if (attempt.state() != State.RESERVED) return Optional.empty();
        Reservation launching = new Reservation(attempt.owner(), State.LAUNCHING);
        Reservation current = RESERVATIONS.computeIfPresent(rocketKey, (key, existing) ->
                existing == attempt ? launching : existing);
        return current == launching ? Optional.of(launching) : Optional.empty();
    }

    /** Releases only the exact current attempt; equal owner/state from an older attempt is insufficient. */
    public static boolean releaseAttempt(@Nonnull String rocketKey, @Nonnull Reservation attempt) {
        AtomicBoolean released = new AtomicBoolean();
        RESERVATIONS.computeIfPresent(rocketKey, (key, existing) -> {
            if (existing != attempt) return existing;
            released.set(true);
            return null;
        });
        return released.get();
    }

    public static boolean markLaunching(@Nonnull String rocketKey, @Nonnull UUID owner) {
        return RESERVATIONS.computeIfPresent(rocketKey, (key, reservation) -> {
            if (!reservation.owner().equals(owner)) {
                return reservation;
            }
            return new Reservation(owner, State.LAUNCHING);
        }) != null && isOwnedBy(rocketKey, owner, State.LAUNCHING);
    }

    public static boolean release(@Nonnull String rocketKey, @Nonnull UUID owner) {
        return RESERVATIONS.computeIfPresent(rocketKey, (key, reservation) ->
                reservation.owner().equals(owner) ? null : reservation
        ) == null;
    }

    public static boolean isLocked(@Nonnull String rocketKey) {
        return RESERVATIONS.containsKey(rocketKey);
    }

    public static boolean isOwnedBy(@Nonnull String rocketKey, @Nonnull UUID owner, @Nonnull State state) {
        Reservation reservation = RESERVATIONS.get(rocketKey);
        return reservation != null && reservation.owner().equals(owner) && reservation.state() == state;
    }

    @Nonnull
    public static Optional<Reservation> reservation(@Nonnull String rocketKey) {
        return Optional.ofNullable(RESERVATIONS.get(rocketKey));
    }

    static void clearForTests() {
        RESERVATIONS.clear();
    }
}
