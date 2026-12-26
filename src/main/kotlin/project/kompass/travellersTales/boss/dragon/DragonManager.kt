package project.kompass.travellersTales.boss.dragon

import org.bukkit.*
import org.bukkit.boss.DragonBattle
import org.bukkit.entity.EnderCrystal
import org.bukkit.entity.EnderDragon
import org.bukkit.entity.Entity
import org.bukkit.entity.Firework
import org.bukkit.event.entity.CreatureSpawnEvent
import org.bukkit.inventory.meta.FireworkMeta
import org.bukkit.persistence.PersistentDataType
import org.bukkit.scheduler.BukkitTask
import project.kompass.travellersTales.TravellersTales
import project.kompass.travellersTales.registry.MobKeys
import java.util.UUID
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

class DragonManager(private val plugin: TravellersTales) {

    var config: DragonConfig = DragonConfig.load(plugin.config)
        private set

    var activeFight: ActiveDragonFight? = null
        private set

    private val respawnCinematicTasks = HashMap<UUID, BukkitTask>()

    private val respawnStarEffect1 = FireworkEffect.builder()
        .with(FireworkEffect.Type.STAR)
        .withColor(Color.fromRGB(238, 0, 255), Color.fromRGB(241, 150, 255))
        .build()

    private val respawnStarEffect2 = FireworkEffect.builder()
        .with(FireworkEffect.Type.STAR)
        .withColor(Color.fromRGB(255, 51, 38), Color.fromRGB(255, 34, 52))
        .build()

    init {
        Bukkit.getScheduler().runTask(plugin, Runnable {
            for (world in Bukkit.getWorlds()) {
                if (world.environment == World.Environment.THE_END) {
                    world.getEntitiesByClass(EnderDragon::class.java)
                        .firstOrNull { isRealDragon(it) }
                        ?.let { rebindOrRestoreDragon(it) }
                }
            }
        })
    }

    fun reloadConfig() {
        config = DragonConfig.load(plugin.config)
        activeFight?.let { fight ->
            fight.config = config
            fight.syncNativeBossBar()
        }
    }

    fun isRealDragon(entity: Entity): Boolean {
        return entity is EnderDragon &&
                entity.world.environment == World.Environment.THE_END &&
                !entity.persistentDataContainer.has(MobKeys.WITHER_TEMP_ENTITY, PersistentDataType.BYTE)
    }

    fun handleDragonSpawn(dragon: EnderDragon) {
        if (!config.enabled || !isRealDragon(dragon)) return
        playRespawnClimaxFX(dragon.world)
        stopRespawnCinematic(dragon.world)

        val existing = activeFight
        if (existing != null && !existing.hasDied) {
            if (existing.dragonId == dragon.uniqueId) {
                existing.rebindDragon(dragon)
                return
            }
            existing.forceCleanup()
            activeFight = null
        }

        val hasSavedHealth = dragon.persistentDataContainer.has(MobKeys.BOSS_CUSTOM_HEALTH, PersistentDataType.DOUBLE)
        val fight = ActiveDragonFight(plugin, dragon, config)
        activeFight = fight
        fight.start(preserveCurrentHealth = hasSavedHealth)
    }

    fun rebindOrRestoreDragon(dragon: EnderDragon): ActiveDragonFight? {
        if (!config.enabled || !isRealDragon(dragon) || dragon.isDead) return null

        val existing = activeFight
        if (existing != null && !existing.hasDied) {
            existing.rebindDragon(dragon)
            return existing
        }

        val restoredFight = ActiveDragonFight(plugin, dragon, config)
        activeFight = restoredFight
        restoredFight.start(preserveCurrentHealth = true)
        return restoredFight
    }

