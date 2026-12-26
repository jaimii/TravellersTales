package project.kompass.travellersTales.boss.warden

import org.bukkit.*
import org.bukkit.entity.Player
import org.bukkit.entity.Pose
import org.bukkit.entity.Warden
import org.bukkit.event.entity.CreatureSpawnEvent
import org.bukkit.persistence.PersistentDataType
import org.bukkit.scheduler.BukkitTask
import org.bukkit.util.Vector
import project.kompass.travellersTales.TravellersTales
import project.kompass.travellersTales.registry.MobKeys
import project.kompass.travellersTales.util.mm
import java.util.UUID
import kotlin.math.abs
import kotlin.math.floor

class WardenManager(private val plugin: TravellersTales) {

    var config: WardenConfig = WardenConfig.load(plugin.config)
        private set

    val activeFights = HashMap<UUID, ActiveWardenFight>()
    private val emergeTasks = HashSet<BukkitTask>()
    private val offlinePendingRespawns = HashSet<UUID>()
    private val onlinePendingRespawnIds = HashSet<UUID>()

    fun reloadConfig() {
        config = WardenConfig.load(plugin.config)
        activeFights.values.forEach { fight ->
            fight.config = config
            plugin.bossBarManager.createBossBar(fight.warden, config.bossBar)
        }
    }

    fun hasActiveWardenInArea(loc: Location): Boolean {
        val world = loc.world ?: return false
        val r = config.shriekerSpawnLockRadius
        for (fight in activeFights.values) {
            if (fight.world != world) continue
            val w = fight.warden
            if (!w.isValid || w.health <= 0.0) continue
            val wLoc = w.location
            if (abs(wLoc.x - loc.x) <= r && abs(wLoc.z - loc.z) <= r) {
                return true
            }
        }
        return false
    }

    fun summonWardenWithIntro(location: Location, summoner: Player? = null): ActiveWardenFight? {
        val world = location.world ?: return null
        val warden = world.spawn(location, Warden::class.java, CreatureSpawnEvent.SpawnReason.CUSTOM) { w ->
            w.pose = Pose.EMERGING
        }

        world.playSound(location, Sound.ENTITY_WARDEN_EMERGE, SoundCategory.HOSTILE, 4.0f, 1.0f)
        world.playSound(location, Sound.BLOCK_SCULK_SHRIEKER_SHRIEK, SoundCategory.HOSTILE, 3.0f, 0.8f)

        val sculkData = Material.SCULK.createBlockData()
        val particleLoc = location.clone().add(0.0, 0.5, 0.0)
        var tick = 0
        lateinit var emergeTask: BukkitTask
        emergeTask = Bukkit.getScheduler().runTaskTimer(plugin, Runnable {
            tick += 2
            if (!warden.isValid || tick > 60) {
                emergeTask.cancel()
                emergeTasks.remove(emergeTask)
                return@Runnable
            }
            world.spawnParticle(Particle.BLOCK, location, 25, 0.6, 0.2, 0.6, sculkData)
            world.spawnParticle(Particle.SCULK_CHARGE_POP, particleLoc, 8, 0.5, 0.3, 0.5, 0.02)
        }, 0L, 2L)
        emergeTasks.add(emergeTask)

        // Command-summoned Warden immediately engages the summoner
        return registerWarden(warden, summonerId = summoner?.uniqueId, autoAggro = true)
    }

    fun markPendingWardenRespawn(playerId: UUID) {
        val player = Bukkit.getPlayer(playerId)
        if (player != null) {
            player.persistentDataContainer.set(MobKeys.WARDEN_PENDING_RESPAWN, PersistentDataType.BYTE, 1)
            onlinePendingRespawnIds.add(playerId)
        } else {
            offlinePendingRespawns.add(playerId)
        }
    }

    fun syncOfflinePendingRespawn(player: Player) {
        val id = player.uniqueId
        if (offlinePendingRespawns.remove(id)) {
            player.persistentDataContainer.set(MobKeys.WARDEN_PENDING_RESPAWN, PersistentDataType.BYTE, 1)
            onlinePendingRespawnIds.add(id)
        } else if (player.persistentDataContainer.has(MobKeys.WARDEN_PENDING_RESPAWN, PersistentDataType.BYTE)) {
            onlinePendingRespawnIds.add(id)
        }
    }

