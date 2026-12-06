package io.github.addoncommunity.galactifun.api.worlds.populators.relics;

import java.util.Random;

import javax.annotation.Nonnull;


import org.bukkit.Location;
import org.bukkit.generator.BlockPopulator;
import org.bukkit.generator.LimitedRegion;
import org.bukkit.generator.WorldInfo;
import org.bukkit.util.Vector;

import io.github.addoncommunity.galactifun.base.BaseItems;
import io.github.addoncommunity.galactifun.util.Util;
import io.github.thebusybiscuit.slimefun4.api.items.SlimefunItemStack;

public class FallenSatellitePopulator extends BlockPopulator {

    private final double chance;

    public FallenSatellitePopulator(double chance) {
        this.chance = chance;
        RelicRegistration.initializeGeneration();
    }

    @Override
    public void populate(@Nonnull WorldInfo worldInfo, @Nonnull Random random, int cx, int cz, @Nonnull LimitedRegion region) {
        if (random.nextDouble() * 100 < chance) {
            Vector v = random.nextBoolean() ? new Vector(1, 0, 0) : new Vector(0, 0, 1);
            int x = (cx << 4) + random.nextInt(16);
            int z = (cz << 4) + random.nextInt(16);
            Location l = Util.getHighestBlockAt(region, x, z).add(0, 1, 0);
            setSlimefunBlock(region, l, BaseItems.FALLEN_SATELLITE_RELIC);
            if (random.nextBoolean()) {
                setSlimefunBlock(region, l.add(v), BaseItems.BROKEN_SOLAR_PANEL_RELIC);
                v.multiply(-1);
                l.add(v);
            }
            if (random.nextBoolean()) {
                setSlimefunBlock(region, l.add(v), BaseItems.BROKEN_SOLAR_PANEL_RELIC);
            }
        }
    }

    protected void setSlimefunBlock(LimitedRegion region, Location l, SlimefunItemStack item) {
        // Record the intended native block in the generated region before mutating terrain.
        // No plugin scheduler or Slimefun database access from a chunk worker, including shutdown.
        RelicRegistration.mark(region, l, item.getItemId());
        region.setType(l, item.getType());
    }

}
