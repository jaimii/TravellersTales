package project.kompass.travellersTales.boss.dragon

import org.bukkit.*
import org.bukkit.boss.DragonBattle
import org.bukkit.entity.EnderDragon
import org.bukkit.entity.Entity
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

        var tick = 0
        val task = Bukkit.getScheduler().runTaskTimer(plugin, Runnable {
            tick++
            val currentBattle = world.enderDragonBattle
            if (currentBattle == null || currentBattle.respawnPhase == DragonBattle.RespawnPhase.NONE || tick > 600) {
                stopRespawnCinematic(world)
                return@Runnable
            }
            if (!world.isChunkLoaded(0, 0)) return@Runnable

            val portalY = (world.getHighestBlockYAt(0, 0).coerceIn(58, 75) + 1).toDouble()
            val portalSkyCenter = Location(world, 0.5, portalY + 28.0, 0.5)

            for (i in 0 until 8) {
                val angle = (tick * 0.2) + (i * PI / 4.0)
                val ringPt = Location(world, 0.5 + cos(angle) * 3.5, portalY + 0.5, 0.5 + sin(angle) * 3.5)
                world.spawnParticle(Particle.PORTAL, ringPt, 2, 0.1, 0.2, 0.1, 0.05)
                world.spawnParticle(Particle.DUST_COLOR_TRANSITION, ringPt, 1, 0.05, 0.05, 0.05, 0.0, dust)
            }

            if (currentBattle.respawnPhase == DragonBattle.RespawnPhase.SUMMONING_DRAGON) {
                world.spawnParticle(Particle.END_ROD, portalSkyCenter, 8, 1.5, 1.5, 1.5, 0.06)
                world.spawnParticle(Particle.FIREWORK, portalSkyCenter, 6, 1.2, 1.2, 1.2, 0.08)
                world.spawnParticle(Particle.DRAGON_BREATH, portalSkyCenter, 12, 2.0, 1.5, 2.0, 0.04, 1.0f)
                if (tick % 15 == 0) {
                    world.spawnParticle(Particle.FLASH, portalSkyCenter, 1, 0.2, 0.2, 0.2, 0.0, Color.WHITE)
                    world.playSound(portalSkyCenter, Sound.ENTITY_WARDEN_HEARTBEAT, SoundCategory.HOSTILE, 6f, 1.2f)
                }
            }
        }, 1L, 2L)

        respawnCinematicTasks[world.uid] = task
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