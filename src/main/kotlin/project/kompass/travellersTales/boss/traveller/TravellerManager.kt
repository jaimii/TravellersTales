package project.kompass.travellersTales.boss.traveller

import org.bukkit.*
import org.bukkit.advancement.Advancement
import org.bukkit.entity.Entity
import org.bukkit.entity.EntityType
import org.bukkit.entity.Mannequin
import org.bukkit.entity.Player
import org.bukkit.event.entity.CreatureSpawnEvent
import org.bukkit.inventory.ItemStack
import org.bukkit.persistence.PersistentDataType
import org.bukkit.scheduler.BukkitTask
import project.kompass.travellersTales.TravellersTales
import project.kompass.travellersTales.registry.MobKeys
import project.kompass.travellersTales.util.BiomeValidator
import project.kompass.travellersTales.util.mm
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.sin
import kotlin.random.Random

class TravellerManager(private val plugin: TravellersTales) {

    var config: TravellerConfig = TravellerConfig.load(plugin.config)
        private set

    val skinUtil: TravellerSkinUtil = TravellerSkinUtil(plugin)
    val activeFights = HashMap<UUID, ActiveTravellerFight>()
    private val lastActivityMillis = ConcurrentHashMap<UUID, Long>()
    private val deferredToDay = HashMap<UUID, Long>()
    private val lastHuntedTimestampByPlayer = HashMap<UUID, Long>()
    private val dragonKilledCache = HashSet<UUID>()
    private var lastSpawnedNightDay: Long = -1L
    private var nightTask: BukkitTask? = null

    private val dragonAdvancementKey = NamespacedKey.minecraft("end/kill_dragon")
    private var cachedDragonAdvancement: Advancement? = null
    private var cachedOverworld: World? = null

    fun init() {
        skinUtil.init()
        cachedDragonAdvancement = Bukkit.getAdvancement(dragonAdvancementKey)

        nightTask = Bukkit.getScheduler().runTaskTimer(plugin, Runnable {
            if (!config.enabled) return@Runnable
            checkNightQueueAndSpawn()
        }, 200L, 200L)
    }

    fun reloadConfig() {
        config = TravellerConfig.load(plugin.config)
        activeFights.values.forEach { fight ->
            fight.config = config
            plugin.bossBarManager.createBossBar(fight.entity, config.bossBar)
        }
    }

    fun recordPlayerActivity(player: Player) {
        lastActivityMillis[player.uniqueId] = System.currentTimeMillis()
    }

    fun removePlayerActivity(playerId: UUID) {
        lastActivityMillis.remove(playerId)
    }

    fun resetTimerOnSleep(player: Player) {
        player.setStatistic(Statistic.TIME_SINCE_REST, 0)
        player.persistentDataContainer.remove(MobKeys.TRAVELLER_ESCAPED)
        deferredToDay.remove(player.uniqueId)
    }

    fun isPlayerAfk(player: Player, nowMillis: Long = System.currentTimeMillis()): Boolean {
        val lastActive = lastActivityMillis[player.uniqueId] ?: nowMillis
        return (nowMillis - lastActive) >= config.afkTimeoutMillis
    }

    fun hasKilledEnderDragon(player: Player): Boolean {
        if (!config.requireDragonKilled) return true
        val pid = player.uniqueId
        if (pid in dragonKilledCache) return true

        val adv = cachedDragonAdvancement ?: Bukkit.getAdvancement(dragonAdvancementKey).also { cachedDragonAdvancement = it }
        val killed = (adv != null && player.getAdvancementProgress(adv).isDone) ||
                player.getStatistic(Statistic.KILL_ENTITY, EntityType.ENDER_DRAGON) > 0
        if (killed) {
            dragonKilledCache.add(pid)
        }
        return killed
    }

    private fun getReferenceOverworld(): World {
        val cached = cachedOverworld
        if (cached != null && Bukkit.getWorld(cached.uid) != null) {
            return cached
        }
        val resolved = Bukkit.getWorlds().firstOrNull { it.environment == World.Environment.NORMAL }
            ?: Bukkit.getWorlds().first()
        cachedOverworld = resolved
        return resolved
    }

    fun getCurrentDayNumber(): Long = getReferenceOverworld().fullTime / 24000L

