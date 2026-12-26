package project.kompass.travellersTales.boss.warden

import net.kyori.adventure.text.format.NamedTextColor
import org.bukkit.*
import org.bukkit.attribute.Attribute
import org.bukkit.attribute.AttributeModifier
import org.bukkit.damage.DamageSource
import org.bukkit.damage.DamageType
import org.bukkit.entity.*
import org.bukkit.event.entity.CreatureSpawnEvent
import org.bukkit.inventory.ItemStack
import org.bukkit.persistence.PersistentDataType
import org.bukkit.potion.PotionEffect
import org.bukkit.potion.PotionEffectType
import org.bukkit.scheduler.BukkitTask
import org.bukkit.scoreboard.Team
import org.bukkit.util.Transformation
import org.bukkit.util.Vector
import org.joml.AxisAngle4f
import org.joml.Vector3f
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
import kotlin.math.floor
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

class ActiveWardenFight(
    private val plugin: TravellersTales,
    var warden: Warden,
    var config: WardenConfig,
    val summonerId: UUID? = null
) {
    val wardenId: UUID = warden.uniqueId
    val world: World
        get() = warden.world

    private val tasks = HashSet<BukkitTask>()
    private val tempEntityIds = HashSet<UUID>()
    private val jumpLockedPlayers = HashSet<UUID>()
    private var wardenTeam: Team? = null
    private val snareJumpLockKey = NamespacedKey(plugin, "warden_snare_jump_lock")
    private var isCleanedUp: Boolean = false

    // Reusable scratch locations
    private val scratchWardenLoc = Location(null, 0.0, 0.0, 0.0)
    private val scratchPlayerLoc = Location(null, 0.0, 0.0, 0.0)
    private val scratchLoc = Location(null, 0.0, 0.0, 0.0)

    var arenaCenter: Location = warden.location.clone()
        private set

    // Vanilla detection state: false until a Player legitimately angers/engages the Warden
    var hasEngagedTarget: Boolean = false
        private set

    // Phase & Combat State Flags
    var currentPhase: Int = 1
        private set
    var isTransitionInvulnerable: Boolean = false
        private set
    var isVulnerable: Boolean = false
        private set
    var parryWindow: Boolean = false
        private set
    var isParryCharging: Boolean = false
        private set
    var isStunned: Boolean = false
        private set
    var isDiggingTeleport: Boolean = false
        private set
    var isDying: Boolean = false
        private set

    // Re-entrancy lock to prevent SONIC_BOOM damage events from recursively triggering fireExtendedSonicBoomRay
    var isFiringExtendedBoom: Boolean = false
        private set

    private var parryTask: BukkitTask? = null
    private var unreachableTicks: Int = 0
    private var digCooldownTicks: Int = 0
    private var extendedBoomCooldownTicks: Int = 0
    var lastCombatTimestamp: Long = System.currentTimeMillis()

    private val darkSculkBlue = Color.fromRGB(0, 71, 171)
    private val soulCyanTransition = Particle.DustTransition(
        Color.fromRGB(0, 110, 215),
        Color.fromRGB(5, 20, 45),
        2.0f
    )

    fun start(autoAggro: Boolean = false) {
        setupTeam()
        configureWardenEntity(autoAggro)
        plugin.bossBarManager.createBossBar(warden, config.bossBar)

        if (autoAggro) {
            markTargetEngaged()
            summonerId?.let { id ->
                Bukkit.getPlayer(id)?.let { player ->
                    if (player.world == world && !player.isDead) {
                        warden.target = player
                        warden.increaseAnger(player, 150)
                    }
                }
            }
        } else {
            // Clear any pre-loaded shrieker spawn anger so the Warden investigates naturally first
            for (p in world.players) {
                warden.clearAnger(p)
            }
        }

        scheduleCoreLoops()
    }

    fun markTargetEngaged() {
        if (!hasEngagedTarget) {
            hasEngagedTarget = true
            lastCombatTimestamp = System.currentTimeMillis()
            if (warden.isValid) {
                warden.getAttribute(Attribute.FOLLOW_RANGE)?.baseValue = config.followRange
            }
        }
    }

    private fun ensureLiveWarden(): Boolean {
        if (warden.isValid) return true
        val live = Bukkit.getEntity(wardenId) as? Warden
        if (live != null && live.isValid) {
            warden = live
            plugin.bossBarManager.rebindEntity(live)
            return true
        }
        return false
    }

    private fun setupTeam() {
        val scoreboard = Bukkit.getScoreboardManager().mainScoreboard
        val teamName = "Warden_${wardenId.toString().take(8)}"
        scoreboard.getTeam(teamName)?.unregister()
        wardenTeam = scoreboard.registerNewTeam(teamName).apply {
            setAllowFriendlyFire(false)
            color(NamedTextColor.DARK_BLUE)
            addEntity(warden)
        }
    }

    private fun configureWardenEntity(autoAggro: Boolean) {
        warden.persistentDataContainer.set(MobKeys.MOB_ID, PersistentDataType.STRING, "the_warden")
        warden.customName(null)
        warden.isCustomNameVisible = false

        warden.isPersistent = false
        warden.isPersistenceRequired = false

        warden.getAttribute(Attribute.MAX_HEALTH)?.baseValue = config.maxHealth
        warden.health = config.maxHealth
        // Keep vanilla 16.0 follow range while searching; expand to config.followRange once engaged
        warden.getAttribute(Attribute.FOLLOW_RANGE)?.baseValue = if (autoAggro) config.followRange else 16.0
    }

    // ========================================================================
    // CORE LOOPS: VANILLA SEARCH/INVESTIGATION -> ENGAGED BOSS COMBAT
    // ========================================================================

    private fun scheduleCoreLoops() {
        runTimer(20L, 20L) {
            if (isDying || isCleanedUp) return@runTimer
            if (!ensureLiveWarden()) {
                if (!isDying) {
                    plugin.wardenManager.unregisterWarden(wardenId)
                }
                return@runTimer
            }
            if (warden.health <= 0.0) return@runTimer

            if (digCooldownTicks > 0) digCooldownTicks -= 20
            if (extendedBoomCooldownTicks > 0) extendedBoomCooldownTicks -= 20

            warden.getLocation(scratchWardenLoc)
            if (warden.world == arenaCenter.world &&
                scratchWardenLoc.distanceSquared(arenaCenter) > config.maxCombatDistanceSquared
            ) {
                warden.teleport(arenaCenter)
                warden.getLocation(scratchWardenLoc)
            }

            // Wait for vanilla sniffing / investigation to reach >= 80 anger on a PLAYER before engaging boss AI
            if (!hasEngagedTarget) {
                if (warden.pose == Pose.EMERGING || warden.pose == Pose.DIGGING) return@runTimer

                val angryAtPlayer = warden.target is Player ||
                        (warden.angerLevel == Warden.AngerLevel.ANGRY &&
                                world.players.any { isValidCombatTarget(it) && warden.getAnger(it) >= 80 })

                if (angryAtPlayer) {
                    markTargetEngaged()
                } else {
                    return@runTimer
                }
            }

            // Once a player has engaged the boss fight, maintain combat anger toward nearby players
            val followSq = config.followRange * config.followRange
            val minAnger = if (currentPhase == 3) 150 else 90
            for (player in world.players) {
                if (!isValidCombatTarget(player)) continue
                player.getLocation(scratchPlayerLoc)
                if (scratchPlayerLoc.distanceSquared(scratchWardenLoc) <= followSq) {
                    if (warden.getAnger(player) < minAnger) {
                        warden.setAnger(player, minAnger)
                    }
                }
            }

            if (isBusyWithSpecialAction() || warden.pose == Pose.ROARING) return@runTimer

            val target = resolvePrimaryTarget() ?: return@runTimer
            warden.target = target
            val tLoc = target.location
            val distSq = scratchWardenLoc.distanceSquared(tLoc)
            val maxBoomRange = 15.0 + config.sonicBoomExtraRange // 25.0 blocks
            val maxBoomRangeSq = maxBoomRange * maxBoomRange

            if (distSq >= 225.0 && distSq <= maxBoomRangeSq && extendedBoomCooldownTicks <= 0) {
                extendedBoomCooldownTicks = 100 // 5s cooldown
                triggerExtendedSonicBoomWindup(target)
                return@runTimer
            }

            val outOfBoomRange = distSq > maxBoomRangeSq || (abs(tLoc.y - scratchWardenLoc.y) > 6.0 && !warden.hasLineOfSight(target))
            if (outOfBoomRange && distSq > 25.0 && (System.currentTimeMillis() - lastCombatTimestamp) > 10000L) {
                val path = warden.pathfinder.findPath(tLoc)
                if (path == null) {
                    unreachableTicks += 20
                    if (unreachableTicks >= 60 && digCooldownTicks <= 0) {
                        unreachableTicks = 0
                        digCooldownTicks = 240 // 12s cooldown
                        performDigTeleportTo(target)
                    }
                } else {
                    unreachableTicks = 0
                }
            } else {
                unreachableTicks = 0
            }
        }

        // Phase 1+: Tendril Snare every 15s (300 ticks) — only once a player is engaged & not roaring
        runTimer(config.tendrilIntervalTicks, config.tendrilIntervalTicks) {
            if (isCleanedUp || !hasEngagedTarget || !ensureLiveWarden() || isBusyWithSpecialAction() || warden.pose == Pose.ROARING) {
                return@runTimer
            }
            val target = resolvePrimaryTarget() ?: return@runTimer
            spawnTendrilSnare(target)
        }

        // Phase 2+: Vibration Beacon every 30 ticks
        runTimer(config.vibrationBeaconIntervalTicks, config.vibrationBeaconIntervalTicks) {
            if (isCleanedUp || !ensureLiveWarden() || currentPhase < 2 || isDying) return@runTimer
            tickVibrationBeacons()
        }

        // Phase 2+: Periodic Sculk Parasite Ambush every 12s (240 ticks) if fewer than 4 parasites are alive
        runTimer(240L, 240L) {
            if (isCleanedUp || !ensureLiveWarden() || currentPhase < 2 || isBusyWithSpecialAction()) return@runTimer
            warden.getLocation(scratchWardenLoc)
            val activeParasites = scratchWardenLoc.getNearbyEntitiesByType(Silverfish::class.java, 32.0)
                .count { it.isValid && it.health > 0.0 && it.persistentDataContainer.has(MobKeys.WARDEN_PARASITE, PersistentDataType.BYTE) }
            if (activeParasites < 4) {
                val target = resolvePrimaryTarget() ?: return@runTimer
                spawnSculkParasites(target.location)
            }
        }

        // Phase 2+: Seismic Echo (Particle Jump-Rope) every 20s (400 ticks)
        runTimer(config.seismicEchoIntervalTicks, config.seismicEchoIntervalTicks) {
            if (isCleanedUp || !ensureLiveWarden() || currentPhase < 2 || isBusyWithSpecialAction()) return@runTimer
            triggerSeismicEcho()
        }

        // Phase 3: Heartbeat Parry every 18s (360 ticks)
        runTimer(config.parryIntervalTicks, config.parryIntervalTicks) {
            if (isCleanedUp || !ensureLiveWarden() || currentPhase < 3 || isBusyWithSpecialAction()) return@runTimer
            triggerHeartbeatParry()
        }
    }

    // ========================================================================
    // DIG TELEPORT & EXTENDED SONIC BOOM (+10 BLOCKS + O(N) RAY SEGMENT)
    // ========================================================================

    private fun performDigTeleportTo(target: LivingEntity) {
        if (isDiggingTeleport || isDying) return
        isDiggingTeleport = true

        val origin = warden.location.clone()
        val sculkData = Material.SCULK.createBlockData()
        world.playSound(origin, Sound.ENTITY_WARDEN_DIG, SoundCategory.HOSTILE, 4f, 1f)

        var digTick = 0
        var digParticleTask: BukkitTask? = null
        digParticleTask = runTimer(1L, 2L) {
            digTick += 2
            if (!ensureLiveWarden() || isDying || digTick >= 30) {
                cancelTask(digParticleTask)
                return@runTimer
            }
            warden.getLocation(scratchWardenLoc)
            world.spawnParticle(Particle.BLOCK, scratchWardenLoc, 25, 0.6, 0.2, 0.6, sculkData)
            scratchWardenLoc.y += 0.5
            world.spawnParticle(Particle.SCULK_SOUL, scratchWardenLoc, 6, 0.4, 0.3, 0.4, 0.02)
        }

        runLater(30L) {
            try {
                if (!ensureLiveWarden() || isDying) return@runLater
                val dest = findSafeSpotBeside(target.location)
                arenaCenter = dest.clone()
                warden.teleport(dest)
                warden.pose = Pose.STANDING
                warden.setAI(true)
                warden.target = target
                warden.increaseAnger(target, 120)

                world.playSound(dest, Sound.ENTITY_WARDEN_EMERGE, SoundCategory.HOSTILE, 4f, 1f)
                world.spawnParticle(Particle.BLOCK, dest, 45, 0.8, 0.3, 0.8, sculkData)
                world.spawnParticle(Particle.SCULK_CHARGE_POP, dest.clone().add(0.0, 0.6, 0.0), 25, 0.6, 0.4, 0.6, 0.04)
                lastCombatTimestamp = System.currentTimeMillis()
            } finally {
                isDiggingTeleport = false
            }
        }
    }

    private fun triggerExtendedSonicBoomWindup(target: LivingEntity) {
        world.playSound(warden.location, Sound.ENTITY_WARDEN_SONIC_CHARGE, SoundCategory.HOSTILE, 3f, 1f)
        runLater(34L) {
            if (!ensureLiveWarden() || isBusyWithSpecialAction()) return@runLater
            world.playSound(warden.location, Sound.ENTITY_WARDEN_SONIC_BOOM, SoundCategory.HOSTILE, 3f, 1f)
            fireExtendedSonicBoomRay(target.eyeLocation, includePrimaryTargetDamage = true)
        }
    }

    fun fireExtendedSonicBoomRay(targetLocation: Location, includePrimaryTargetDamage: Boolean) {
        if (isFiringExtendedBoom || isDying) return
        isFiringExtendedBoom = true

        try {
            lastCombatTimestamp = System.currentTimeMillis()
            warden.getLocation(scratchWardenLoc)
            val ax = scratchWardenLoc.x
            val ay = scratchWardenLoc.y + 1.6
            val az = scratchWardenLoc.z

            val dx = targetLocation.x - ax
            val dy = targetLocation.y - ay
            val dz = targetLocation.z - az
            val lenSq = dx * dx + dy * dy + dz * dz
            if (lenSq < 1e-4) return
            val invLen = 1.0 / sqrt(lenSq)
            val dirX = dx * invLen
            val dirY = dy * invLen
            val dirZ = dz * invLen

            val totalLength = 15.0 + config.sonicBoomExtraRange
            val bx = ax + dirX * totalLength
            val by = ay + dirY * totalLength
            val bz = az + dirZ * totalLength

            scratchLoc.world = world
            val steps = totalLength.toInt()
            for (i in 1..steps) {
                if (i > 15 || includePrimaryTargetDamage) {
                    scratchLoc.set(ax + dirX * i, ay + dirY * i, az + dirZ * i)
                    world.spawnParticle(Particle.SONIC_BOOM, scratchLoc, 1, 0.0, 0.0, 0.0, 0.0)
                }
            }

            val sonicSource = DamageSource.builder(DamageType.SONIC_BOOM)
                .withCausingEntity(warden)
                .withDirectEntity(warden)
                .build()

            val horizSq = dirX * dirX + dirZ * dirZ
            val flatPush = if (horizSq > 1e-4) {
                val invH = 1.0 / sqrt(horizSq)
                Vector(dirX * invH * 1.1, 0.4, dirZ * invH * 1.1)
            } else {
                Vector(0.0, 0.4, 0.0)
            }

            scratchLoc.set(ax, ay, az)
            val currentTarget = warden.target
            for (entity in scratchLoc.getNearbyLivingEntities(totalLength + 2.0)) {
                if (entity.uniqueId == wardenId) continue
                if (entity.persistentDataContainer.has(MobKeys.WARDEN_PARASITE, PersistentDataType.BYTE)) continue

                entity.getLocation(scratchPlayerLoc)
                val ex = scratchPlayerLoc.x
                val ey = scratchPlayerLoc.y
                val ez = scratchPlayerLoc.z
                val segDistSq = min(
                    pointToSegmentDistanceSquared(ex, ey + entity.height * 0.5, ez, ax, ay, az, bx, by, bz),
                    pointToSegmentDistanceSquared(ex, ey, ez, ax, ay, az, bx, by, bz)
                )
                if (segDistSq > 2.56) continue

                val projDist = (ex - ax) * dirX + ((ey + entity.height * 0.5) - ay) * dirY + (ez - az) * dirZ
                if (!includePrimaryTargetDamage && entity == currentTarget && projDist <= 15.0) continue

                entity.damage(10.0, sonicSource)
                entity.velocity = flatPush.clone()
            }
        } finally {
            isFiringExtendedBoom = false
        }
    }

    // ========================================================================
    // PHASE TRANSITIONS
    // ========================================================================

    fun checkPhaseTransitions() {
        if (isDying) return
        val hp = warden.health
        if (currentPhase == 1 && hp <= config.phase2Threshold) {
            enterPhase2()
        } else if (currentPhase < 3 && hp <= config.phase3Threshold) {
            if (currentPhase < 2) enterPhase2()
            enterPhase3()
        }
    }

    private fun enterPhase2() {
        markTargetEngaged()
        currentPhase = 2
        isTransitionInvulnerable = true
        warden.setAI(false)
        warden.pose = Pose.ROARING

        plugin.bossBarManager.updateBarAppearance(
            warden,
            titleMiniMessage = config.bossBar.phase2Title,
            color = config.bossBar.phase2Color
        )

        warden.getLocation(scratchWardenLoc)
        world.playSound(scratchWardenLoc, Sound.ENTITY_WARDEN_ROAR, SoundCategory.HOSTILE, 5f, 1f)
        val darknessRadiusSq = config.darknessRadius * config.darknessRadius
        for (player in world.players) {
            player.getLocation(scratchPlayerLoc)
            if (scratchPlayerLoc.distanceSquared(scratchWardenLoc) <= darknessRadiusSq) {
                player.addPotionEffect(PotionEffect(PotionEffectType.DARKNESS, 200, 0, false, false, true))
            }
        }

        resolvePrimaryTarget()?.let { spawnSculkParasites(it.location) }

        runLater(config.transitionInvulnTicks) {
            isTransitionInvulnerable = false
            if (ensureLiveWarden() && warden.health > 0.0 && !isDying && !isStunned && !isParryCharging) {
                warden.pose = Pose.STANDING
                warden.setAI(true)
            }
        }
    }

    private fun enterPhase3() {
        markTargetEngaged()
        currentPhase = 3
        isVulnerable = true
        warden.getAttribute(Attribute.MOVEMENT_SPEED)?.baseValue = config.phase3MovementSpeed

        plugin.bossBarManager.updateBarAppearance(
            warden,
            titleMiniMessage = config.bossBar.enragedTitle,
            color = config.bossBar.enragedColor
        )

        world.playSound(warden.location, Sound.ENTITY_WARDEN_ROAR, SoundCategory.HOSTILE, 5f, 0.7f)
        world.spawnParticle(Particle.SCULK_SOUL, warden.location.add(0.0, 1.5, 0.0), 100, 1.0, 1.0, 1.0, 0.1)
    }

    // ========================================================================
    // PHASE 1: TENDRIL SNARE (SAFE JUMP_STRENGTH LOCK)
    // ========================================================================

    private fun spawnTendrilSnare(target: LivingEntity) {
        val startLoc = warden.location.clone()
        val flatDir = target.location.toVector().subtract(startLoc.toVector()).setY(0.0)
        if (flatDir.lengthSquared() < 1e-4) return
        flatDir.normalize()

        val blockData = config.tendrilMaterial.createBlockData()
        world.playSound(startLoc, Sound.BLOCK_SCULK_SPREAD, SoundCategory.HOSTILE, 2.5f, 0.8f)

        var step = 1
        var snareTask: BukkitTask? = null
        snareTask = runTimer(1L, 1L) {
            if (!ensureLiveWarden() || isDying || step > 22) {
                cancelTask(snareTask)
                return@runTimer
            }

            val point = startLoc.clone().add(flatDir.clone().multiply(step.toDouble()))
            point.y = findGroundY(point)

            val display = world.spawn(point, BlockDisplay::class.java, CreatureSpawnEvent.SpawnReason.CUSTOM) { bd ->
                bd.persistentDataContainer.set(MobKeys.WARDEN_TEMP_ENTITY, PersistentDataType.BYTE, 1)
                bd.block = blockData
                bd.transformation = Transformation(
                    Vector3f(-0.5f, 0f, -0.5f),
                    AxisAngle4f(0f, 0f, 1f, 0f),
                    Vector3f(1f, 1.3f, 1f),
                    AxisAngle4f(0f, 0f, 1f, 0f)
                )
            }
            val displayId = display.uniqueId
            tempEntityIds.add(displayId)

            world.playSound(point, Sound.BLOCK_SCULK_PLACE, SoundCategory.BLOCKS, 1.2f, 1.2f)
            world.spawnParticle(Particle.SCULK_CHARGE_POP, point.clone().add(0.0, 0.5, 0.0), 6, 0.2, 0.2, 0.2, 0.02)

            for (player in world.players) {
                if (!isValidCombatTarget(player)) continue
                player.getLocation(scratchPlayerLoc)
                if (scratchPlayerLoc.distanceSquared(point) <= 1.96) {
                    player.addPotionEffect(
                        PotionEffect(PotionEffectType.SLOWNESS, config.snareDurationTicks, 9, false, true, true)
                    )
                    applyJumpLock(player, config.snareDurationTicks)
                    world.playSound(scratchPlayerLoc, Sound.BLOCK_SCULK_SHRIEKER_SHRIEK, SoundCategory.HOSTILE, 1.2f, 1.5f)
                }
            }

            runLater(25L) {
                tempEntityIds.remove(displayId)
                if (display.isValid) display.remove()
            }
            step++
        }
    }

    private fun applyJumpLock(player: Player, durationTicks: Int) {
        val playerId = player.uniqueId
        val jumpAttr = player.getAttribute(Attribute.JUMP_STRENGTH) ?: return
        jumpAttr.getModifier(snareJumpLockKey)?.let { jumpAttr.removeModifier(it) }
        jumpAttr.addModifier(
            AttributeModifier(snareJumpLockKey, -1.0, AttributeModifier.Operation.MULTIPLY_SCALAR_1)
        )
        jumpLockedPlayers.add(playerId)
        player.velocity = Vector(0.0, player.velocity.y.coerceAtMost(0.0), 0.0)

        Bukkit.getScheduler().runTaskLater(plugin, Runnable {
            jumpLockedPlayers.remove(playerId)
            val livePlayer = Bukkit.getPlayer(playerId) ?: return@Runnable
            livePlayer.getAttribute(Attribute.JUMP_STRENGTH)?.let { attr ->
                attr.getModifier(snareJumpLockKey)?.let { attr.removeModifier(it) }
            }
        }, durationTicks.toLong())
    }

    private fun clearAllJumpLocks() {
        for (playerId in jumpLockedPlayers) {
            Bukkit.getPlayer(playerId)?.getAttribute(Attribute.JUMP_STRENGTH)?.let { attr ->
                attr.getModifier(snareJumpLockKey)?.let { attr.removeModifier(it) }
            }
        }
        jumpLockedPlayers.clear()
        Bukkit.getOnlinePlayers().forEach { player ->
            val jumpAttr = player.getAttribute(Attribute.JUMP_STRENGTH) ?: return@forEach
            jumpAttr.getModifier(snareJumpLockKey)?.let { jumpAttr.removeModifier(it) }
        }
    }

    // ========================================================================
    // PHASE 2: SCULK PARASITES, VIBRATION BEACON & SEISMIC ECHO
    // ========================================================================

    fun spawnSculkParasites(location: Location) {
        if (currentPhase < 2 || !ensureLiveWarden() || isDying) return
        val nearestTarget = resolvePrimaryTarget()
        val spawnLoc = location.clone().add(0.0, 0.2, 0.0)
        repeat(2) {
            val sf = world.spawn(spawnLoc, Silverfish::class.java, CreatureSpawnEvent.SpawnReason.CUSTOM) { s ->
                s.persistentDataContainer.set(MobKeys.WARDEN_PARASITE, PersistentDataType.BYTE, 1)
                s.persistentDataContainer.set(MobKeys.WARDEN_TEMP_ENTITY, PersistentDataType.BYTE, 1)
                s.customName(config.parasiteName.mm())
                s.isCustomNameVisible = true
                s.isGlowing = true
                s.addPotionEffect(PotionEffect(PotionEffectType.SPEED, PotionEffect.INFINITE_DURATION, 1, false, false))
                wardenTeam?.addEntity(s)
                if (nearestTarget != null) {
                    s.target = nearestTarget
                }
            }
            tempEntityIds.add(sf.uniqueId)
        }
        world.playSound(location, Sound.BLOCK_SCULK_CATALYST_BLOOM, SoundCategory.HOSTILE, 2.0f, 1.2f)
        world.spawnParticle(Particle.SCULK_CHARGE_POP, location.clone().add(0.0, 0.4, 0.0), 20, 0.4, 0.2, 0.4, 0.03)
    }

    private fun tickVibrationBeacons() {
        warden.getLocation(scratchWardenLoc)
        val followSq = config.followRange * config.followRange
        var nearestPlayer: Player? = null
        var bestDistSq = followSq

        for (p in world.players) {
            if (!isValidCombatTarget(p)) continue
            p.getLocation(scratchPlayerLoc)
            val dSq = scratchPlayerLoc.distanceSquared(scratchWardenLoc)
            if (dSq <= bestDistSq) {
                bestDistSq = dSq
                nearestPlayer = p
            }
        }
        val targetPlayer = nearestPlayer ?: return

        val parasites = scratchWardenLoc.getNearbyEntitiesByType(Silverfish::class.java, config.vibrationBeaconRadius)
            .filter { it.isValid && it.health > 0.0 && it.persistentDataContainer.has(MobKeys.WARDEN_PARASITE, PersistentDataType.BYTE) }

        if (parasites.isEmpty()) return

        val vibrationData = Vibration(Vibration.Destination.EntityDestination(warden), 20)
        for (silverfish in parasites) {
            warden.increaseAnger(targetPlayer, 30)
            silverfish.getLocation(scratchLoc)
            scratchLoc.y += 0.3
            world.spawnParticle(
                Particle.VIBRATION,
                scratchLoc,
                1, 0.0, 0.0, 0.0, 0.0,
                vibrationData
            )
        }
    }

    private fun triggerSeismicEcho() {
        val origin = warden.location.clone()
        origin.y = findGroundY(origin)
        world.playSound(origin, Sound.ENTITY_WARDEN_STEP, SoundCategory.HOSTILE, 4f, 0.5f)
        world.playSound(origin, Sound.BLOCK_SCULK_CATALYST_BLOOM, SoundCategory.HOSTILE, 4f, 0.6f)

        for (wave in 0 until 3) {
            runLater(wave * 40L) {
                if (!ensureLiveWarden() || warden.health <= 0.0 || isDying) return@runLater
                expandSeismicRing(warden.location.clone())
            }
        }
    }

    private fun expandSeismicRing(origin: Location) {
        world.playSound(origin, Sound.BLOCK_SCULK_SHRIEKER_SHRIEK, SoundCategory.HOSTILE, 2f, 0.7f)
        val hitPlayersThisWave = HashSet<UUID>()
        val dmgSource = DamageSource.builder(DamageType.MOB_ATTACK)
            .withCausingEntity(warden)
            .withDirectEntity(warden)
            .build()
        val ox = origin.x
        val oy = origin.y + 0.2
        val oz = origin.z

        var tick = 0
        var ringTask: BukkitTask? = null
        ringTask = runTimer(1L, 1L) {
            tick++
            if (!ensureLiveWarden() || isDying || tick > 20) {
                cancelTask(ringTask)
                return@runTimer
            }

            val radius = 1.0 + (tick - 1) * (15.0 / 19.0)
            val points = (radius * 8).toInt().coerceAtLeast(16)
            scratchLoc.world = world

            for (i in 0 until points) {
                val angle = 2.0 * PI * i / points
                scratchLoc.set(ox + cos(angle) * radius, oy, oz + sin(angle) * radius)
                world.spawnParticle(Particle.SCULK_CHARGE_POP, scratchLoc, 1, 0.0, 0.0, 0.0, 0.0)
            }

            for (player in world.players) {
                if (!isValidCombatTarget(player) || player.uniqueId in hitPlayersThisWave) continue
                player.getLocation(scratchPlayerLoc)
                val dx = scratchPlayerLoc.x - ox
                val dz = scratchPlayerLoc.z - oz
                val horizDist = sqrt(dx * dx + dz * dz)
                val vertDist = abs(scratchPlayerLoc.y - origin.y)

                if (abs(horizDist - radius) <= 0.8 && vertDist <= 1.5 && player.velocity.y <= 0.0) {
                    hitPlayersThisWave.add(player.uniqueId)
                    player.damage(config.seismicEchoDamage, dmgSource)

                    val kb = Vector(dx, 0.0, dz)
                    if (kb.lengthSquared() > 1e-4) kb.normalize()
                    player.velocity = kb.multiply(1.1).setY(0.45)
                }
            }
        }
    }

    // ========================================================================
    // PHASE 3: HEARTBEAT PARRY (COUNTER & PUNISHMENT)
    // ========================================================================

    private fun triggerHeartbeatParry() {
        isParryCharging = true
        parryWindow = false
        warden.setAI(false)

        var tick = 0
        parryTask = runTimer(1L, 1L) {
            tick++
            if (!ensureLiveWarden() || warden.health <= 0.0 || isDying) {
                parryWindow = false
                isParryCharging = false
                cancelTask(parryTask)
                parryTask = null
                return@runTimer
            }

            if (tick == 20 || tick == 40 || tick == 60) {
                val pitch = when (tick) {
                    20 -> 0.8f
                    40 -> 1.3f
                    else -> 1.8f
                }
                warden.getLocation(scratchWardenLoc)
                world.playSound(scratchWardenLoc, Sound.ENTITY_WARDEN_HEARTBEAT, SoundCategory.HOSTILE, 4f, pitch)
                scratchWardenLoc.y += 1.5
                spawnChestFlameRing(scratchWardenLoc, 1.4)
            }

            parryWindow = tick in 50..65

            if (tick > 65) {
                parryWindow = false
                isParryCharging = false
                cancelTask(parryTask)
                parryTask = null
                warden.setAI(true)
                triggerParryPunishment()
            }
        }
    }

    fun triggerParryCounter(attacker: Player?) {
        if (isDying) return
        parryWindow = false
        isParryCharging = false
        cancelTask(parryTask)
        parryTask = null

        val counterDamage = config.maxHealth * config.parryCounterDamagePercent
        if (warden.health - counterDamage <= 0.0) {
            triggerFinalBreathDeath(attacker)
            return
        }

        warden.health = (warden.health - counterDamage).coerceAtLeast(1.0)

        isStunned = true
        warden.setAI(false)
        warden.pose = Pose.ROARING

        world.playSound(warden.location, Sound.BLOCK_ANVIL_LAND, SoundCategory.HOSTILE, 3f, 1.6f)
        world.playSound(warden.location, Sound.ENTITY_WARDEN_HURT, SoundCategory.HOSTILE, 4f, 0.6f)
        world.spawnParticle(Particle.SOUL_FIRE_FLAME, warden.location.add(0.0, 1.5, 0.0), 80, 0.8, 0.8, 0.8, 0.15)
        world.spawnParticle(Particle.FLASH, warden.location.add(0.0, 1.5, 0.0), 2, 0.0, 0.0, 0.0, 0.0, darkSculkBlue)

        attacker?.sendActionBar("<bold><aqua>⚡ PARRIED! Warden Stunned! ⚡</aqua></bold>".mm())

        runLater(config.parryStunTicks) {
            isStunned = false
            if (ensureLiveWarden() && warden.health > 0.0 && !isDying) {
                warden.pose = Pose.STANDING
                warden.setAI(true)
            }
        }
    }

    private fun triggerParryPunishment() {
        val chestLoc = warden.location.clone().add(0.0, 1.5, 0.0)
        world.playSound(chestLoc, Sound.ENTITY_WARDEN_SONIC_BOOM, SoundCategory.HOSTILE, 5f, 0.8f)
        world.spawnParticle(Particle.SONIC_BOOM, chestLoc, 12, 2.0, 1.5, 2.0, 0.0)

        val punishSource = DamageSource.builder(DamageType.SONIC_BOOM)
            .withCausingEntity(warden)
            .withDirectEntity(warden)
            .build()

        warden.getLocation(scratchWardenLoc)
        for (player in world.players) {
            if (!isValidCombatTarget(player)) continue
            player.getLocation(scratchPlayerLoc)
            if (scratchPlayerLoc.distanceSquared(scratchWardenLoc) <= 1024.0 && warden.hasLineOfSight(player)) {
                world.spawnParticle(Particle.SONIC_BOOM, player.eyeLocation, 2, 0.2, 0.2, 0.2, 0.0)
                player.damage(config.parryPunishDamage, punishSource)
            }
        }
    }

    // ========================================================================
    // FINAL BREATH ROAR & SOUL EXPLOSION DEATH SEQUENCE
    // ========================================================================

    fun triggerFinalBreathDeath(killer: Player?) {
        if (isDying) return
        isDying = true

        ensureLiveWarden()
        cancelAllTasks()
        clearAllJumpLocks()
        plugin.bossBarManager.unregisterById(wardenId)
        purgeTempEntities()

        val participants = HashSet<Player>()
        killer?.let { participants.add(it) }
        summonerId?.let { id -> Bukkit.getPlayer(id)?.let { participants.add(it) } }
        warden.getLocation(scratchWardenLoc)
        val followSq = config.followRange * config.followRange
        for (p in world.players) {
            p.getLocation(scratchPlayerLoc)
            if (scratchPlayerLoc.distanceSquared(scratchWardenLoc) <= followSq) {
                participants.add(p)
            }
        }
        participants.forEach {
            plugin.wardenManager.applyGracePeriod(it)
            BossKillTracker.recordBossKill(it, "the_warden")
            plugin.travellerManager.deferNaturalBossesForThreeDays(it)
        }

        warden.clearActivePotionEffects()
        warden.health = 1.0
        warden.setAI(false)
        warden.setInvulnerable(true)
        warden.isSilent = true
        warden.velocity = Vector(0.0, 0.0, 0.0)
        warden.pose = Pose.ROARING

        var lastChestLoc = warden.location.clone().add(0.0, 1.5, 0.0)

        world.playSound(lastChestLoc, Sound.ENTITY_WARDEN_ROAR, SoundCategory.HOSTILE, 5.0f, 0.5f)
        world.playSound(lastChestLoc, Sound.ENTITY_WARDEN_DEATH, SoundCategory.HOSTILE, 5.0f, 0.6f)
        world.playSound(lastChestLoc, Sound.BLOCK_SCULK_SHRIEKER_SHRIEK, SoundCategory.HOSTILE, 4.0f, 0.5f)

        var tick = 0
        var buildupTask: BukkitTask? = null
        buildupTask = runTimer(1L, 1L) {
            tick++
            if (!ensureLiveWarden() || tick >= 60) {
                cancelTask(buildupTask)
                if (warden.isValid) {
                    lastChestLoc = warden.location.clone().add(0.0, 1.5, 0.0)
                }
                detonateSoulExplosion(lastChestLoc)
                return@runTimer
            }

            warden.pose = Pose.ROARING
            warden.getLocation(scratchWardenLoc)
            val cx = scratchWardenLoc.x
            val cy = scratchWardenLoc.y + 1.5
            val cz = scratchWardenLoc.z
            lastChestLoc.set(cx, cy, cz)

            when (tick) {
                10 -> world.playSound(lastChestLoc, Sound.ENTITY_WARDEN_HEARTBEAT, SoundCategory.HOSTILE, 4f, 0.6f)
                25 -> world.playSound(lastChestLoc, Sound.ENTITY_WARDEN_HEARTBEAT, SoundCategory.HOSTILE, 4f, 0.9f)
                38 -> world.playSound(lastChestLoc, Sound.ENTITY_WARDEN_HEARTBEAT, SoundCategory.HOSTILE, 4f, 1.3f)
                48 -> world.playSound(lastChestLoc, Sound.ENTITY_WARDEN_HEARTBEAT, SoundCategory.HOSTILE, 4f, 1.7f)
                55 -> world.playSound(lastChestLoc, Sound.ENTITY_WARDEN_HEARTBEAT, SoundCategory.HOSTILE, 5f, 2.0f)
            }

            val angle1 = tick * 0.45
            val angle2 = angle1 + PI
            val spiralRadius = 0.4 + (tick / 60.0) * 1.4
            val yLift = (tick / 60.0) * 0.8

            scratchLoc.world = world
            scratchLoc.set(cx + cos(angle1) * spiralRadius, cy + yLift, cz + sin(angle1) * spiralRadius)
            world.spawnParticle(Particle.SCULK_SOUL, scratchLoc, 3, 0.15, 0.15, 0.15, 0.04)

            scratchLoc.set(cx + cos(angle2) * spiralRadius, cy + yLift, cz + sin(angle2) * spiralRadius)
            world.spawnParticle(Particle.SOUL, scratchLoc, 3, 0.15, 0.15, 0.15, 0.04)

            world.spawnParticle(Particle.SOUL_FIRE_FLAME, lastChestLoc, 4, 0.4, 0.5, 0.4, 0.05)
            world.spawnParticle(Particle.DUST_COLOR_TRANSITION, lastChestLoc, 5, 0.5, 0.6, 0.5, 0.0, soulCyanTransition)

            if (tick % 4 == 0) {
                world.playSound(lastChestLoc, Sound.PARTICLE_SOUL_ESCAPE, SoundCategory.HOSTILE, 3.0f, 0.6f + (tick / 60.0f))
            }
        }
    }

    private fun detonateSoulExplosion(chestLoc: Location) {
        try {
            val targetWorld = chestLoc.world ?: world
            targetWorld.playSound(chestLoc, Sound.ENTITY_WARDEN_SONIC_BOOM, SoundCategory.HOSTILE, 5.0f, 0.6f)
            targetWorld.playSound(chestLoc, Sound.ENTITY_GENERIC_EXPLODE, SoundCategory.HOSTILE, 4.0f, 0.7f)
            targetWorld.playSound(chestLoc, Sound.BLOCK_SCULK_CATALYST_BLOOM, SoundCategory.HOSTILE, 5.0f, 0.5f)
            targetWorld.playSound(chestLoc, Sound.PARTICLE_SOUL_ESCAPE, SoundCategory.HOSTILE, 6.0f, 0.5f)
            targetWorld.playSound(chestLoc, Sound.PARTICLE_SOUL_ESCAPE, SoundCategory.HOSTILE, 6.0f, 1.2f)

            targetWorld.spawnParticle(Particle.FLASH, chestLoc, 3, 0.0, 0.0, 0.0, 0.0, darkSculkBlue)
            targetWorld.spawnParticle(Particle.SONIC_BOOM, chestLoc, 8, 1.5, 1.5, 1.5, 0.0)
            targetWorld.spawnParticle(Particle.SOUL_FIRE_FLAME, chestLoc, 150, 1.2, 1.2, 1.2, 0.25)
            targetWorld.spawnParticle(Particle.SCULK_CHARGE_POP, chestLoc, 120, 2.0, 1.5, 2.0, 0.15)
            targetWorld.spawnParticle(Particle.DUST_COLOR_TRANSITION, chestLoc, 180, 2.2, 2.0, 2.2, 0.1, soulCyanTransition)

            val goldenAngle = PI * (3.0 - sqrt(5.0))
            val soulCount = 160
            for (i in 0 until soulCount) {
                val y = 1.0 - (i / (soulCount - 1).toDouble()) * 2.0
                val radiusAtY = sqrt(1.0 - y * y)
                val theta = goldenAngle * i
                val vx = cos(theta) * radiusAtY
                val vz = sin(theta) * radiusAtY
                val speed = Random.nextDouble(0.25, 0.65)

                targetWorld.spawnParticle(Particle.SCULK_SOUL, chestLoc, 0, vx, y, vz, speed)
                if (i % 2 == 0) {
                    targetWorld.spawnParticle(Particle.SOUL, chestLoc, 0, vx, y, vz, speed * 0.85)
                }
            }

            val drops = listOf(
                ItemStack(Material.SCULK_CATALYST, 1),
                ItemStack(Material.RECOVERY_COMPASS, 1),
                ItemStack(Material.ECHO_SHARD, 2)
            )
            drops.forEach { stack ->
                targetWorld.dropItemNaturally(chestLoc, stack) { item ->
                    item.isGlowing = true
                    MobDropProtectionListener.protectDrop(item)
                    item.velocity = item.velocity.add(Vector(0.0, 0.25, 0.0))
                }
            }

            ExperienceUtil.spawnLevelOrbs(chestLoc, config.expLevelsDropped, orbCount = 20)
        } finally {
            forceCleanup(killWarden = true)
            plugin.wardenManager.activeFights.remove(wardenId)
        }
    }

    // ========================================================================
    // CLEANUP & HELPERS
    // ========================================================================

    fun onDeath() {
        forceCleanup(killWarden = false)
    }

    fun forceCleanup(killWarden: Boolean) {
        isCleanedUp = true
        cancelAllTasks()
        clearAllJumpLocks()
        plugin.bossBarManager.unregisterById(wardenId)
        wardenTeam?.unregister()
        wardenTeam = null
        purgeTempEntities()

        if (killWarden) {
            if (warden.isValid) {
                warden.remove()
            } else {
                (Bukkit.getEntity(wardenId) as? Warden)?.remove()
            }
        }
    }

    private fun purgeTempEntities() {
        for (id in tempEntityIds) {
            Bukkit.getEntity(id)?.remove()
        }
        tempEntityIds.clear()
    }

    private fun spawnChestFlameRing(center: Location, radius: Double) {
        scratchLoc.world = world
        val cx = center.x
        val cy = center.y
        val cz = center.z
        for (i in 0 until 24) {
            val angle = 2.0 * PI * i / 24
            scratchLoc.set(cx + cos(angle) * radius, cy, cz + sin(angle) * radius)
            world.spawnParticle(Particle.SOUL_FIRE_FLAME, scratchLoc, 2, 0.05, 0.05, 0.05, 0.01)
        }
    }

    private fun pointToSegmentDistanceSquared(
        px: Double, py: Double, pz: Double,
        ax: Double, ay: Double, az: Double,
        bx: Double, by: Double, bz: Double
    ): Double {
        val abX = bx - ax
        val abY = by - ay
        val abZ = bz - az
        val abLenSq = abX * abX + abY * abY + abZ * abZ
        if (abLenSq < 1e-6) {
            val dx = px - ax
            val dy = py - ay
            val dz = pz - az
            return dx * dx + dy * dy + dz * dz
        }
        val apX = px - ax
        val apY = py - ay
        val apZ = pz - az
        val t = ((apX * abX + apY * abY + apZ * abZ) / abLenSq).coerceIn(0.0, 1.0)
        val dx = px - (ax + abX * t)
        val dy = py - (ay + abY * t)
        val dz = pz - (az + abZ * t)
        return dx * dx + dy * dy + dz * dz
    }

    private fun resolvePrimaryTarget(): LivingEntity? {
        val currentTarget = warden.target
        if (currentTarget is LivingEntity && currentTarget.isValid && !currentTarget.isDead) {
            if (currentTarget !is Player || isValidCombatTarget(currentTarget)) return currentTarget
        }
        if (!hasEngagedTarget) return null

        warden.getLocation(scratchWardenLoc)
        val followSq = config.followRange * config.followRange
        var nearest: Player? = null
        var bestDistSq = followSq

        for (p in world.players) {
            if (!isValidCombatTarget(p)) continue
            p.getLocation(scratchPlayerLoc)
            val dSq = scratchPlayerLoc.distanceSquared(scratchWardenLoc)
            if (dSq <= bestDistSq) {
                bestDistSq = dSq
                nearest = p
            }
        }
        return nearest
    }

    private fun isValidCombatTarget(player: Player): Boolean {
        return !player.isDead && (player.gameMode == GameMode.SURVIVAL || player.gameMode == GameMode.ADVENTURE)
    }

    private fun isBusyWithSpecialAction(): Boolean {
        return isDying || isTransitionInvulnerable || isParryCharging || isStunned || isDiggingTeleport
    }

    private fun findSafeSpotBeside(targetLoc: Location): Location {
        val minY = world.minHeight + 1
        val maxY = world.maxHeight - 2
        val baseY = targetLoc.blockY.coerceIn(minY, maxY)
        val offsets = listOf(
            2.0 to 0.0, -2.0 to 0.0,
            0.0 to 2.0, 0.0 to -2.0,
            1.5 to 1.5, -1.5 to -1.5
        )
        for ((ox, oz) in offsets) {
            val bx = floor(targetLoc.x + ox).toInt()
            val bz = floor(targetLoc.z + oz).toInt()
            if (!world.isChunkLoaded(bx shr 4, bz shr 4)) continue

            val ground = world.getBlockAt(bx, baseY - 1, bz)
            val feet = world.getBlockAt(bx, baseY, bz)
            val head = world.getBlockAt(bx, baseY + 1, bz)
            if (ground.type.isSolid && feet.isPassable && head.isPassable) {
                val candidate = Location(world, targetLoc.x + ox, baseY.toDouble(), targetLoc.z + oz)
                val dir = targetLoc.toVector().subtract(candidate.toVector())
                if (dir.lengthSquared() > 1e-4) candidate.setDirection(dir)
                return candidate
            }
        }
        return targetLoc.clone()
    }

    private fun findGroundY(loc: Location): Double {
        val bx = loc.blockX
        val bz = loc.blockZ
        if (!world.isChunkLoaded(bx shr 4, bz shr 4)) return loc.y

        val baseY = loc.blockY
        val minY = world.minHeight
        val maxY = world.maxHeight - 2
        for (dy in 3 downTo -6) {
            val y = (baseY + dy).coerceIn(minY, maxY)
            val block = world.getBlockAt(bx, y, bz)
            val above = world.getBlockAt(bx, y + 1, bz)
            if (block.type.isSolid && above.isPassable) {
                return y + 1.0
            }
        }
        return loc.y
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
        parryTask?.cancel()
        parryTask = null
        tasks.toList().forEach { it.cancel() }
        tasks.clear()
    }
}