    fun handlePlayerQuit(playerId: UUID) {
        onlinePendingRespawnIds.remove(playerId)
    }

    fun hasAnyOnlinePendingRespawn(): Boolean = onlinePendingRespawnIds.isNotEmpty()

    fun hasPendingWardenRespawn(player: Player): Boolean {
        val id = player.uniqueId
        return id in onlinePendingRespawnIds ||
                id in offlinePendingRespawns ||
                player.persistentDataContainer.has(MobKeys.WARDEN_PENDING_RESPAWN, PersistentDataType.BYTE)
    }

    fun clearPendingWardenRespawn(player: Player) {
        val id = player.uniqueId
        player.persistentDataContainer.remove(MobKeys.WARDEN_PENDING_RESPAWN)
        onlinePendingRespawnIds.remove(id)
        offlinePendingRespawns.remove(id)
    }

    fun handleWardenChunkUnloaded(fight: ActiveWardenFight) {
        if (fight.isDying) return
        activeFights.remove(fight.warden.uniqueId)

        // Only mark a 1-shrieker pending respawn if the Warden had actually engaged in combat
        if (fight.hasEngagedTarget) {
            fight.summonerId?.let { summonerUuid ->
                markPendingWardenRespawn(summonerUuid)
                Bukkit.getPlayer(summonerUuid)?.sendActionBar(
                    "<bold><#00A8FF>[The Warden]</#00A8FF></bold> <gray>The Warden retreated into the deep dark... It awaits your next shriek.</gray>".mm()
                )
            }
        }

        fight.forceCleanup(killWarden = true)
    }

    fun spawnPendingWardenFromShrieker(shriekerLoc: Location, player: Player): ActiveWardenFight? {
        if (!config.enabled) return null
        if (hasActiveWardenInArea(shriekerLoc)) return null
        if (getRemainingGraceSeconds(player) > 0L) return null

        val spawnLoc = findSafeSpotNearShrieker(shriekerLoc, player.location)
        val world = spawnLoc.world ?: return null

        clearPendingWardenRespawn(player)

        val warden = world.spawn(spawnLoc, Warden::class.java, CreatureSpawnEvent.SpawnReason.CUSTOM) { w ->
            w.pose = Pose.EMERGING
        }

        world.playSound(spawnLoc, Sound.ENTITY_WARDEN_EMERGE, SoundCategory.HOSTILE, 4.0f, 1.0f)
        player.sendActionBar(
            "<bold><#00A8FF>[The Warden]</#00A8FF></bold> <aqua>The Warden has emerged anew!</aqua>".mm()
        )

        // Shrieker-spawned Warden starts in vanilla search/sniff mode rather than auto-targeting
        return registerWarden(warden, summonerId = player.uniqueId, autoAggro = false)
    }

    private fun findSafeSpotNearShrieker(shriekerLoc: Location, playerLoc: Location): Location {
        val world = shriekerLoc.world ?: return shriekerLoc.clone().add(0.5, 1.0, 0.5)
        val minY = world.minHeight + 1
        val maxY = world.maxHeight - 2
        val offsets = listOf(
            Vector(1.5, 0.0, 0.0), Vector(-1.5, 0.0, 0.0),
            Vector(0.0, 0.0, 1.5), Vector(0.0, 0.0, -1.5),
            Vector(1.5, 0.0, 1.5), Vector(-1.5, 0.0, -1.5),
            Vector(0.0, 1.0, 0.0)
        )
        for (offset in offsets) {
            val cx = shriekerLoc.x + 0.5 + offset.x
            val cy = shriekerLoc.blockY + offset.y.toInt()
            val cz = shriekerLoc.z + 0.5 + offset.z
            val bx = floor(cx).toInt()
            val bz = floor(cz).toInt()
            if (!world.isChunkLoaded(bx shr 4, bz shr 4)) continue

            for (dy in 2 downTo -2) {
                val y = (cy + dy).coerceIn(minY, maxY)
                val ground = world.getBlockAt(bx, y - 1, bz)
                val feet = world.getBlockAt(bx, y, bz)
                val head = world.getBlockAt(bx, y + 1, bz)
                if (ground.type.isSolid && feet.isPassable && head.isPassable) {
                    val check = Location(world, cx, y.toDouble(), cz)
                    val dir = playerLoc.toVector().subtract(check.toVector())
                    if (dir.lengthSquared() > 1e-4) check.setDirection(dir)
                    return check
                }
            }
        }
        return shriekerLoc.clone().add(0.5, 1.0, 0.5)
    }