    /**
     * Synchronized 30-second (600-tick) Dragon Respawn Cinematic matching true_ending:respawning/a_main.
     */
    fun startRespawnCinematic(world: World) {
        if (!config.respawnCinematic || world.environment != World.Environment.THE_END) return
        if (respawnCinematicTasks.containsKey(world.uid)) return

        val battle = world.enderDragonBattle ?: return
        if (battle.respawnPhase == DragonBattle.RespawnPhase.NONE) return

        val dust = Particle.DustTransition(
            Color.fromRGB(168, 85, 247),
            Color.fromRGB(255, 255, 255),
            1.8f
        )
        val glassData = Material.GLASS.createBlockData()
        val scratchLoc = Location(world, 0.0, 0.0, 0.0)

        var tick = 0
        val task = Bukkit.getScheduler().runTaskTimer(plugin, Runnable {
            tick += 2 // 2 ticks per run -> matches exact 600-tick (30s) vanilla respawn window
            val currentBattle = world.enderDragonBattle
            if (currentBattle == null || currentBattle.respawnPhase == DragonBattle.RespawnPhase.NONE || tick > 620) {
                stopRespawnCinematic(world)
                return@Runnable
            }
            if (!world.isChunkLoaded(0, 0)) return@Runnable

            val portalY = (world.getHighestBlockYAt(0, 0).coerceIn(58, 75) + 1).toDouble()
            val portalSkyCenter = Location(world, 0.5, portalY + 62.0, 0.5)
            val portalCenter = Location(world, 0.5, portalY, 0.5)

            if (tick == 16) {
                world.playSound(portalCenter, Sound.BLOCK_BEACON_ACTIVATE, SoundCategory.BLOCKS, 4f, 1.0f)
                world.playSound(portalCenter, Sound.BLOCK_BEACON_ACTIVATE, SoundCategory.BLOCKS, 4f, 0.65f)
                for (crystal in portalCenter.getNearbyEntitiesByType(EnderCrystal::class.java, 16.0)) {
                    val cLoc = crystal.location
                    for (i in 0 until 36) {
                        val rad = Math.toRadians(i * 10.0)
                        scratchLoc.set(cLoc.x + cos(rad) * 0.5, cLoc.y + 1.2, cLoc.z + sin(rad) * 0.5)
                        world.spawnParticle(Particle.DRAGON_BREATH, scratchLoc, 0, cos(rad), 0.0, sin(rad), 0.12, 1.0f)
                    }
                }
            }

            // Crystal-by-crystal chime (ticks 100..500, every 40 ticks)
            if (tick in 100..500 && tick % 40 == 0) {
                world.playSound(portalCenter, Sound.BLOCK_BEACON_POWER_SELECT, SoundCategory.BLOCKS, 4f, 1.2f)
                world.playSound(portalCenter, Sound.BLOCK_AMETHYST_BLOCK_PLACE, SoundCategory.BLOCKS, 4f, 0.5f)
                if (tick == 500) {
                    world.playSound(portalCenter, Sound.BLOCK_BEACON_POWER_SELECT, SoundCategory.BLOCKS, 4f, 0.5f)
                }
            }

            if (tick == 526) {
                world.playSound(portalCenter, Sound.BLOCK_BELL_RESONATE, SoundCategory.BLOCKS, 4f, 0.5f)
                world.playSound(portalCenter, Sound.BLOCK_BELL_RESONATE, SoundCategory.BLOCKS, 4f, 0.5f)
            }

            if (tick % 10 == 0 && tick in 60..580) {
                for (crystal in portalCenter.getNearbyEntitiesByType(EnderCrystal::class.java, 16.0)) {
                    val cLoc = crystal.location
                    for (i in 0 until 18) {
                        val rad = Math.toRadians(i * 20.0)
                        scratchLoc.set(cLoc.x + cos(rad) * 5.0, cLoc.y + 0.2, cLoc.z + sin(rad) * 5.0)
                        world.spawnParticle(Particle.DRAGON_BREATH, scratchLoc, 0, -cos(rad), 0.0, -sin(rad), 0.1, 1.0f)
                    }
                }
            }

            for (i in 0 until 8) {
                val angle = (tick * 0.1) + (i * PI / 4.0)
                scratchLoc.set(0.5 + cos(angle) * 3.5, portalY + 0.5, 0.5 + sin(angle) * 3.5)
                world.spawnParticle(Particle.PORTAL, scratchLoc, 2, 0.1, 0.2, 0.1, 0.05)
                world.spawnParticle(Particle.DUST_COLOR_TRANSITION, scratchLoc, 1, 0.05, 0.05, 0.05, 0.0, dust)
            }

            if (tick >= 545) {
                world.spawnParticle(Particle.DRAGON_BREATH, portalSkyCenter, 4, 0.5, 0.5, 0.5, 0.3, 1.0f)
            }

            if (currentBattle.respawnPhase == DragonBattle.RespawnPhase.SUMMONING_DRAGON || tick >= 590) {
                world.spawnParticle(Particle.END_ROD, portalSkyCenter, 6, 1.2, 1.2, 1.2, 0.2)
                if (tick in 596..600) {
                    for (crystal in portalCenter.getNearbyEntitiesByType(EnderCrystal::class.java, 16.0)) {
                        val cLoc = crystal.location
                        world.spawnParticle(Particle.FLASH, cLoc, 4, 0.0, 0.0, 0.0, 0.2, Color.WHITE)
                        world.spawnParticle(Particle.END_ROD, cLoc.clone().add(0.0, 50.0, 0.0), 30, 0.0, 50.0, 0.0, 0.4)
                        world.spawnParticle(Particle.BLOCK, cLoc.clone().add(0.0, 1.0, 0.0), 25, 0.3, 0.5, 0.3, 0.4, glassData)
                    }
                }
            }
        }, 1L, 2L)

        respawnCinematicTasks[world.uid] = task
    }

