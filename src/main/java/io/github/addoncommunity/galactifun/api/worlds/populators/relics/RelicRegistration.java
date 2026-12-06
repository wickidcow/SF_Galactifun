package io.github.addoncommunity.galactifun.api.worlds.populators.relics;

import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Level;

import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Marker;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.world.ChunkLoadEvent;
import org.bukkit.event.world.EntitiesLoadEvent;
import org.bukkit.generator.LimitedRegion;
import org.bukkit.persistence.PersistentDataType;

import io.github.addoncommunity.galactifun.Galactifun;
import io.github.addoncommunity.galactifun.util.SFStorage;
import io.github.thebusybiscuit.slimefun4.implementation.Slimefun;

/**
 * Experimental native generation handoff. A chunk worker never submits a plugin task or writes
 * Slimefun storage. Native marker evidence travels with generated entities until the main thread
 * can inspect the real chunk. This is not an atomic transaction between Minecraft and Slimefun.
 */
public final class RelicRegistration implements Listener {

    private static final NamespacedKey RECORD = new NamespacedKey("galactifun", "generated_relic");
    private static final NamespacedKey ATTEMPTED = new NamespacedKey("galactifun", "generated_relic_attempted");

    private final Galactifun plugin;
    private final Set<UUID> queued = new HashSet<>();

    public RelicRegistration(Galactifun plugin) {
        this.plugin = plugin;
    }

    /** Initialize these keys while the plugin classloader is available. */
    static void initializeGeneration() {
        // Class initialization alone is intentional.
    }

    static void mark(LimitedRegion region, Location block, String id) {
        Location anchor = block.clone();
        anchor.setWorld(region.getWorld());
        anchor.setX(anchor.getBlockX() + 0.5);
        anchor.setY(anchor.getBlockY() + 0.5);
        anchor.setZ(anchor.getBlockZ() + 0.5);
        String record = id + "|" + anchor.getWorld().getUID() + "|" + anchor.getBlockX()
                + "|" + anchor.getBlockY() + "|" + anchor.getBlockZ();
        // The pre-add consumer records intent before the entity joins the generated chunk.
        region.spawn(anchor, Marker.class, marker -> {
            marker.setPersistent(true);
            marker.getPersistentDataContainer().set(RECORD, PersistentDataType.STRING, record);
        });
    }

    public void start() {
        Bukkit.getPluginManager().registerEvents(this, plugin);
        // Worlds can load entity chunks during plugin enable before this listener is installed.
        Bukkit.getScheduler().runTask(plugin, () -> {
            for (World world : Bukkit.getWorlds()) {
                if (!world.getName().startsWith("world_galactifun_")) continue;
                for (Chunk chunk : world.getLoadedChunks()) {
                    inspect(chunk);
                }
            }
        });
    }

    @EventHandler
    public void onEntitiesLoaded(EntitiesLoadEvent event) {
        if (!Bukkit.isPrimaryThread() || !plugin.isEnabled()) return;
        for (Entity entity : event.getEntities()) {
            if (entity instanceof Marker marker) enqueue(marker, 0);
        }
    }

    @EventHandler
    public void onChunkLoaded(ChunkLoadEvent event) {
        if (!Bukkit.isPrimaryThread() || !plugin.isEnabled()) return;
        Chunk chunk = event.getChunk();
        if (!chunk.getWorld().getName().startsWith("world_galactifun_")) return;
        // Do not force entity loading; EntitiesLoadEvent handles those still loading.
        Bukkit.getScheduler().runTask(plugin, () -> inspect(chunk));
    }

    private void inspect(Chunk chunk) {
        if (!chunk.isLoaded() || !chunk.isEntitiesLoaded()) return;
        for (Entity entity : chunk.getEntities()) {
            if (entity instanceof Marker marker) enqueue(marker, 0);
        }
    }

    private void enqueue(Marker marker, int retries) {
        if (!plugin.isEnabled() || !marker.getPersistentDataContainer().has(RECORD)
                || !queued.add(marker.getUniqueId())) return;
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            queued.remove(marker.getUniqueId());
            if (plugin.isEnabled() && marker.isValid()) {
                try {
                    reconcile(marker, retries);
                } catch (RuntimeException failure) {
                    // Retain the marker, especially if a database write may have occurred.
                    plugin.getLogger().log(Level.SEVERE, "Generated relic registration requires inspection: "
                            + marker.getUniqueId(), failure);
                }
            }
        }, 1L);
    }

    private void reconcile(Marker marker, int retries) {
        if (!Bukkit.isPrimaryThread()) throw new IllegalStateException("Expected main thread for relic registration");
        var pdc = marker.getPersistentDataContainer();
        String record = pdc.get(RECORD, PersistentDataType.STRING);
        if (record == null) return;
        Location location = marker.getLocation();
        String[] parts = record.split("\\|", -1);
        if (parts.length != 5) return;
        Material expected = switch (parts[0]) {
            case "FALLEN_SATELLITE_RELIC" -> Material.CHISELED_QUARTZ_BLOCK;
            case "BROKEN_SOLAR_PANEL_RELIC" -> Material.DAYLIGHT_DETECTOR;
            default -> null;
        };
        if (expected == null || !location.getWorld().getName().startsWith("world_galactifun_")
                || !parts[1].equals(location.getWorld().getUID().toString())
                || !parts[2].equals(Integer.toString(location.getBlockX()))
                || !parts[3].equals(Integer.toString(location.getBlockY()))
                || !parts[4].equals(Integer.toString(location.getBlockZ()))) return;
        World world = location.getWorld();
        if (!world.isChunkLoaded(location.getBlockX() >> 4, location.getBlockZ() >> 4)) return;
        var block = location.getBlock();
        if (block.getType() != expected) {
            plugin.getLogger().warning("Retained generated relic marker with changed block: " + marker.getUniqueId());
            return;
        }
        var chunkData = Slimefun.getDatabaseManager().getBlockDataController().getChunkData(block.getChunk());
        if (chunkData == null || !chunkData.isDataLoaded()) {
            if (retries < 40) enqueue(marker, retries + 1);
            else plugin.getLogger().warning("Retained generated relic marker awaiting storage: " + marker.getUniqueId());
            return;
        }
        String existing = SFStorage.getData(block.getLocation(), "id");
        if (existing != null) {
            if (parts[0].equals(existing)) marker.remove();
            else plugin.getLogger().warning("Retained generated relic marker conflicting with stored ID: " + marker.getUniqueId());
            return;
        }
        // An observed interrupted registration is not replayed automatically.
        if (pdc.has(ATTEMPTED)) {
            plugin.getLogger().warning("Retained uncertain generated relic registration: " + marker.getUniqueId());
            return;
        }
        pdc.set(ATTEMPTED, PersistentDataType.BYTE, (byte) 1);
        SFStorage.create(block, parts[0]);
        if (!SFStorage.isItem(block, parts[0])) {
            throw new IllegalStateException("Slimefun did not expose the registered relic identity");
        }
        marker.remove();
    }
}