    fun isNighttime(): Boolean {
        val time = getReferenceOverworld().time % 24000L
        return time in 13000L..23000L
    }

    fun isDaytime(): Boolean = !isNighttime()

    fun isDeferredByRecentBoss(player: Player, currentDay: Long = getCurrentDayNumber()): Boolean {
        val deferUntilDay = player.persistentDataContainer.get(
            MobKeys.NIGHT_BOSS_DEFER_UNTIL_DAY,
            PersistentDataType.LONG
        ) ?: return false

        if (currentDay >= deferUntilDay) {
            player.persistentDataContainer.remove(MobKeys.NIGHT_BOSS_DEFER_UNTIL_DAY)
            return false
        }
        return true
    }

    fun deferNaturalBossesForThreeDays(player: Player) {
        val targetDay = getCurrentDayNumber() + 3L
        player.persistentDataContainer.set(
            MobKeys.NIGHT_BOSS_DEFER_UNTIL_DAY,
            PersistentDataType.LONG,
            targetDay
        )
        deferredToDay[player.uniqueId] = targetDay
    }

    private fun isOnFiveDayCooldown(player: Player, nowMillis: Long = System.currentTimeMillis()): Boolean {
        val until = player.persistentDataContainer.get(MobKeys.TRAVELLER_COOLDOWN_UNTIL, PersistentDataType.LONG)
            ?: return false
        if (nowMillis >= until) {
            player.persistentDataContainer.remove(MobKeys.TRAVELLER_COOLDOWN_UNTIL)
            return false
        }
        return true
    }

    fun applyFiveDayCooldown(player: Player) {
        val expiresAt = System.currentTimeMillis() + config.cooldownMillis
        player.persistentDataContainer.set(MobKeys.TRAVELLER_COOLDOWN_UNTIL, PersistentDataType.LONG, expiresAt)
        player.persistentDataContainer.remove(MobKeys.TRAVELLER_ESCAPED)
        player.setStatistic(Statistic.TIME_SINCE_REST, 0)
        deferredToDay.remove(player.uniqueId)
        deferNaturalBossesForThreeDays(player)
    }

    private fun hasEscapedPendingRespawn(player: Player): Boolean {
        return player.persistentDataContainer.has(MobKeys.TRAVELLER_ESCAPED, PersistentDataType.BYTE)
    }

    fun isPlayerEngagedOrDue(player: Player): Boolean {
        if (activeFights.values.any { it.huntedPlayerId == player.uniqueId }) return true
        if (!hasKilledEnderDragon(player) || isOnFiveDayCooldown(player) || isDeferredByRecentBoss(player)) return false
        return player.getStatistic(Statistic.TIME_SINCE_REST) >= config.sleeplessTicksRequired ||
                hasEscapedPendingRespawn(player)
    }