    private fun playRespawnClimaxFX(world: World) {
        if (!config.respawnCinematic || !respawnCinematicTasks.containsKey(world.uid)) return
        val portalY = (world.getHighestBlockYAt(0, 0).coerceIn(58, 75) + 1).toDouble()
        val portalCenter = Location(world, 0.5, portalY, 0.5)

        world.playSound(portalCenter, Sound.ENTITY_SKELETON_HORSE_DEATH, SoundCategory.HOSTILE, 8f, 0.5f)
        world.playSound(portalCenter, Sound.AMBIENT_BASALT_DELTAS_MOOD, SoundCategory.HOSTILE, 8f, 0.7f)
        world.playSound(portalCenter, Sound.AMBIENT_BASALT_DELTAS_MOOD, SoundCategory.HOSTILE, 8f, 0.8f)
        world.playSound(portalCenter, Sound.AMBIENT_CRIMSON_FOREST_MOOD, SoundCategory.HOSTILE, 8f, 1.5f)
        world.playSound(portalCenter, Sound.AMBIENT_WARPED_FOREST_ADDITIONS, SoundCategory.HOSTILE, 8f, 0.5f)

        for (crystal in portalCenter.getNearbyEntitiesByType(EnderCrystal::class.java, 16.0)) {
            val cLoc = crystal.location
            world.playSound(cLoc, Sound.BLOCK_GLASS_BREAK, SoundCategory.BLOCKS, 3f, 0.6f)
            world.playSound(cLoc, Sound.BLOCK_AMETHYST_CLUSTER_BREAK, SoundCategory.BLOCKS, 4f, 0.6f)
            world.playSound(cLoc, Sound.BLOCK_AMETHYST_CLUSTER_BREAK, SoundCategory.BLOCKS, 4f, 0.8f)
            world.playSound(cLoc, Sound.BLOCK_AMETHYST_CLUSTER_BREAK, SoundCategory.BLOCKS, 4f, 1.6f)
            world.playSound(cLoc, Sound.ENTITY_GENERIC_EXPLODE, SoundCategory.BLOCKS, 6f, 0.8f)
            world.spawnParticle(Particle.DRAGON_BREATH, cLoc.clone().add(0.0, 1.0, 0.0), 40, 0.0, 0.0, 0.0, 0.4, 1.0f)

            val fw = world.spawn(cLoc.clone().add(0.0, 1.0, 0.0), Firework::class.java, CreatureSpawnEvent.SpawnReason.CUSTOM) { rocket ->
                rocket.persistentDataContainer.set(MobKeys.WITHER_TEMP_ENTITY, PersistentDataType.BYTE, 1)
                rocket.isSilent = true
                rocket.fireworkMeta = (rocket.fireworkMeta).apply {
                    power = 0
                    addEffects(respawnStarEffect1, respawnStarEffect2)
                }
            }
            fw.detonate()
        }
    }

    fun stopRespawnCinematic(world: World) {
        respawnCinematicTasks.remove(world.uid)?.cancel()
    }

    fun clearActiveFight(fight: ActiveDragonFight) {
        if (activeFight == fight) {
            activeFight = null
        }
    }

    fun runFixRoutine() {
        respawnCinematicTasks.values.forEach { it.cancel() }
        respawnCinematicTasks.clear()
        activeFight?.forceCleanup()
        activeFight = null
    }
}