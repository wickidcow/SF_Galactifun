package io.github.addoncommunity.galactifun.util;

import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;

/** One-shot, session-local authorization for planetary travel. */
public final class TeleportAccess {
    private static final TeleportPermitRegistry PERMITS = new TeleportPermitRegistry(System::nanoTime);

    private TeleportAccess() {}

    private static TeleportPermitRegistry.Destination destination(Location location) {
        if (location == null) return null;
        World world = location.getWorld();
        return world == null ? null : new TeleportPermitRegistry.Destination(
                world.getUID(), location.getX(), location.getY(), location.getZ());
    }

    /**
     * Reserve one destination for the current session and release only that
     * attempt on completion, including synchronous submission failures.
     * Future cleanup never accesses Bukkit persistent data or the world.
     */
    public static CompletableFuture<Boolean> teleport(Player player, Location location,
            boolean authorized, Function<Location, CompletableFuture<Boolean>> submit) {
        Location target = location.clone();
        TeleportPermitRegistry.Destination scope = destination(target);
        if (scope == null) return CompletableFuture.completedFuture(false);
        return PERMITS.submit(player.getUniqueId(), player, scope, authorized, () -> submit.apply(target));
    }

    public static boolean consume(Player player, Location location) {
        TeleportPermitRegistry.Destination scope = destination(location);
        return scope != null && PERMITS.consume(player.getUniqueId(), player, scope);
    }

    public static void disconnect(Player player) {
        PERMITS.disconnect(player.getUniqueId(), player);
    }

    public static void shutdown() {
        PERMITS.clear();
    }

    // Preserve binary compatibility for legacy callers, but never read or write
    // the old saved can_tp_alien_world byte. A saved permission is not evidence
    // of a currently authorized trip. Historical player data remains untouched.
    public static void grant(Entity entity) {
        PERMITS.grantLegacy(entity.getUniqueId(), entity);
    }

    public static void revoke(Entity entity) {
        PERMITS.revokeLegacy(entity.getUniqueId(), entity);
    }

    public static boolean consume(Player player) {
        return PERMITS.consume(player.getUniqueId(), player, null);
    }
}