    private fun checkNightQueueAndSpawn() {
        if (lastActivityMillis.size > 64) {
            lastActivityMillis.keys.removeIf { Bukkit.getPlayer(it) == null }
        }

        if (activeFights.values.any { it.entity.health > 0.0 }) return
        val overworld = getReferenceOverworld()
        val timeOfDay = overworld.time % 24000L
        if (timeOfDay !in 13000L..23000L) return

        val currentDay = overworld.fullTime / 24000L
        if (lastSpawnedNightDay == currentDay) return

        val onlinePlayers = Bukkit.getOnlinePlayers()
        if (onlinePlayers.isEmpty()) return

        val nowMillis = System.currentTimeMillis()
        val sleeplessReq = config.sleeplessTicksRequired
        val viablePlayers = mutableListOf<Player>()

        for (player in onlinePlayers) {
            if (player.isDead || (player.gameMode != GameMode.SURVIVAL && player.gameMode != GameMode.ADVENTURE)) continue
            val pid = player.uniqueId

            val targetDay = deferredToDay[pid]
            if (targetDay != null && currentDay < targetDay) continue
            if (plugin.giantManager.isPlayerEngagedOrSpawnedTonight(player)) continue
            if (!hasKilledEnderDragon(player)) continue
            if (isOnFiveDayCooldown(player, nowMillis)) continue
            if (isDeferredByRecentBoss(player, currentDay)) continue

            val sleeplessEligible = player.getStatistic(Statistic.TIME_SINCE_REST) >= sleeplessReq
            if (!sleeplessEligible && !hasEscapedPendingRespawn(player)) {
                deferredToDay.remove(pid)
                continue
            }

            if (!isInValidSpawnEnvironment(player)) continue

            if (isPlayerAfk(player, nowMillis)) {
                deferredToDay[pid] = currentDay + 1L
                continue
            }

            viablePlayers.add(player)
        }

        if (viablePlayers.isEmpty()) return

        viablePlayers.sortWith(
            compareBy<Player> { lastHuntedTimestampByPlayer[it.uniqueId] ?: 0L }
                .thenByDescending { it.getStatistic(Statistic.TIME_SINCE_REST) }
        )

        var chosenPlayer: Player? = null
        var chosenSpawnLoc: Location? = null
        for (candidate in viablePlayers) {
            val loc = findSafeSpawnNear(candidate.location)
            if (loc != null) {
                chosenPlayer = candidate
                chosenSpawnLoc = loc
                break
            }
        }

        if (chosenPlayer == null || chosenSpawnLoc == null) return

        for (other in viablePlayers) {
            if (other.uniqueId != chosenPlayer.uniqueId) {
                deferredToDay[other.uniqueId] = currentDay + 1L
            }
        }

        lastSpawnedNightDay = currentDay
        lastHuntedTimestampByPlayer[chosenPlayer.uniqueId] = nowMillis
        deferredToDay.remove(chosenPlayer.uniqueId)
        deferNaturalBossesForThreeDays(chosenPlayer)

        spawnTraveller(chosenSpawnLoc, chosenPlayer.uniqueId)
    }

    private fun isInValidSpawnEnvironment(player: Player): Boolean {
        val loc = player.location
        val world = loc.world ?: return false
        val bx = loc.blockX
        val by = loc.blockY
        val bz = loc.blockZ

        if (world.environment == World.Environment.NORMAL) {
            if (abs(loc.x) <= 250.0 && abs(loc.z) <= 250.0) return false
            if (world.getBlockAt(bx, by.coerceIn(world.minHeight, world.maxHeight - 1), bz).lightFromSky < config.minSurfaceSkyLight) {
                return false
            }
            val highestY = world.getHighestBlockYAt(bx, bz)
            if (by < highestY - 4) return false
        }

        return BiomeValidator.isValidTravellerBiome(world, bx, by, bz)
    }

    private fun findSafeSpawnNear(playerLoc: Location): Location? {
        val world = playerLoc.world ?: return null
        val minY = world.minHeight + 1
        val maxY = world.maxHeight - 2
        val isOverworld = world.environment == World.Environment.NORMAL

        repeat(16) {
            val angle = Random.nextDouble(0.0, 2.0 * PI)
            val dist = Random.nextDouble(32.0, 48.0)
            val x = floor(playerLoc.x + cos(angle) * dist).toInt()
            val z = floor(playerLoc.z + sin(angle) * dist).toInt()

            if (isOverworld && abs(x) <= 250 && abs(z) <= 250) return@repeat
            if (!world.isChunkLoaded(x shr 4, z shr 4)) return@repeat

            if (isOverworld) {
                val highestY = world.getHighestBlockYAt(x, z)
                val y = (highestY + 1).coerceIn(minY, maxY)
                if (y < highestY) return@repeat

                val feet = world.getBlockAt(x, y, z)
                if (feet.lightFromBlocks > 7 || !feet.isPassable) return@repeat

                val head = world.getBlockAt(x, y + 1, z)
                val ground = world.getBlockAt(x, y - 1, z)
                if (!head.isPassable || !ground.type.isSolid || ground.isLiquid) return@repeat

                if (!BiomeValidator.isValidTravellerBiome(world, x, y, z)) return@repeat
                return Location(world, x + 0.5, y.toDouble(), z + 0.5)
            } else {
                val baseY = playerLoc.blockY
                for (dy in 4 downTo -5) {
                    val y = (baseY + dy).coerceIn(minY, maxY)
                    val ground = world.getBlockAt(x, y - 1, z)
                    val feet = world.getBlockAt(x, y, z)
                    val head = world.getBlockAt(x, y + 1, z)
                    if (ground.type.isSolid && !ground.isLiquid && ground.type != Material.BEDROCK &&
                        feet.isPassable && head.isPassable
                    ) {
                        return Location(world, x + 0.5, y.toDouble(), z + 0.5)
                    }
                }
            }
        }
        return null
    }

