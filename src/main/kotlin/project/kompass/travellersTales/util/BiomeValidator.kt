package project.kompass.travellersTales.util

import org.bukkit.Location
import org.bukkit.World
import org.bukkit.block.Biome
import java.util.concurrent.ConcurrentHashMap

object BiomeValidator {

    private val NON_HOSTILE_OR_AQUATIC_BIOMES = setOf(
        "mushroom_fields",
        "deep_dark"
    )

    private val HIGH_ALTITUDE_BIOME_KEYWORDS = listOf(
        "peaks",       // jagged_peaks, frozen_peaks, stony_peaks
        "slopes",      // snowy_slopes
        "windswept",   // windswept_hills, windswept_gravelly_hills, windswept_forest, windswept_savanna
        "meadow",
        "grove",       // grove, cherry_grove
        "eroded_badlands",
        "wooded_badlands"
    )

    const val MAX_GIANT_ALTITUDE_Y = 110

    private val travellerBiomeCache = ConcurrentHashMap<Biome, Boolean>()
    private val giantBiomeCache = ConcurrentHashMap<Biome, Boolean>()

    /**
     * Valid for The Traveller:
     * - In Nether or The End: valid on solid non-liquid ground.
     * - In Overworld: blocks Mushroom Fields, Deep Dark, Oceans, and Rivers.
     */
    fun isValidTravellerBiome(location: Location): Boolean {
        val world = location.world ?: return false
        return isValidTravellerBiome(world, location.blockX, location.blockY, location.blockZ)
    }

    fun isValidTravellerBiome(world: World, x: Int, y: Int, z: Int): Boolean {
        if (world.environment != World.Environment.NORMAL) return true
        val biome = world.getBiome(x, y, z)
        return travellerBiomeCache.computeIfAbsent(biome) { computeTravellerBiomeValid(it) }
    }

    /**
     * Valid for The Giant:
     * - Requires Overworld and [isValidTravellerBiome] (no Mushroom Fields, Deep Dark, Oceans, or Rivers).
     * - Blocks high-altitude mountain/hill biomes and elevations above Y = 110.
     */
    fun isValidGiantBiome(location: Location): Boolean {
        val world = location.world ?: return false
        return isValidGiantBiome(world, location.blockX, location.blockY, location.blockZ)
    }

    fun isValidGiantBiome(world: World, x: Int, y: Int, z: Int): Boolean {
        if (world.environment != World.Environment.NORMAL) return false
        if (y > MAX_GIANT_ALTITUDE_Y) return false
        val biome = world.getBiome(x, y, z)
        return giantBiomeCache.computeIfAbsent(biome) { computeGiantBiomeValid(it) }
    }

    private fun computeTravellerBiomeValid(biome: Biome): Boolean {
        val key = biome.key().value().lowercase()
        if (key in NON_HOSTILE_OR_AQUATIC_BIOMES) return false
        if (key.contains("ocean") || key.contains("river")) return false
        return true
    }

    private fun computeGiantBiomeValid(biome: Biome): Boolean {
        if (!computeTravellerBiomeValid(biome)) return false
        val key = biome.key().value().lowercase()
        return HIGH_ALTITUDE_BIOME_KEYWORDS.none { key.contains(it) }
    }
}