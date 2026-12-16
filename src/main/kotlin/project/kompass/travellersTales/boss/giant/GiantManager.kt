package project.kompass.travellersTales.boss.giant

import org.bukkit.*
import org.bukkit.advancement.Advancement
import org.bukkit.configuration.file.YamlConfiguration
import org.bukkit.entity.Entity
import org.bukkit.entity.EntityType
import org.bukkit.entity.Giant
import org.bukkit.entity.Player
import org.bukkit.event.entity.CreatureSpawnEvent
import org.bukkit.inventory.ItemStack
import org.bukkit.persistence.PersistentDataType
import project.kompass.travellersTales.TravellersTales
import project.kompass.travellersTales.registry.MobKeys
import project.kompass.travellersTales.util.BiomeValidator
import java.io.File
import java.util.UUID
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin
import kotlin.random.Random

class GiantManager(private val plugin: TravellersTales) {

    companion object {
        private const val PLAYER_GROUP_RADIUS_SQ = 64.0 * 64.0
        private const val MIN_DIST_FROM_GROUP_MEMBER_SQ = 20.0 * 20.0
    }

    var config: GiantConfig = GiantConfig.load(plugin.config)
        private set

    val activeFights = HashMap<UUID, ActiveGiantFight>()
    var purpurGiantAiActive: Boolean = false
        private set

    private var trackedNightDay: Long = -1L
    private val spawnedPlayersTonight = HashSet<UUID>()
    private val dragonKilledCache = HashSet<UUID>()

    private val dragonAdvancementKey = NamespacedKey.minecraft("end/kill_dragon")
    private var cachedDragonAdvancement: Advancement? = null

    fun init() {
        purpurGiantAiActive = detectAndEnablePurpurGiantAi()
        cachedDragonAdvancement = Bukkit.getAdvancement(dragonAdvancementKey)

        Bukkit.getScheduler().runTaskTimer(plugin, Runnable {
            if (!config.enabled) return@Runnable
            checkNightlyPerPlayerSpawns()
        }, 200L, 200L)
    }

    fun reloadConfig() {
        config = GiantConfig.load(plugin.config)
        activeFights.values.forEach { fight ->
            fight.config = config
            plugin.bossBarManager.createBossBar(fight.giant, config.bossBar)
        }
    }

    private fun detectAndEnablePurpurGiantAi(): Boolean {
        val purpurFile = File(Bukkit.getWorldContainer(), "purpur.yml")
        val isPurpur = try {
            Class.forName("org.purpurmc.purpur.PurpurConfig")
            true
        } catch (_: ClassNotFoundException) {
            purpurFile.exists()
        }

        if (!isPurpur) {
            plugin.logger.info("[Giant] Standard Paper detected — using built-in custom Giant AI.")
            return false
        }

        try {
            if (purpurFile.exists()) {
                val yaml = YamlConfiguration.loadConfiguration(purpurFile)
                yaml.set("world-settings.default.mobs.giant.have-ai", true)
                yaml.set("world-settings.default.mobs.giant.have-hostile-ai", true)
                yaml.set("world-settings.default.mobs.giant.movement-speed", config.movementSpeed)
                yaml.set("world-settings.default.mobs.giant.attack-damage", config.attackDamage)
                yaml.set("world-settings.default.mobs.giant.max-health", config.maxHealth)
                yaml.set("world-settings.default.mobs.giant.step-height", 2.0)
                yaml.save(purpurFile)
            }

            for (world in Bukkit.getWorlds()) {
                runCatching {
                    val handle = world.javaClass.getMethod("getHandle").invoke(world)
                    val purpurConfigField = handle.javaClass.fields.firstOrNull { it.name == "purpurConfig" }
                    val purpurConfig = purpurConfigField?.get(handle)
                    if (purpurConfig != null) {
                        purpurConfig.javaClass.getField("giantHaveAI").setBoolean(purpurConfig, true)
                        purpurConfig.javaClass.getField("giantHaveHostileAI").setBoolean(purpurConfig, true)
                    }
                }
            }

            plugin.logger.info("[Giant] Purpur detected — enabled purpur.yml Giant AI!")
            return true
        } catch (ex: Exception) {
            plugin.logger.warning("[Giant] Purpur detected, but live config reflection fell back to custom AI: ${ex.message}")
            return false
        }
    }