    fun spawnTraveller(location: Location, huntedPlayerId: UUID? = null): ActiveTravellerFight {
        val world = requireNotNull(location.world) { "World cannot be null" }
        val targetPlayer: Player? = huntedPlayerId?.let { Bukkit.getPlayer(it) } ?: run {
            var nearest: Player? = null
            var bestSq = Double.MAX_VALUE
            for (p in world.players) {
                val dSq = p.location.distanceSquared(location)
                if (dSq < bestSq) {
                    bestSq = dSq
                    nearest = p
                }
            }
            nearest
        }

        val profileUuid = UUID.randomUUID()
        val immediate = skinUtil.createImmediateProfile(targetPlayer, profileUuid)

        val mannequin = world.spawn(location, Mannequin::class.java, CreatureSpawnEvent.SpawnReason.CUSTOM) { m ->
            m.profile = immediate.profile
        }

        val fight = ActiveTravellerFight(plugin, mannequin, config, huntedPlayerId, profileUuid)
        activeFights[mannequin.uniqueId] = fight
        fight.start()

        if (targetPlayer != null) {
            skinUtil.resolveAndApplyAsync(mannequin, profileUuid, targetPlayer, immediate.appliedSkin)
        }

        Bukkit.broadcast(config.spawnAnnouncement.mm())
        return fight
    }

    fun handlePlayerEscaped(fight: ActiveTravellerFight) {
        activeFights.remove(fight.travellerId)
        fight.playRiftVanishAndCleanup()

        val targetId = fight.huntedPlayerId ?: return
        val nextNightDay = getCurrentDayNumber() + 1L
        deferredToDay[targetId] = nextNightDay

        Bukkit.getPlayer(targetId)?.let { player ->
            player.persistentDataContainer.set(MobKeys.TRAVELLER_ESCAPED, PersistentDataType.BYTE, 1)
            player.persistentDataContainer.set(MobKeys.NIGHT_BOSS_DEFER_UNTIL_DAY, PersistentDataType.LONG, nextNightDay)
        }
    }

    fun handleTravellerKilledByPlayer(fight: ActiveTravellerFight, killer: Player?) {
        activeFights.remove(fight.travellerId)
        fight.onDeath()

        killer?.let { applyFiveDayCooldown(it) }
        fight.huntedPlayerId?.let { id ->
            Bukkit.getPlayer(id)?.let { applyFiveDayCooldown(it) }
        }
    }

    fun handlePlayerKilledByTraveller(fight: ActiveTravellerFight, deadPlayer: Player) {
        applyFiveDayCooldown(deadPlayer)
        activeFights.remove(fight.travellerId)
        fight.playRiftVanishAndCleanup()
    }

    fun getFight(entity: Entity): ActiveTravellerFight? {
        val fight = activeFights[entity.uniqueId]
        if (fight != null && entity is Mannequin && entity.isValid && fight.entity !== entity) {
            fight.rebindEntity(entity)
        }
        return fight
    }

    fun getFightHuntingPlayer(playerId: UUID): ActiveTravellerFight? =
        activeFights.values.firstOrNull { it.huntedPlayerId == playerId }

    fun generateDrops(): List<ItemStack> {
        val drops = mutableListOf<ItemStack>()
        drops.add(ItemStack(Material.GOLD_INGOT, 32))

        val roll = Random.nextDouble()
        val bonusDrop = when {
            roll < 0.20 -> ItemStack(Material.NETHERITE_UPGRADE_SMITHING_TEMPLATE, 1)
            roll < 0.55 -> ItemStack(Material.ANCIENT_DEBRIS, 4)
            else -> ItemStack(Material.NETHERITE_SCRAP, 2)
        }
        drops.add(bonusDrop)

        return drops
    }

    fun runFixRoutine() {
        activeFights.values.toList().forEach { it.forceCleanup(killEntity = true) }
        activeFights.clear()
    }

    fun shutdown() {
        nightTask?.cancel()
        nightTask = null
        runFixRoutine()
        skinUtil.close()
    }
}