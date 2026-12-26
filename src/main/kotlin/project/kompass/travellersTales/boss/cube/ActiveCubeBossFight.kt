package project.kompass.travellersTales.boss.cube

import org.bukkit.*
import org.bukkit.attribute.Attribute
import org.bukkit.block.Block
import org.bukkit.block.data.BlockData
import org.bukkit.damage.DamageSource
import org.bukkit.damage.DamageType
import org.bukkit.entity.*
import org.bukkit.event.entity.CreatureSpawnEvent
import org.bukkit.persistence.PersistentDataType
import org.bukkit.potion.PotionEffect
import org.bukkit.potion.PotionEffectType
import org.bukkit.scheduler.BukkitTask
import org.bukkit.util.Vector
import project.kompass.travellersTales.TravellersTales
import project.kompass.travellersTales.listener.MobDropProtectionListener
import project.kompass.travellersTales.registry.MobKeys
import project.kompass.travellersTales.util.BossKillTracker
import project.kompass.travellersTales.util.ExperienceUtil
import project.kompass.travellersTales.util.mm
import java.util.UUID
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

class ActiveCubeBossFight(
    private val plugin: TravellersTales,
    val type: CubeBossType,
    val world: World,
    val spawnOrigin: Location,
    var settings: CubeBossSettings
) {
    private val tasks = HashSet<BukkitTask>()
    private val minionIds = HashSet<UUID>()

    // Reusable scratch locations for hot loops
    private val scratchCubeLoc = Location(null, 0.0, 0.0, 0.0)
    private val scratchPlayerLoc = Location(null, 0.0, 0.0, 0.0)
    private val scratchLoc = Location(null, 0.0, 0.0, 0.0)

    // Cached immutable particle/block data to avoid per-tick allocations
    private val dustTransition: Particle.DustTransition = type.dustTransition
    private val slamBlockData: BlockData = if (type == CubeBossType.WORLD_SLIME) {
        Material.SLIME_BLOCK.createBlockData()
    } else {
        Material.MAGMA_BLOCK.createBlockData()
    }

    // Active boss entities: 1 entity in Phase 1 (300 HP), 2 twin entities in Phase 2 (100 HP each)
    val activeCubes = mutableListOf<AbstractCubeMob>()
    private val slammingCubes = HashSet<UUID>()

    var currentPhase: Int = 1
        private set
    private var isCompleted: Boolean = false

    fun start() {
        val mainBoss = spawnBossCube(
            location = spawnOrigin,
            size = settings.phase1Size,
            maxHealth = settings.phase1Health,
            nameMiniMessage = settings.displayName
        )
        activeCubes.add(mainBoss)
        plugin.bossBarManager.createBossBar(mainBoss, settings.bossBar)
        scheduleCoreLoops()
    }

    /**
     * Reconstructs an ActiveCubeBossFight from an existing World Slime or Magma Core loaded from disk.
     */
    fun restoreFromLoadedCube(loadedCube: AbstractCubeMob) {
        currentPhase = if (loadedCube.size <= settings.phase2Size) 2 else 1
        val maxHp = if (currentPhase == 1) settings.phase1Health else settings.phase2Health
        val savedHp = loadedCube.persistentDataContainer.get(MobKeys.BOSS_CUSTOM_HEALTH, PersistentDataType.DOUBLE)
            ?: loadedCube.health.takeIf { it > 0.0 }
            ?: maxHp

        loadedCube.getAttribute(Attribute.MAX_HEALTH)?.baseValue = maxHp
        loadedCube.health = savedHp.coerceIn(1.0, maxHp)
        loadedCube.getAttribute(Attribute.FOLLOW_RANGE)?.baseValue = settings.followRange
        loadedCube.getAttribute(Attribute.SAFE_FALL_DISTANCE)?.baseValue = 1000.0
        loadedCube.getAttribute(Attribute.FALL_DAMAGE_MULTIPLIER)?.baseValue = 0.0

        activeCubes.clear()
        activeCubes.add(loadedCube)

        val bar = if (currentPhase == 2) {
            settings.bossBar.copy(title = settings.bossBar.phase2Title)
        } else {
            settings.bossBar
        }
        plugin.bossBarManager.createBossBar(loadedCube, bar)
        scheduleCoreLoops()
    }

    /**
     * Refreshes any unloaded/reloaded CraftSlime or CraftMagmaCube wrapper in [activeCubes].
     * Uses `health <= 0.0` rather than `isDead` because Paper marks unloaded-to-chunk entities as `isDead == true`.
     */
    fun refreshLiveCubes() {
        val iterator = activeCubes.listIterator()
        while (iterator.hasNext()) {
            val current = iterator.next()
            if (current.health <= 0.0) {
                slammingCubes.remove(current.uniqueId)
                plugin.bossBarManager.unregisterById(current.uniqueId)
                iterator.remove()
                continue
            }

            if (!current.isValid) {
                val live = Bukkit.getEntity(current.uniqueId) as? AbstractCubeMob
                if (live != null) {
                    if (live.health <= 0.0) {
                        slammingCubes.remove(live.uniqueId)
                        plugin.bossBarManager.unregisterById(live.uniqueId)
                        iterator.remove()
                    } else if (live.isValid) {
                        slammingCubes.remove(live.uniqueId)
                        iterator.set(live)
                        val bar = if (currentPhase == 2) {
                            settings.bossBar.copy(title = settings.bossBar.phase2Title)
                        } else {
                            settings.bossBar
                        }
                        plugin.bossBarManager.createBossBar(live, bar)
                    }
                } else {
                    slammingCubes.remove(current.uniqueId)
                }
            }
        }
    }

    fun rebindCube(loadedCube: AbstractCubeMob) {
        for (i in activeCubes.indices) {
            if (activeCubes[i].uniqueId == loadedCube.uniqueId) {
                val wasUnloaded = !activeCubes[i].isValid
                activeCubes[i] = loadedCube
                if (wasUnloaded) {
                    slammingCubes.remove(loadedCube.uniqueId)
                }
                val bar = if (currentPhase == 2) {
                    settings.bossBar.copy(title = settings.bossBar.phase2Title)
                } else {
                    settings.bossBar
                }
                plugin.bossBarManager.createBossBar(loadedCube, bar)
                return
            }
        }
    }

    private fun spawnBossCube(location: Location, size: Int, maxHealth: Double, nameMiniMessage: String): AbstractCubeMob {
        return world.spawn(location, type.entityClass, CreatureSpawnEvent.SpawnReason.CUSTOM) { cube ->
            cube.persistentDataContainer.set(MobKeys.MOB_ID, PersistentDataType.STRING, type.mobId)
            cube.size = size
            cube.customName(nameMiniMessage.mm())
            cube.isCustomNameVisible = true
            cube.isPersistent = true
            cube.isPersistenceRequired = true

            // Set health & combat stats AFTER setting size (since setSize resets vanilla Slime attributes)
            cube.getAttribute(Attribute.MAX_HEALTH)?.baseValue = maxHealth
            cube.health = maxHealth
            cube.persistentDataContainer.set(MobKeys.BOSS_CUSTOM_HEALTH, PersistentDataType.DOUBLE, maxHealth)
            cube.getAttribute(Attribute.FOLLOW_RANGE)?.baseValue = settings.followRange // 64.0
            cube.getAttribute(Attribute.KNOCKBACK_RESISTANCE)?.baseValue = if (currentPhase == 1) 0.75 else 0.45
            cube.getAttribute(Attribute.ATTACK_DAMAGE)?.baseValue = if (currentPhase == 1) 12.0 else 7.0

            cube.getAttribute(Attribute.SAFE_FALL_DISTANCE)?.baseValue = 1000.0
            cube.getAttribute(Attribute.FALL_DAMAGE_MULTIPLIER)?.baseValue = 0.0
        }
    }

    private fun scheduleCoreLoops() {
        // 2-Tick Loop: Ambient Particles
        runTimer(2L, 2L) {
            if (isCompleted || activeCubes.isEmpty()) return@runTimer

            for (i in 0 until activeCubes.size) {
                val cube = activeCubes[i]
                if (!cube.isValid || cube.health <= 0.0) continue

                cube.getLocation(scratchCubeLoc)
                scratchCubeLoc.y += cube.height * 0.5
                world.spawnParticle(
                    Particle.DUST_COLOR_TRANSITION,
                    scratchCubeLoc,
                    4, cube.width * 0.4, cube.height * 0.4, cube.width * 0.4, 0.0,
                    dustTransition
                )
                world.spawnParticle(
                    type.accentParticle,
                    scratchCubeLoc,
                    2, cube.width * 0.35, cube.height * 0.35, cube.width * 0.35, 0.02
                )
            }
        }

        // 20-Tick (1s) Loop: Chunk-Reload Re-binding, MaxCombatDistance (256.0) & Target Acquisition
        runTimer(20L, 20L) {
            if (isCompleted) return@runTimer
            refreshLiveCubes()

            for (i in 0 until activeCubes.size) {
                val cube = activeCubes[i]
                if (!cube.isValid || cube.health <= 0.0) continue

                cube.persistentDataContainer.set(MobKeys.BOSS_CUSTOM_HEALTH, PersistentDataType.DOUBLE, cube.health)

                cube.getLocation(scratchCubeLoc)
                if (cube.world == spawnOrigin.world &&
                    scratchCubeLoc.distanceSquared(spawnOrigin) > settings.maxCombatDistanceSquared
                ) {
                    cube.teleport(spawnOrigin)
                }

                val target = resolveTarget(cube)
                if (target != null) {
                    cube.target = target
                }
            }
        }

        // Special Attack Loop: Sky-High Jump & Ground Slam
        runTimer(settings.slamIntervalTicks, settings.slamIntervalTicks) {
            if (isCompleted) return@runTimer
            refreshLiveCubes()

            for (i in 0 until activeCubes.size) {
                val cube = activeCubes[i]
                if (!cube.isValid || cube.health <= 0.0) continue
                if (cube.uniqueId in slammingCubes) continue

                val target = resolveTarget(cube) ?: continue
                cube.getLocation(scratchCubeLoc)
                target.getLocation(scratchPlayerLoc)
                if (scratchCubeLoc.distanceSquared(scratchPlayerLoc) <= 1600.0) { // Within 40 blocks
                    performSkyHighJumpSlam(cube, target)
                }
            }
        }
    }

    // ========================================================================
    // ON ATTACK: OOZING + SLIME MINION (WORLD SLIME) / 30s FIRE + MAGMA MINION (MAGMA CORE)
    // ========================================================================

    fun onBossDealAttack(attackerCube: AbstractCubeMob, victim: LivingEntity) {
        rebindCube(attackerCube)
        if (type == CubeBossType.WORLD_SLIME) {
            victim.addPotionEffect(
                PotionEffect(PotionEffectType.OOZING, settings.debuffDurationTicks, 0, false, true, true)
            )
            world.playSound(victim.location, Sound.ENTITY_SLIME_SQUISH, SoundCategory.HOSTILE, 1.5f, 0.7f)
            spawnNormalMinions(attackerCube.location, count = 1, size = 2)
        } else {
            victim.fireTicks = victim.fireTicks.coerceAtLeast(settings.debuffDurationTicks)
            world.playSound(victim.location, Sound.ITEM_FIRECHARGE_USE, SoundCategory.HOSTILE, 1.5f, 0.8f)
            spawnNormalMinions(attackerCube.location, count = 1, size = 2)
        }
    }

    // ========================================================================
    // SPECIAL ATTACK: SKY-HIGH JUMP & GROUND SLAM
    // ========================================================================

    private fun performSkyHighJumpSlam(initialCube: AbstractCubeMob, target: LivingEntity) {
        val cubeId = initialCube.uniqueId
        slammingCubes.add(cubeId)

        val launchOrigin = initialCube.location.clone()
        world.playSound(launchOrigin, Sound.ENTITY_SLIME_JUMP, SoundCategory.HOSTILE, 3.0f, 0.5f)
        world.playSound(launchOrigin, Sound.ENTITY_BREEZE_WIND_BURST, SoundCategory.HOSTILE, 2.0f, 0.6f)
        world.spawnParticle(Particle.GUST_EMITTER_SMALL, launchOrigin, 3, 1.0, 0.2, 1.0, 0.0)
        world.spawnParticle(type.accentParticle, launchOrigin, 40, 1.2, 0.5, 1.2, 0.1)

        val toTarget = target.location.toVector().subtract(launchOrigin.toVector()).setY(0.0)
        if (toTarget.lengthSquared() > 1e-4) toTarget.normalize()
        initialCube.velocity = Vector(toTarget.x * 0.75, 1.75, toTarget.z * 0.75)

        var airborneTicks = 0
        var hasStartedPlunge = false
        var slamTask: BukkitTask? = null
        slamTask = runTimer(1L, 1L) {
            airborneTicks++
            val cube = activeCubes.firstOrNull { it.uniqueId == cubeId }
            if (isCompleted || cube == null || !cube.isValid || cube.health <= 0.0 || airborneTicks > 120) {
                slammingCubes.remove(cubeId)
                cancelTask(slamTask)
                return@runTimer
            }

            cube.getLocation(scratchCubeLoc)
            world.spawnParticle(type.accentParticle, scratchCubeLoc, 8, 0.8, 0.4, 0.8, 0.05)
            world.spawnParticle(Particle.DUST_COLOR_TRANSITION, scratchCubeLoc, 6, 0.8, 0.4, 0.8, 0.0, dustTransition)

            if (airborneTicks == 22 && !hasStartedPlunge) {
                hasStartedPlunge = true
                if (target.isValid && target.world == world) {
                    val steer = target.location.toVector().subtract(scratchCubeLoc.toVector()).setY(0.0)
                    if (steer.lengthSquared() > 1e-4) steer.normalize()
                    cube.velocity = Vector(steer.x * 0.55, -2.1, steer.z * 0.55)
                } else {
                    cube.velocity = Vector(0.0, -2.1, 0.0)
                }
                world.playSound(scratchCubeLoc, Sound.ENTITY_WARDEN_SONIC_CHARGE, SoundCategory.HOSTILE, 2.5f, 1.5f)
            }

            val belowBx = scratchCubeLoc.blockX
            val belowBy = (scratchCubeLoc.y - 0.4).toInt().coerceIn(world.minHeight, world.maxHeight - 1)
            val belowBz = scratchCubeLoc.blockZ
            val groundedAfterPlunge = hasStartedPlunge && airborneTicks >= 25 &&
                    (cube.isOnGround || (abs(cube.velocity.y) < 0.08 &&
                            world.isChunkLoaded(belowBx shr 4, belowBz shr 4) &&
                            !world.getBlockAt(belowBx, belowBy, belowBz).isPassable))

            if ((airborneTicks > 12 && cube.isOnGround) || groundedAfterPlunge) {
                slammingCubes.remove(cubeId)
                cancelTask(slamTask)
                executeGroundSlamImpact(cube)
            }
        }
    }

    private fun executeGroundSlamImpact(cube: AbstractCubeMob) {
        val origin = cube.location.clone()
        val radius = settings.slamRadius // 8.0 blocks
        val damage = if (currentPhase == 1) settings.slamDamagePhase1 else settings.slamDamagePhase2

        world.playSound(origin, Sound.ITEM_MACE_SMASH_GROUND_HEAVY, SoundCategory.HOSTILE, 3.5f, 0.7f)
        world.playSound(origin, Sound.ENTITY_GENERIC_EXPLODE, SoundCategory.HOSTILE, 2.5f, 0.75f)
        if (type == CubeBossType.WORLD_SLIME) {
            world.playSound(origin, Sound.BLOCK_SLIME_BLOCK_BREAK, SoundCategory.HOSTILE, 3.0f, 0.6f)
        } else {
            world.playSound(origin, Sound.ENTITY_MAGMA_CUBE_SQUISH, SoundCategory.HOSTILE, 3.0f, 0.5f)
            world.playSound(origin, Sound.ITEM_FIRECHARGE_USE, SoundCategory.HOSTILE, 3.0f, 0.6f)
        }

        world.spawnParticle(Particle.GUST_EMITTER_LARGE, origin.clone().add(0.0, 0.4, 0.0), 3, 1.5, 0.2, 1.5, 0.0)
        world.spawnParticle(Particle.DUST_PLUME, origin.clone().add(0.0, 0.2, 0.0), 90, 3.0, 0.3, 3.0, 0.06)
        world.spawnParticle(type.accentParticle, origin.clone().add(0.0, 0.8, 0.0), 100, 2.5, 0.8, 2.5, 0.15)

        terraformSlamArea(origin, radius.toInt())

        val ox = origin.x
        val oy = origin.y + 0.25
        val oz = origin.z
        for (wave in 1..4) {
            val r = (radius / 4.0) * wave
            runLater((wave * 2).toLong()) {
                val points = (r * 10).toInt().coerceAtLeast(16)
                scratchLoc.world = world
                for (i in 0 until points) {
                    val angle = 2.0 * PI * i / points
                    val px = ox + cos(angle) * r
                    val pz = oz + sin(angle) * r
                    scratchLoc.set(px, oy, pz)
                    world.spawnParticle(Particle.BLOCK, scratchLoc, 5, 0.2, 0.15, 0.2, 0.1, slamBlockData)
                    world.spawnParticle(Particle.DUST_COLOR_TRANSITION, scratchLoc, 2, 0.15, 0.1, 0.15, 0.0, dustTransition)
                    if (i % 2 == 0) {
                        scratchLoc.y = oy + 0.2
                        world.spawnParticle(type.accentParticle, scratchLoc, 2, 0.1, 0.1, 0.1, 0.03)
                    }
                }
            }
        }

        val radiusSq = radius * radius
        val unblockableSource = DamageSource.builder(DamageType.SONIC_BOOM)
            .withCausingEntity(cube)
            .withDirectEntity(cube)
            .build()

        origin.getNearbyLivingEntities(radius, 5.0, radius).forEach { victim ->
            if (activeCubes.any { it.uniqueId == victim.uniqueId }) return@forEach
            if (victim.persistentDataContainer.has(MobKeys.CUBE_BOSS_MINION, PersistentDataType.BYTE)) return@forEach
            if (victim is Player && (victim.gameMode == GameMode.CREATIVE || victim.gameMode == GameMode.SPECTATOR)) {
                return@forEach
            }

            victim.getLocation(scratchPlayerLoc)
            val dx = scratchPlayerLoc.x - ox
            val dz = scratchPlayerLoc.z - oz
            if ((dx * dx + dz * dz) <= radiusSq) {
                victim.damage(damage, unblockableSource)

                if (type == CubeBossType.WORLD_SLIME) {
                    victim.addPotionEffect(
                        PotionEffect(PotionEffectType.OOZING, settings.debuffDurationTicks, 0, false, true, true)
                    )
                } else {
                    victim.fireTicks = victim.fireTicks.coerceAtLeast(settings.debuffDurationTicks)
                }

                val pushDir = Vector(dx, 0.0, dz)
                if (pushDir.lengthSquared() > 1e-4) pushDir.normalize()
                victim.velocity = victim.velocity.add(pushDir.multiply(0.75).setY(0.5))
            }
        }
    }

    private fun terraformSlamArea(center: Location, radius: Int) {
        val radiusSq = radius * radius
        val cx = center.blockX
        val cy = center.blockY
        val cz = center.blockZ
        val minWorldY = world.minHeight
        val maxWorldY = world.maxHeight - 1

        for (x in -radius..radius) {
            val bx = cx + x
            for (z in -radius..radius) {
                if ((x * x + z * z) > radiusSq) continue
                val bz = cz + z

                if (!world.isChunkLoaded(bx shr 4, bz shr 4)) continue

                for (dy in -2..1) {
                    val by = (cy + dy).coerceIn(minWorldY, maxWorldY)
                    val ground = world.getBlockAt(bx, by, bz)
                    if (ground.type == Material.GRASS_BLOCK ||
                        ground.type == Material.MYCELIUM ||
                        ground.type == Material.PODZOL
                    ) {
                        ground.type = Material.DIRT
                    }
                }

                for (dy in -1..4) {
                    val by = (cy + dy).coerceIn(minWorldY, maxWorldY)
                    val b = world.getBlockAt(bx, by, bz)
                    if (isBreakableFoliage(b)) {
                        b.breakNaturally()
                    }
                }

                if (type == CubeBossType.MAGMA_CORE && Random.nextDouble() < 0.28) {
                    val surfaceY = world.getHighestBlockYAt(bx, bz)
                    if (abs(surfaceY - cy) <= 4 && surfaceY + 1 <= maxWorldY) {
                        val fireBlock = world.getBlockAt(bx, surfaceY + 1, bz)
                        val below = world.getBlockAt(bx, surfaceY, bz)
                        if (fireBlock.type.isAir && below.type.isSolid) {
                            fireBlock.type = Material.FIRE
                        }
                    }
                }
            }
        }
    }

    private fun isBreakableFoliage(block: Block): Boolean {
        val mat = block.type
        if (mat.isAir) return false
        return Tag.LEAVES.isTagged(mat) ||
                Tag.FLOWERS.isTagged(mat) ||
                Tag.REPLACEABLE_BY_TREES.isTagged(mat) ||
                Tag.CROPS.isTagged(mat) ||
                mat == Material.BAMBOO ||
                mat == Material.SUGAR_CANE ||
                mat == Material.DEAD_BUSH ||
                mat == Material.VINE ||
                mat == Material.MOSS_CARPET ||
                mat == Material.SWEET_BERRY_BUSH
    }

    // ========================================================================
    // PHASE 1 -> PHASE 2 SPLIT & PHASE 2 TWIN DEATHS
    // ========================================================================

    fun handleCubeDeath(deadCube: AbstractCubeMob) {
        refreshLiveCubes()
        activeCubes.removeIf { it.uniqueId == deadCube.uniqueId || (it.isValid && it.health <= 0.0) }
        slammingCubes.remove(deadCube.uniqueId)
        plugin.bossBarManager.unregisterById(deadCube.uniqueId)

        val deathLoc = deadCube.location.clone()

        if (currentPhase == 1) {
            currentPhase = 2
            world.playSound(deathLoc, Sound.ENTITY_SLIME_SQUISH, SoundCategory.HOSTILE, 3.0f, 0.5f)
            world.playSound(deathLoc, Sound.ENTITY_ZOMBIE_VILLAGER_CURE, SoundCategory.HOSTILE, 2.0f, 0.8f)
            world.spawnParticle(type.accentParticle, deathLoc.clone().add(0.0, 1.5, 0.0), 120, 1.8, 1.5, 1.8, 0.15)
            world.spawnParticle(
                Particle.DUST_COLOR_TRANSITION,
                deathLoc.clone().add(0.0, 1.5, 0.0),
                100, 1.8, 1.5, 1.8, 0.0,
                dustTransition
            )

            val offsets = listOf(Vector(2.2, 0.5, 0.0), Vector(-2.2, 0.5, 0.0))
            for (offset in offsets) {
                val twinLoc = deathLoc.clone().add(offset)
                val twin = spawnBossCube(
                    location = twinLoc,
                    size = settings.phase2Size,
                    maxHealth = settings.phase2Health, // 100.0 HP each
                    nameMiniMessage = settings.splitDisplayName
                )
                twin.velocity = offset.clone().normalize().multiply(0.55).setY(0.5)
                activeCubes.add(twin)
                plugin.bossBarManager.createBossBar(twin, settings.bossBar.copy(title = settings.bossBar.phase2Title))
            }
            return
        }

        spawnNormalMinions(deathLoc, count = 5, size = 2)

        if (activeCubes.isEmpty()) {
            completeFightAndDropRewards(deathLoc, deadCube.killer)
        }
    }

    private fun spawnNormalMinions(origin: Location, count: Int, size: Int) {
        val spawnLoc = origin.clone().add(0.0, 0.5, 0.0)
        for (i in 0 until count) {
            val angle = (2.0 * PI * i / count) + Random.nextDouble(-0.3, 0.3)
            val launchVec = Vector(cos(angle) * 0.45, 0.45, sin(angle) * 0.45)

            val minion = world.spawn(spawnLoc, type.entityClass, CreatureSpawnEvent.SpawnReason.CUSTOM) { m ->
                m.persistentDataContainer.set(MobKeys.CUBE_BOSS_MINION, PersistentDataType.BYTE, 1)
                m.size = size
                m.velocity = launchVec
            }
            minionIds.add(minion.uniqueId)
        }
    }

    private fun completeFightAndDropRewards(finalLocation: Location, killer: Player?) {
        if (isCompleted) return
        isCompleted = true
        cancelAllTasks()

        val participants = HashSet<Player>()
        killer?.let { participants.add(it) }
        for (p in world.players) {
            p.getLocation(scratchPlayerLoc)
            if (scratchPlayerLoc.distanceSquared(finalLocation) <= 4096.0) { // 64^2
                participants.add(p)
            }
        }
        participants.forEach {
            BossKillTracker.recordBossKill(it, type.mobId)
            plugin.travellerManager.deferNaturalBossesForThreeDays(it)
        }

        val dropLoc = finalLocation.clone().add(0.0, 0.8, 0.0)
        world.playSound(dropLoc, Sound.UI_TOAST_CHALLENGE_COMPLETE, SoundCategory.PLAYERS, 1.5f, 1.0f)
        world.playSound(dropLoc, Sound.ENTITY_GENERIC_EXPLODE, SoundCategory.HOSTILE, 2.5f, 0.9f)
        world.spawnParticle(Particle.FLASH, dropLoc, 2, 0.0, 0.0, 0.0, 0.0, type.primaryColor)
        world.spawnParticle(
            Particle.DUST_COLOR_TRANSITION,
            dropLoc,
            120, 1.5, 1.2, 1.5, 0.05,
            dustTransition
        )

        val boots = plugin.cubeBossManager.createSpecialBoots(type)
        world.dropItemNaturally(dropLoc, boots) { item ->
            item.isGlowing = true
            MobDropProtectionListener.protectDrop(item)
            item.velocity = Vector(0.0, 0.35, 0.0)
        }

        ExperienceUtil.spawnLevelOrbs(dropLoc, settings.expLevelsDropped, orbCount = 15)
        plugin.cubeBossManager.unregisterFight(this)
    }

    fun forceCleanup() {
        isCompleted = true
        cancelAllTasks()
        activeCubes.toList().forEach { cube ->
            plugin.bossBarManager.unregisterById(cube.uniqueId)
            if (cube.isValid) {
                cube.remove()
            } else {
                (Bukkit.getEntity(cube.uniqueId) as? AbstractCubeMob)?.remove()
            }
        }
        activeCubes.clear()
        slammingCubes.clear()

        for (minionId in minionIds) {
            Bukkit.getEntity(minionId)?.remove()
        }
        minionIds.clear()

        for (minion in spawnOrigin.getNearbyEntitiesByType(type.entityClass, settings.maxCombatDistance + 32.0)) {
            if (minion.persistentDataContainer.has(MobKeys.CUBE_BOSS_MINION, PersistentDataType.BYTE)) {
                minion.remove()
            }
        }
    }

    private fun resolveTarget(cube: AbstractCubeMob): Player? {
        val current = cube.target as? Player
        if (current != null && current.isValid && !current.isDead && current.world == world &&
            (current.gameMode == GameMode.SURVIVAL || current.gameMode == GameMode.ADVENTURE)
        ) {
            return current
        }

        cube.getLocation(scratchCubeLoc)
        val followRangeSq = settings.followRange * settings.followRange
        var nearest: Player? = null
        var bestDistSq = followRangeSq

        for (player in world.players) {
            if (player.isDead || (player.gameMode != GameMode.SURVIVAL && player.gameMode != GameMode.ADVENTURE)) {
                continue
            }
            player.getLocation(scratchPlayerLoc)
            val distSq = scratchPlayerLoc.distanceSquared(scratchCubeLoc)
            if (distSq <= bestDistSq) {
                bestDistSq = distSq
                nearest = player
            }
        }
        return nearest
    }

    private fun runLater(delay: Long, action: () -> Unit): BukkitTask {
        lateinit var task: BukkitTask
        task = Bukkit.getScheduler().runTaskLater(plugin, Runnable {
            try {
                if (!isCompleted) action()
            } finally {
                tasks.remove(task)
            }
        }, delay)
        tasks.add(task)
        return task
    }

    private fun runTimer(delay: Long, period: Long, action: () -> Unit): BukkitTask {
        val task = Bukkit.getScheduler().runTaskTimer(plugin, Runnable(action), delay, period)
        tasks.add(task)
        return task
    }

    private fun cancelTask(task: BukkitTask?) {
        if (task == null) return
        task.cancel()
        tasks.remove(task)
    }

    private fun cancelAllTasks() {
        tasks.toList().forEach { it.cancel() }
        tasks.clear()
    }
}