    fun applyGracePeriod(player: Player) {
        clearPendingWardenRespawn(player)
        if (config.gracePeriodSeconds <= 0L) return
        val expiresAt = System.currentTimeMillis() + (config.gracePeriodSeconds * 1000L)
        player.persistentDataContainer.set(MobKeys.WARDEN_GRACE_UNTIL, PersistentDataType.LONG, expiresAt)
    }

    fun getRemainingGraceSeconds(player: Player): Long {
        val expiresAt = player.persistentDataContainer.get(MobKeys.WARDEN_GRACE_UNTIL, PersistentDataType.LONG)
            ?: return 0L
        val remainingMillis = expiresAt - System.currentTimeMillis()
        if (remainingMillis <= 0L) {
            player.persistentDataContainer.remove(MobKeys.WARDEN_GRACE_UNTIL)
            return 0L
        }
        return (remainingMillis + 999L) / 1000L
    }

    fun findGracePeriodPlayerInArea(loc: Location): Player? {
        val world = loc.world ?: return null
        val r = config.shriekerSpawnLockRadius
        for (player in world.players) {
            if (player.isDead) continue
            val pLoc = player.location
            if (abs(pLoc.x - loc.x) <= r && abs(pLoc.z - loc.z) <= r && getRemainingGraceSeconds(player) > 0L) {
                return player
            }
        }
        return null
    }

    fun registerWarden(
        warden: Warden,
        summonerId: UUID? = null,
        autoAggro: Boolean = false
    ): ActiveWardenFight? {
        if (!config.enabled) return null
        val existing = activeFights[warden.uniqueId]
        if (existing != null) return existing

        val wLoc = warden.location
        val resolvedSummonerId = summonerId ?: run {
            var nearestId: UUID? = null
            var bestDistSq = 1024.0
            for (p in warden.world.players) {
                if (p.isDead || (p.gameMode != GameMode.SURVIVAL && p.gameMode != GameMode.ADVENTURE)) continue
                val dSq = p.location.distanceSquared(wLoc)
                if (dSq <= bestDistSq) {
                    bestDistSq = dSq
                    nearestId = p.uniqueId
                }
            }
            nearestId
        }

        resolvedSummonerId?.let { id ->
            Bukkit.getPlayer(id)?.let { clearPendingWardenRespawn(it) }
        }

        val fight = ActiveWardenFight(plugin, warden, config, resolvedSummonerId)
        activeFights[warden.uniqueId] = fight
        fight.start(autoAggro)
        return fight
    }

    fun getFight(warden: Warden): ActiveWardenFight? = activeFights[warden.uniqueId]

    fun findNearestPhase2Fight(loc: Location, maxDistance: Double): ActiveWardenFight? {
        val world = loc.world ?: return null
        var bestDistSq = maxDistance * maxDistance
        var nearest: ActiveWardenFight? = null

        for (fight in activeFights.values) {
            if (fight.currentPhase < 2 || fight.world != world) continue
            val w = fight.warden
            if (!w.isValid || w.health <= 0.0) continue
            val dSq = w.location.distanceSquared(loc)
            if (dSq <= bestDistSq) {
                bestDistSq = dSq
                nearest = fight
            }
        }
        return nearest
    }

    fun unregisterWarden(wardenId: UUID) {
        val fight = activeFights.remove(wardenId) ?: return
        fight.summonerId?.let { id ->
            Bukkit.getPlayer(id)?.let { clearPendingWardenRespawn(it) }
            offlinePendingRespawns.remove(id)
            onlinePendingRespawnIds.remove(id)
        }
        fight.onDeath()
    }

    fun runFixRoutine() {
        emergeTasks.toList().forEach { it.cancel() }
        emergeTasks.clear()
        activeFights.values.toList().forEach { it.forceCleanup(killWarden = true) }
        activeFights.clear()
    }
}