    fun hasKilledEnderDragon(player: Player): Boolean {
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

    fun isOnThreeDayCooldown(player: Player, nowMillis: Long = System.currentTimeMillis()): Boolean {
        val until = player.persistentDataContainer.get(MobKeys.GIANT_COOLDOWN_UNTIL, PersistentDataType.LONG)
            ?: return false
        if (nowMillis >= until) {
            player.persistentDataContainer.remove(MobKeys.GIANT_COOLDOWN_UNTIL)
            return false
        }
        return true
    }

    fun applyThreeDayCooldown(player: Player) {
        val expiresAt = System.currentTimeMillis() + config.cooldownMillis
        player.persistentDataContainer.set(MobKeys.GIANT_COOLDOWN_UNTIL, PersistentDataType.LONG, expiresAt)
        plugin.travellerManager.deferNaturalBossesForThreeDays(player)
    }

    fun isPlayerEngagedOrSpawnedTonight(player: Player): Boolean {
        return player.uniqueId in spawnedPlayersTonight ||
                activeFights.values.any { it.huntedPlayerId == player.uniqueId }
    }

    fun recordGiantEncounterCooldowns(fight: ActiveGiantFight, killer: Player?) {
        killer?.let { applyThreeDayCooldown(it) }
        fight.huntedPlayerId?.let { id ->
            Bukkit.getPlayer(id)?.let { hunted -> applyThreeDayCooldown(hunted) }
        }
    }

    fun handleGiantChunkUnloaded(fight: ActiveGiantFight) {
        if (fight.isDying) return
        activeFights.remove(fight.giant.uniqueId)
        fight.huntedPlayerId?.let { id ->
            Bukkit.getPlayer(id)?.let { hunted ->
                applyThreeDayCooldown(hunted)
            }
        }
        fight.forceCleanup(killGiant = true)
    }

    private fun hasActiveGiantNear(world: World, x: Double, z: Double): Boolean {
        for (fight in activeFights.values) {
            if (fight.world != world || fight.isDying) continue
            val g = fight.giant
            if (!g.isValid || g.health <= 0.0) continue
            val gLoc = g.location
            val dx = gLoc.x - x
            val dz = gLoc.z - z
            if ((dx * dx + dz * dz) <= PLAYER_GROUP_RADIUS_SQ) {
                return true
            }
        }
        return false
    }

    private fun checkNightlyPerPlayerSpawns() {
        val nowMillis = System.currentTimeMillis()
        val safeHalf = config.safeZoneHalfSize
        val preDragonInterval = config.preDragonIntervalDays

        for (world in Bukkit.getWorlds()) {
            if (world.environment != World.Environment.NORMAL) continue
            val players = world.players
            if (players.isEmpty()) continue

            val timeOfDay = world.time % 24000L
            if (timeOfDay !in 13000L..23000L) continue

            val currentDay = world.fullTime / 24000L
            if (currentDay != trackedNightDay) {
                trackedNightDay = currentDay
                spawnedPlayersTonight.clear()
            }

            // Pass 1: Collect eligible players with cheapest checks first
            val eligible = mutableListOf<Player>()
            for (player in players) {
                if (player.isDead || (player.gameMode != GameMode.SURVIVAL && player.gameMode != GameMode.ADVENTURE)) continue
                val pid = player.uniqueId
                if (pid in spawnedPlayersTonight) continue

                val pLoc = player.location
                val px = pLoc.x
                val py = pLoc.blockY
                val pz = pLoc.z

                if (py > BiomeValidator.MAX_GIANT_ALTITUDE_Y) continue
                if (abs(px) <= safeHalf && abs(pz) <= safeHalf) continue

                val killedDragon = hasKilledEnderDragon(player)
                if (!killedDragon) {
                    if (currentDay % preDragonInterval != 0L) continue
                } else {
                    if (isOnThreeDayCooldown(player, nowMillis)) continue
                }

                if (plugin.travellerManager.isDeferredByRecentBoss(player, currentDay)) continue
                if (plugin.travellerManager.isPlayerEngagedOrDue(player)) continue

                // If an active Giant is already nearby, share that Giant instead of spawning a second one
                if (hasActiveGiantNear(world, px, pz)) {
                    spawnedPlayersTonight.add(pid)
                    applyThreeDayCooldown(player)
                    continue
                }

                val highestY = world.getHighestBlockYAt(pLoc.blockX, pLoc.blockZ)
                if (py < highestY - 4) continue
                if (!BiomeValidator.isValidGiantBiome(world, pLoc.blockX, py, pLoc.blockZ)) continue

                eligible.add(player)
            }

            if (eligible.isEmpty()) continue

            // Pass 2: Group nearby eligible players (<= 64 blocks) into 1 Giant per cluster,
            // while allowing multiple Giants across separate players/clusters
            for (anchorPlayer in eligible) {
                if (anchorPlayer.uniqueId in spawnedPlayersTonight) continue

                val anchorLoc = anchorPlayer.location
                val cluster = mutableListOf(anchorPlayer)
                for (other in eligible) {
                    if (other === anchorPlayer || other.uniqueId in spawnedPlayersTonight) continue
                    if (other.location.distanceSquared(anchorLoc) <= PLAYER_GROUP_RADIUS_SQ) {
                        cluster.add(other)
                    }
                }

                val searchCenter = if (cluster.size == 1) {
                    anchorLoc
                } else {
                    var sumX = 0.0
                    var sumY = 0.0
                    var sumZ = 0.0
                    for (member in cluster) {
                        val mLoc = member.location
                        sumX += mLoc.x
                        sumY += mLoc.y
                        sumZ += mLoc.z
                    }
                    val invSize = 1.0 / cluster.size
                    Location(world, sumX * invSize, sumY * invSize, sumZ * invSize)
                }

                val spawnLoc = findSmartGiantSpawnLocation(searchCenter, cluster) ?: continue

                // Mark every player in the cluster (and any other eligible player within 64 blocks of the spawn)
                for (member in cluster) {
                    spawnedPlayersTonight.add(member.uniqueId)
                    applyThreeDayCooldown(member)
                }
                for (other in eligible) {
                    if (other.uniqueId !in spawnedPlayersTonight &&
                        other.location.distanceSquared(spawnLoc) <= PLAYER_GROUP_RADIUS_SQ
                    ) {
                        spawnedPlayersTonight.add(other.uniqueId)
                        applyThreeDayCooldown(other)
                    }
                }

                spawnGiant(spawnLoc, anchorPlayer.uniqueId)
            }
        }
    }

    fun findSmartGiantSpawnLocation(playerLoc: Location): Location? =
        findSmartGiantSpawnLocation(playerLoc, emptyList())

    private fun findSmartGiantSpawnLocation(centerLoc: Location, groupMembers: List<Player>): Location? {
        val world = centerLoc.world ?: return null
        val minY = world.minHeight + 1
        val maxY = world.maxHeight - 13
        val safeHalf = config.safeZoneHalfSize

        repeat(12) {
            val angle = Random.nextDouble(0.0, 2.0 * PI)
            val dist = Random.nextDouble(32.0, 48.0)
            val x = (centerLoc.x + cos(angle) * dist).toInt()
            val z = (centerLoc.z + sin(angle) * dist).toInt()

            if (abs(x) <= safeHalf && abs(z) <= safeHalf) return@repeat

            // Prevent spawning directly on top of another member of a close player group
            if (groupMembers.size > 1) {
                var tooClose = false
                for (member in groupMembers) {
                    val mLoc = member.location
                    val dx = x - mLoc.x
                    val dz = z - mLoc.z
                    if ((dx * dx + dz * dz) < MIN_DIST_FROM_GROUP_MEMBER_SQ) {
                        tooClose = true
                        break
                    }
                }
                if (tooClose) return@repeat
            }

            if (!areGiantChunksLoaded(world, x, z)) return@repeat

            val highestY = world.getHighestBlockYAt(x, z)
            val y = (highestY + 1).coerceIn(minY, maxY)
            if (y > BiomeValidator.MAX_GIANT_ALTITUDE_Y) return@repeat

            val spawnBlock = world.getBlockAt(x, y, z)
            if (spawnBlock.lightFromBlocks > 7 || spawnBlock.lightFromSky < 10) return@repeat

            if (!BiomeValidator.isValidGiantBiome(world, x, y, z)) return@repeat

            if (hasGiantClearance(world, x, y, z)) {
                val candidate = Location(world, x + 0.5, y.toDouble(), z + 0.5)
                val dx = centerLoc.x - candidate.x
                val dz = centerLoc.z - candidate.z
                if (dx * dx + dz * dz > 1e-4) {
                    candidate.setDirection(org.bukkit.util.Vector(dx, 0.0, dz))
                }
                return candidate
            }
        }
        return null
    }

    private fun areGiantChunksLoaded(world: World, centerX: Int, centerZ: Int): Boolean {
        val minChunkX = (centerX - 3) shr 4
        val maxChunkX = (centerX + 3) shr 4
        val minChunkZ = (centerZ - 3) shr 4
        val maxChunkZ = (centerZ + 3) shr 4
        for (cx in minChunkX..maxChunkX) {
            for (cz in minChunkZ..maxChunkZ) {
                if (!world.isChunkLoaded(cx, cz)) return false
            }
        }
        return true
    }

    /**
     * Heightmap-accelerated 7x13x7 clearance check:
     * Skips any column where the O(1) chunk heightmap sits below [cy], turning ~637 block
     * lookups on open terrain into ~5 solid-ground checks + 49 heightmap reads.
     */
    private fun hasGiantClearance(world: World, cx: Int, cy: Int, cz: Int): Boolean {
        val baseBlock = world.getBlockAt(cx, cy - 1, cz)
        if (!baseBlock.type.isSolid || baseBlock.isLiquid) return false

        val groundCorners = arrayOf(
            world.getBlockAt(cx - 3, cy - 1, cz - 3),
            world.getBlockAt(cx + 3, cy - 1, cz - 3),
            world.getBlockAt(cx - 3, cy - 1, cz + 3),
            world.getBlockAt(cx + 3, cy - 1, cz + 3)
        )
        for (gc in groundCorners) {
            if (!gc.type.isSolid || gc.isLiquid) return false
        }

        val maxCheckY = cy + 12
        for (x in -3..3) {
            val bx = cx + x
            for (z in -3..3) {
                val bz = cz + z
                val colTopY = world.getHighestBlockYAt(bx, bz)
                // Everything above colTopY is guaranteed air — skip entire column!
                if (colTopY < cy) continue

                val upperY = min(maxCheckY, colTopY)
                for (by in cy..upperY) {
                    val b = world.getBlockAt(bx, by, bz)
                    if (b.isLiquid) return false
                    val mat = b.type
                    if (mat.isSolid && !Tag.LEAVES.isTagged(mat)) {
                        return false
                    }
                }
            }
        }
        return true
    }

    fun spawnGiant(location: Location, huntedPlayerId: UUID? = null): ActiveGiantFight {
        val world = requireNotNull(location.world) { "World cannot be null" }
        val giant = world.spawn(location, Giant::class.java, CreatureSpawnEvent.SpawnReason.CUSTOM)
        val fight = ActiveGiantFight(plugin, giant, config, huntedPlayerId, useFallbackAi = !purpurGiantAiActive)
        activeFights[giant.uniqueId] = fight
        fight.start()
        return fight
    }

    fun handleGiantKilledByPlayer(fight: ActiveGiantFight, killer: Player?) {
        activeFights.remove(fight.giant.uniqueId)
        fight.onDeath()
        recordGiantEncounterCooldowns(fight, killer)
    }

    fun handlePlayerKilledByGiant(fight: ActiveGiantFight, deadPlayer: Player) {
        applyThreeDayCooldown(deadPlayer)
    }

    fun getFight(entity: Entity): ActiveGiantFight? = activeFights[entity.uniqueId]

    fun getFightHuntingPlayer(playerId: UUID): ActiveGiantFight? =
        activeFights.values.firstOrNull { it.huntedPlayerId == playerId }

    fun unregisterGiant(id: UUID) {
        activeFights.remove(id)?.onDeath()
    }

    fun generateDrops(): List<ItemStack> = listOf(
        ItemStack(Material.ROTTEN_FLESH, 64),
        ItemStack(Material.ROTTEN_FLESH, 64),
        ItemStack(Material.BONE, 64)
    )

    fun runFixRoutine() {
        activeFights.values.toList().forEach { it.forceCleanup(killGiant = true) }
        activeFights.clear()
    }
}