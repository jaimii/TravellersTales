package project.kompass.travellersTales.boss.golem

import org.bukkit.*
import org.bukkit.attribute.Attribute
import org.bukkit.damage.DamageSource
import org.bukkit.damage.DamageType
import org.bukkit.entity.*
import org.bukkit.event.entity.EntityDamageByEntityEvent
import org.bukkit.persistence.PersistentDataType
import org.bukkit.potion.PotionEffect
import org.bukkit.potion.PotionEffectType
import org.bukkit.scheduler.BukkitTask
import org.bukkit.util.Vector
import project.kompass.travellersTales.TravellersTales
import project.kompass.travellersTales.listener.MobDropProtectionListener
import project.kompass.travellersTales.registry.MobKeys
import project.kompass.travellersTales.util.mm
import java.util.UUID
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

class ActiveDreadnoughtFight(
    private val plugin: TravellersTales,
    var golem: IronGolem,
    var config: DreadnoughtConfig
) {
    val golemId: UUID = golem.uniqueId
    val world: World
        get() = golem.world

    private val tasks = HashSet<BukkitTask>()
    private var patrolAnchor: Location = golem.location.clone()

    // Reusable scratch locations for 1-tick & 20-tick loops
    private val scratchGolemLoc = Location(null, 0.0, 0.0, 0.0)
    private val scratchTargetLoc = Location(null, 0.0, 0.0, 0.0)
    private val scratchPlayerLoc = Location(null, 0.0, 0.0, 0.0)

    var isDying: Boolean = false
        private set
    private var isCleanedUp: Boolean = false
    private var isPerformingSmash: Boolean = false
    private var lastSmashMillis: Long = 0L
    private var lastBashMillis: Long = 0L
    private var fastAttackCooldownTicks: Int = 0

    // Performance target cache & line-of-sight timeout
    private var cachedTarget: LivingEntity? = null
    private var targetScanCooldownTicks: Int = 0
    private var lostSightTicks: Int = 0

    // Beacon Energy Particle Palette
    private val beaconCyanColor = Color.fromRGB(0, 245, 255)
    private val beaconCyanGold = Particle.DustTransition(
        beaconCyanColor,              // Beacon Cyan
        Color.fromRGB(255, 215, 0),   // Dreadnought Gold
        1.7f
    )
    private val beaconOverloadRed = Particle.DustTransition(
        beaconCyanColor,
        Color.fromRGB(255, 50, 50),
        2.0f
    )

    fun start(playSpawnAnimation: Boolean = true, preserveCurrentHealth: Boolean = false) {
        configureGolemEntity(preserveCurrentHealth)
        plugin.bossBarManager.createBossBar(golem, config.bossBar)
        scheduleCoreLoops()
        if (playSpawnAnimation) {
            playBeaconSpawnAnimation()
        } else {
            world.playSound(golem.location, Sound.BLOCK_BEACON_ACTIVATE, SoundCategory.NEUTRAL, 2.5f, 1.0f)
        }
    }

    fun rebindGolem(loadedGolem: IronGolem) {
        this.golem = loadedGolem
        if (!isDying) {
            isPerformingSmash = false
            configureGolemEntity(preserveCurrentHealth = true)
            plugin.bossBarManager.createBossBar(loadedGolem, config.bossBar)
        }
    }

    private fun ensureLiveGolem(): Boolean {
        if (golem.isValid) return true
        val live = Bukkit.getEntity(golemId) as? IronGolem
        if (live != null && live.isValid) {
            rebindGolem(live)
            return true
        }
        return false
    }

    private fun configureGolemEntity(preserveCurrentHealth: Boolean) {
        val savedHealth = if (preserveCurrentHealth) {
            golem.persistentDataContainer.get(MobKeys.BOSS_CUSTOM_HEALTH, PersistentDataType.DOUBLE)
                ?: golem.health.takeIf { it > 0.0 }
                ?: config.maxHealth
        } else {
            config.maxHealth
        }

        golem.persistentDataContainer.set(MobKeys.MOB_ID, PersistentDataType.STRING, "dreadnought_golem")
        golem.customName(config.displayName.mm())
        golem.isCustomNameVisible = true
        golem.isPlayerCreated = true
        golem.isPersistent = true
        golem.isPersistenceRequired = true

        golem.getAttribute(Attribute.MAX_HEALTH)?.baseValue = config.maxHealth
        golem.health = savedHealth.coerceIn(1.0, config.maxHealth)
        golem.persistentDataContainer.set(MobKeys.BOSS_CUSTOM_HEALTH, PersistentDataType.DOUBLE, golem.health)

        golem.getAttribute(Attribute.ATTACK_DAMAGE)?.baseValue = config.attackDamage
        golem.getAttribute(Attribute.ARMOR)?.baseValue = config.armor
        golem.getAttribute(Attribute.MOVEMENT_SPEED)?.baseValue = config.movementSpeed
        golem.getAttribute(Attribute.FOLLOW_RANGE)?.baseValue = config.followRange // 64.0
        golem.getAttribute(Attribute.KNOCKBACK_RESISTANCE)?.baseValue = config.knockbackResistance
        golem.getAttribute(Attribute.STEP_HEIGHT)?.baseValue = 1.5
        golem.getAttribute(Attribute.SAFE_FALL_DISTANCE)?.baseValue = 100.0

        if (!isDying) {
            golem.addPotionEffect(
                PotionEffect(PotionEffectType.REGENERATION, PotionEffect.INFINITE_DURATION, 0, true, false, false)
            )
        }
    }

    // ========================================================================
    // BEACON SPAWN ANIMATION
    // ========================================================================

    private fun playBeaconSpawnAnimation() {
        val origin = golem.location.clone()
        val coreLoc = origin.clone().add(0.0, 1.4, 0.0)

        world.playSound(origin, Sound.BLOCK_BEACON_ACTIVATE, SoundCategory.NEUTRAL, 3.0f, 1.0f)
        world.playSound(origin, Sound.BLOCK_BEACON_POWER_SELECT, SoundCategory.NEUTRAL, 3.0f, 1.2f)
        world.spawnParticle(Particle.FLASH, coreLoc, 2, 0.0, 0.0, 0.0, 0.0, beaconCyanColor)

        for (y in 0..24) {
            val beamPt = origin.clone().add(0.0, y.toDouble(), 0.0)
            world.spawnParticle(Particle.END_ROD, beamPt, 4, 0.15, 0.3, 0.15, 0.02)
            world.spawnParticle(Particle.DUST_COLOR_TRANSITION, beamPt, 6, 0.25, 0.3, 0.25, 0.0, beaconCyanGold)
        }

        var tick = 0
        var introTask: BukkitTask? = null
        introTask = runTimer(1L, 1L) {
            tick++
            if (!ensureLiveGolem() || isDying || tick > 30) {
                cancelTask(introTask)
                return@runTimer
            }

            val radius = 2.4 * (1.0 - (tick / 30.0))
            val yOffset = (tick / 30.0) * 2.2
            val center = golem.location.add(0.0, yOffset, 0.0)
            for (i in 0 until 12) {
                val angle = (tick * 0.25) + (i * PI / 6.0)
                val pt = center.clone().add(cos(angle) * radius, 0.0, sin(angle) * radius)
                world.spawnParticle(Particle.DUST_COLOR_TRANSITION, pt, 1, 0.0, 0.0, 0.0, 0.0, beaconCyanGold)
                if (i % 3 == 0) {
                    world.spawnParticle(Particle.ELECTRIC_SPARK, pt, 1, 0.05, 0.05, 0.05, 0.0)
                }
            }
        }
    }

    // ========================================================================
    // CORE LOOPS: LINE-OF-SIGHT TARGETING, FAST ATTACKS, HEAL AURA & SMASH AI
    // ========================================================================

    private fun scheduleCoreLoops() {
        // 1-Tick Loop: Rapid Attack Cadence with Cached Visible Target System
        runTimer(1L, 1L) {
            if (isDying || isPerformingSmash) return@runTimer
            if (!ensureLiveGolem() || golem.health <= 0.0) return@runTimer

            if (golem.target is Player) {
                golem.target = null
            }

            if (fastAttackCooldownTicks > 0) fastAttackCooldownTicks--

            golem.getLocation(scratchGolemLoc)
            val followSq = config.followRange * config.followRange
            val target = cachedTarget
            if (target == null || !target.isValid || target.isDead || !isHostileEnemy(target) ||
                target.world != world
            ) {
                cachedTarget = null
                lostSightTicks = 0
            } else {
                target.getLocation(scratchTargetLoc)
                if (scratchTargetLoc.distanceSquared(scratchGolemLoc) > followSq) {
                    cachedTarget = null
                    lostSightTicks = 0
                }
            }

            if (cachedTarget == null) {
                if (targetScanCooldownTicks > 0) {
                    targetScanCooldownTicks--
                } else {
                    targetScanCooldownTicks = 15
                    cachedTarget = resolveHostileTarget()
                    lostSightTicks = 0
                    if (cachedTarget != null) {
                        golem.target = cachedTarget
                    } else if (golem.target != null) {
                        golem.target = null
                    }
                }
            }

            val current = cachedTarget ?: return@runTimer
            current.getLocation(scratchTargetLoc)
            val distSq = scratchGolemLoc.distanceSquared(scratchTargetLoc)
            if (distSq <= 14.0 && fastAttackCooldownTicks <= 0 && canSeeTarget(current)) {
                fastAttackCooldownTicks = config.attackCadenceTicks // 12 ticks
                golem.swingMainHand()
                golem.attack(current)
            }
        }

        // 20-Tick (1s) Loop: MaxCombatDistance, Health Sync, Line-of-Sight Timeout, Pursuit & SmashMech
        runTimer(20L, 20L) {
            if (isDying || isPerformingSmash) return@runTimer
            if (!ensureLiveGolem() || golem.health <= 0.0) return@runTimer

            golem.persistentDataContainer.set(MobKeys.BOSS_CUSTOM_HEALTH, PersistentDataType.DOUBLE, golem.health)

            golem.getLocation(scratchGolemLoc)
            if (golem.world == patrolAnchor.world &&
                scratchGolemLoc.distanceSquared(patrolAnchor) > config.maxCombatDistanceSquared
            ) {
                golem.teleport(patrolAnchor)
                golem.getLocation(scratchGolemLoc)
            }

            val target = cachedTarget ?: return@runTimer

            if (!canSeeTarget(target)) {
                lostSightTicks += 20
                if (lostSightTicks >= 60) {
                    cachedTarget = null
                    lostSightTicks = 0
                    if (golem.target == target) {
                        golem.target = null
                    }
                    golem.pathfinder.stopPathfinding()
                }
                return@runTimer
            }
            lostSightTicks = 0
            golem.target = target

            target.getLocation(scratchTargetLoc)
            val distSq = scratchGolemLoc.distanceSquared(scratchTargetLoc)
            if (distSq > 9.0) {
                golem.pathfinder.moveTo(target, 1.15)
            }

            val now = System.currentTimeMillis()
            if (distSq <= config.smashGrabRangeSquared && (now - lastSmashMillis) >= config.smashCooldownMillis) {
                lastSmashMillis = now
                triggerGrabAndSlamAttack(target)
            }
        }

        // 40-Tick (2s) Loop: Audible Passive Beacon Hum & 16x16 Allied Golem Healing Aura
        runTimer(40L, 40L) {
            if (isDying) return@runTimer
            if (!ensureLiveGolem() || golem.health <= 0.0) return@runTimer

            val coreLoc = golem.location.add(0.0, 1.5, 0.0)
            world.playSound(coreLoc, Sound.BLOCK_BEACON_AMBIENT, SoundCategory.NEUTRAL, 3.5f, 1.0f)
            world.spawnParticle(Particle.DUST_COLOR_TRANSITION, coreLoc, 8, 0.35, 0.35, 0.35, 0.0, beaconCyanGold)
            world.spawnParticle(Particle.END_ROD, coreLoc, 3, 0.25, 0.25, 0.25, 0.01)

            if (!golem.hasPotionEffect(PotionEffectType.REGENERATION)) {
                golem.addPotionEffect(
                    PotionEffect(PotionEffectType.REGENERATION, PotionEffect.INFINITE_DURATION, 0, true, false, false)
                )
            }

            val r = config.healAuraRadius
            for (allyGolem in golem.location.getNearbyEntitiesByType(IronGolem::class.java, r, r, r)) {
                if (allyGolem == golem || !allyGolem.isValid || allyGolem.health <= 0.0) continue
                allyGolem.addPotionEffect(
                    PotionEffect(PotionEffectType.REGENERATION, 100, 0, true, true, true)
                )
                world.spawnParticle(
                    Particle.HAPPY_VILLAGER,
                    allyGolem.location.add(0.0, 1.5, 0.0),
                    6, 0.5, 0.5, 0.5, 0.0
                )
            }
        }
    }

    // ========================================================================
    // GRAB-AND-SLAM ATTACK (SmashMech) WITH BOOSTED Y-KNOCKBACK
    // ========================================================================

    private fun isBossInInvulnerableAnimation(target: LivingEntity): Boolean {
        return when (target) {
            is EnderDragon -> true
            is Wither -> plugin.witherManager.activeFight?.let {
                it.witherId == target.uniqueId && (it.inIntro || it.inMidpoint)
            } ?: false
            is Warden -> plugin.wardenManager.getFight(target)?.let {
                it.isTransitionInvulnerable || it.isDying
            } ?: false
            is Giant -> plugin.giantManager.getFight(target)?.let {
                it.isCrawlingOut || it.isDying
            } ?: false
            is Mannequin -> plugin.herobrineManager.getFight(target)?.let {
                it.currentPhase == 0 || it.isFloatingInvulnerable || it.isDyingAnimation
            } ?: false
            else -> false
        }
    }

    private fun triggerGrabAndSlamAttack(target: LivingEntity) {
        isPerformingSmash = true

        val dist = golem.location.distance(target.location)
        if (dist > 4.5) {
            val jumpDir = target.location.toVector().subtract(golem.location.toVector()).setY(0.0)
            if (jumpDir.lengthSquared() > 1e-4) jumpDir.normalize()
            golem.velocity = jumpDir.multiply((dist * 0.16).coerceAtMost(1.6)).setY(0.65)
        }

        val grabDelay = if (dist > 4.5) 12L else 1L
        runLater(grabDelay) {
            if (!ensureLiveGolem() || isDying) {
                isPerformingSmash = false
                return@runLater
            }

            val grabTarget = if (target.isValid && !target.isDead && canSeeTarget(target)) target else resolveHostileTarget()
            if (grabTarget == null || isBossInInvulnerableAnimation(grabTarget)) {
                isPerformingSmash = false
                return@runLater
            }

            golem.swingMainHand()
            golem.velocity = Vector(0.0, 1.0, 0.0)
            world.playSound(golem.location, Sound.ENTITY_IRON_GOLEM_ATTACK, SoundCategory.NEUTRAL, 2.5f, 0.6f)
            world.playSound(golem.location, Sound.BLOCK_BEACON_POWER_SELECT, SoundCategory.NEUTRAL, 2.5f, 1.5f)

            var holdTick = 0
            var holdTask: BukkitTask? = null
            holdTask = runTimer(1L, 1L) {
                holdTick++
                if (!ensureLiveGolem() || isDying) {
                    cancelTask(holdTask)
                    isPerformingSmash = false
                    return@runTimer
                }

                if (holdTick <= 22 && grabTarget.isValid && !grabTarget.isDead) {
                    val overheadLoc = golem.location.clone().add(0.0, 3.1, 0.0)
                    overheadLoc.yaw = grabTarget.location.yaw
                    overheadLoc.pitch = grabTarget.location.pitch
                    grabTarget.teleport(overheadLoc)
                    grabTarget.velocity = Vector(0.0, 0.0, 0.0)

                    world.spawnParticle(Particle.ELECTRIC_SPARK, overheadLoc.clone().add(0.0, 0.5, 0.0), 5, 0.4, 0.4, 0.4, 0.05)
                    world.spawnParticle(Particle.DUST_COLOR_TRANSITION, overheadLoc, 4, 0.3, 0.3, 0.3, 0.0, beaconCyanGold)
                }

                if (holdTick == 20) {
                    golem.velocity = Vector(0.0, -1.6, 0.0)
                }

                if (holdTick >= 26) {
                    cancelTask(holdTask)
                    try {
                        executeSlamImpact(grabTarget)
                    } finally {
                        isPerformingSmash = false
                    }
                }
            }
        }
    }

    private fun executeSlamImpact(grabbedTarget: LivingEntity) {
        val forward = golem.location.direction.setY(0.0)
        if (forward.lengthSquared() > 1e-4) forward.normalize() else forward.setX(1.0)
        val slamOrigin = golem.location.clone().add(forward.multiply(1.5))
        slamOrigin.y = golem.location.y

        val sbx = slamOrigin.blockX
        val sby = (slamOrigin.blockY - 1).coerceIn(world.minHeight, world.maxHeight - 1)
        val sbz = slamOrigin.blockZ
        val groundBlockData = if (world.isChunkLoaded(sbx shr 4, sbz shr 4)) {
            world.getBlockAt(sbx, sby, sbz).type.takeIf { it.isSolid }?.createBlockData()
                ?: Material.DIRT.createBlockData()
        } else {
            Material.DIRT.createBlockData()
        }

        val pierceSource = DamageSource.builder(DamageType.SONIC_BOOM)
            .withCausingEntity(golem)
            .withDirectEntity(golem)
            .build()

        if (grabbedTarget.isValid && !grabbedTarget.isDead) {
            grabbedTarget.teleport(slamOrigin)
            grabbedTarget.damage(config.smashPrimaryDamage, pierceSource)
            grabbedTarget.velocity = Vector(0.0, 0.85, 0.0)
        }

        golem.swingMainHand()
        world.playSound(slamOrigin, Sound.ITEM_MACE_SMASH_GROUND_HEAVY, SoundCategory.NEUTRAL, 3.0f, 0.7f)
        world.playSound(slamOrigin, Sound.ENTITY_GENERIC_EXPLODE, SoundCategory.NEUTRAL, 2.5f, 0.8f)
        world.playSound(slamOrigin, Sound.ENTITY_IRON_GOLEM_HURT, SoundCategory.NEUTRAL, 2.0f, 0.5f)

        world.spawnParticle(Particle.EXPLOSION_EMITTER, slamOrigin, 1)
        world.spawnParticle(Particle.GUST_EMITTER_LARGE, slamOrigin.clone().add(0.0, 0.4, 0.0), 3, 1.2, 0.2, 1.2, 0.0)
        world.spawnParticle(Particle.BLOCK, slamOrigin.clone().add(0.0, 0.8, 0.0), 200, 2.0, 0.5, 2.0, 0.15, groundBlockData)
        world.spawnParticle(Particle.DUST_PLUME, slamOrigin.clone().add(0.0, 0.3, 0.0), 80, 2.5, 0.3, 2.5, 0.06)

        val maxR = config.smashAoeRadius
        for (wave in 1..4) {
            val r = (maxR / 4.0) * wave
            runLater((wave * 2).toLong()) {
                val points = (r * 10).toInt().coerceAtLeast(16)
                for (i in 0 until points) {
                    val angle = 2.0 * PI * i / points
                    val pt = slamOrigin.clone().add(cos(angle) * r, 0.25, sin(angle) * r)
                    world.spawnParticle(Particle.BLOCK, pt, 5, 0.2, 0.15, 0.2, 0.1, groundBlockData)
                    if (i % 2 == 0) {
                        world.spawnParticle(Particle.DUST_COLOR_TRANSITION, pt, 1, 0.0, 0.0, 0.0, 0.0, beaconCyanGold)
                    }
                }
            }
        }

        val radiusSq = maxR * maxR
        slamOrigin.getNearbyLivingEntities(maxR, 5.0, maxR).forEach { entity ->
            if (entity == golem || entity == grabbedTarget) return@forEach
            if (!isHostileEnemy(entity) || !canSeeTarget(entity)) return@forEach

            val dx = entity.location.x - slamOrigin.x
            val dz = entity.location.z - slamOrigin.z
            if ((dx * dx + dz * dz) <= radiusSq) {
                entity.damage(config.smashAoeDamage, pierceSource)
                val pushDir = entity.location.toVector().subtract(slamOrigin.toVector()).setY(0.0)
                if (pushDir.lengthSquared() > 1e-4) pushDir.normalize()
                entity.velocity = pushDir.multiply(1.3).setY(1.55)
            }
        }
    }

    // ========================================================================
    // DREADNOUGHT BASH (20 Hearts Damage + Great Knockback)
    // ========================================================================

    fun onMeleeAttack(target: LivingEntity, event: EntityDamageByEntityEvent) {
        if (!isHostileEnemy(target)) {
            event.isCancelled = true
            return
        }

        val now = System.currentTimeMillis()
        if ((now - lastBashMillis) < config.bashCooldownMillis) return
        lastBashMillis = now

        event.damage = config.bashDamage

        val tLoc = target.location.add(0.0, 1.0, 0.0)
        world.playSound(tLoc, Sound.ENTITY_PLAYER_ATTACK_CRIT, SoundCategory.NEUTRAL, 2.0f, 1.0f)
        world.playSound(tLoc, Sound.ITEM_MACE_SMASH_GROUND_HEAVY, SoundCategory.NEUTRAL, 1.5f, 1.0f)

        listOf(0L, 5L).forEach { delay ->
            runLater(delay) {
                if (!target.isValid) return@runLater
                val pLoc = target.location.add(0.0, 1.0, 0.0)
                world.spawnParticle(Particle.GUST, pLoc, 7, 0.9, 0.9, 0.9, 0.0)
                world.spawnParticle(Particle.CRIT, pLoc, 25, 0.6, 0.6, 0.6, 0.2)
                world.spawnParticle(Particle.DUST_COLOR_TRANSITION, pLoc, 20, 0.7, 0.7, 0.7, 0.0, beaconCyanGold)
            }
        }

        target.addPotionEffect(PotionEffect(PotionEffectType.SLOWNESS, 200, 6, false, true, true))

        val bashDir = target.location.toVector().subtract(golem.location.toVector()).setY(0.0)
        if (bashDir.lengthSquared() > 1e-4) bashDir.normalize() else bashDir.setX(1.0)

        Bukkit.getScheduler().runTask(plugin, Runnable {
            if (target.isValid) {
                target.velocity = bashDir.clone().multiply(config.bashKnockbackStrength).setY(0.85)
            }
        })
    }

    // ========================================================================
    // BEACON DEATH ANIMATION (CHUNK-UNLOAD SAFE)
    // ========================================================================

    fun triggerBeaconDeathAnimation() {
        if (isDying) return
        isDying = true

        ensureLiveGolem()
        cancelAllTasks()
        plugin.bossBarManager.unregisterById(golemId)

        golem.clearActivePotionEffects()
        golem.health = 1.0
        golem.setAI(false)
        golem.setInvulnerable(true)
        golem.velocity = Vector(0.0, 0.0, 0.0)

        var lastCoreLoc = golem.location.clone().add(0.0, 1.5, 0.0)
        world.playSound(lastCoreLoc, Sound.BLOCK_BEACON_DEACTIVATE, SoundCategory.NEUTRAL, 3.0f, 1.0f)

        var tick = 0
        var deathTask: BukkitTask? = null
        deathTask = runTimer(1L, 1L) {
            tick++
            if (!ensureLiveGolem() || tick >= 40) {
                cancelTask(deathTask)
                if (golem.isValid) {
                    lastCoreLoc = golem.location.clone().add(0.0, 1.5, 0.0)
                }
                detonateBeaconCoreClimax(lastCoreLoc)
                return@runTimer
            }

            val currentCore = golem.location.add(0.0, 1.5, 0.0)
            lastCoreLoc = currentCore.clone()
            val ringRadius = 0.5 + (tick / 40.0) * 2.0

            for (i in 0 until 10) {
                val angle = (tick * 0.3) + (i * PI / 5.0)
                val pt = currentCore.clone().add(cos(angle) * ringRadius, sin(tick * 0.2) * 0.5, sin(angle) * ringRadius)
                world.spawnParticle(Particle.DUST_COLOR_TRANSITION, pt, 1, 0.0, 0.0, 0.0, 0.0, beaconOverloadRed)
                world.spawnParticle(Particle.END_ROD, pt, 1, 0.02, 0.02, 0.02, 0.01)
            }

            if (tick % 10 == 0) {
                val pitch = (1.0f - (tick / 60.0f)).coerceAtLeast(0.5f)
                world.playSound(currentCore, Sound.BLOCK_BEACON_DEACTIVATE, SoundCategory.NEUTRAL, 2.5f, pitch)
                world.playSound(currentCore, Sound.ENTITY_IRON_GOLEM_HURT, SoundCategory.NEUTRAL, 2.5f, pitch)
            }
        }
    }

    private fun detonateBeaconCoreClimax(coreLoc: Location) {
        try {
            val targetWorld = coreLoc.world ?: world
            for (p in targetWorld.players) {
                p.getLocation(scratchPlayerLoc)
                if (scratchPlayerLoc.distanceSquared(coreLoc) <= 4096.0) { // 64^2
                    plugin.travellerManager.deferNaturalBossesForThreeDays(p)
                }
            }

            targetWorld.playSound(coreLoc, Sound.BLOCK_BEACON_DEACTIVATE, SoundCategory.NEUTRAL, 3.5f, 0.55f)
            targetWorld.playSound(coreLoc, Sound.BLOCK_GLASS_BREAK, SoundCategory.BLOCKS, 3.0f, 0.7f)
            targetWorld.playSound(coreLoc, Sound.ENTITY_IRON_GOLEM_DEATH, SoundCategory.NEUTRAL, 2.5f, 0.8f)

            targetWorld.spawnParticle(Particle.FLASH, coreLoc, 2, 0.0, 0.0, 0.0, 0.0, beaconCyanColor)
            targetWorld.spawnParticle(Particle.END_ROD, coreLoc, 120, 1.2, 1.2, 1.2, 0.25)
            targetWorld.spawnParticle(Particle.ELECTRIC_SPARK, coreLoc, 100, 1.5, 1.5, 1.5, 0.2)
            targetWorld.spawnParticle(Particle.BLOCK, coreLoc, 80, 1.0, 1.2, 1.0, 0.15, Material.BEACON.createBlockData())
            targetWorld.spawnParticle(Particle.BLOCK, coreLoc, 80, 1.0, 1.2, 1.0, 0.15, Material.IRON_BLOCK.createBlockData())

            plugin.dreadnoughtManager.generateDrops().forEach { stack ->
                targetWorld.dropItemNaturally(coreLoc, stack) { item ->
                    item.isGlowing = true
                    MobDropProtectionListener.protectDrop(item)
                    item.velocity = item.velocity.add(Vector(0.0, 0.25, 0.0))
                }
            }
        } finally {
            forceCleanup(killGolem = true)
            plugin.dreadnoughtManager.activeFights.remove(golemId)
        }
    }

    // ========================================================================
    // HOSTILE TARGETING, LINE-OF-SIGHT & CLEANUP HELPERS
    // ========================================================================

    fun canSeeTarget(target: LivingEntity): Boolean {
        if (!golem.isValid || !target.isValid || golem.world != target.world) return false
        return golem.hasLineOfSight(target)
    }

    fun isHostileEnemy(entity: LivingEntity): Boolean {
        if (entity == golem) return false
        if (entity is EnderDragon) return false
        if (entity is Mannequin) {
            val pdc = entity.persistentDataContainer
            if (pdc.get(MobKeys.MOB_ID, PersistentDataType.STRING) == "herobrine") {
                val hbFight = plugin.herobrineManager.getFight(entity)
                return hbFight == null || !hbFight.isDyingAnimation
            }
            if (pdc.has(MobKeys.HEROBRINE_MINION, PersistentDataType.BYTE)) {
                return true
            }
            return false
        }
        if (entity is Player || entity is AbstractVillager || entity is Golem || entity is Animals || entity is Allay) {
            return false
        }
        if (entity is Tameable && entity.isTamed) return false
        return entity is Enemy || entity is Monster || entity is Slime || entity is Ghast || entity is Phantom || entity is Shulker
    }

    private fun resolveHostileTarget(): LivingEntity? {
        val current = golem.target
        if (current != null && current.isValid && !current.isDead && isHostileEnemy(current) && canSeeTarget(current)) {
            return current
        }

        val gLoc = golem.location
        val candidates = gLoc.getNearbyLivingEntities(config.followRange)
            .filter { !it.isDead && isHostileEnemy(it) }
            .sortedBy { it.location.distanceSquared(gLoc) }

        return candidates.firstOrNull { canSeeTarget(it) }
    }

    fun onDeath() {
        forceCleanup(killGolem = false)
    }

    fun forceCleanup(killGolem: Boolean) {
        isCleanedUp = true
        cancelAllTasks()
        plugin.bossBarManager.unregisterById(golemId)
        if (killGolem) {
            if (golem.isValid) {
                golem.remove()
            } else {
                (Bukkit.getEntity(golemId) as? IronGolem)?.remove()
            }
        }
    }

    private fun runLater(delay: Long, action: () -> Unit): BukkitTask {
        lateinit var task: BukkitTask
        task = Bukkit.getScheduler().runTaskLater(plugin, Runnable {
            try {
                if (!isCleanedUp) action()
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