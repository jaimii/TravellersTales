package project.kompass.travellersTales.boss.herobrine

import net.kyori.adventure.bossbar.BossBar
import net.kyori.adventure.text.format.NamedTextColor
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.*
import org.bukkit.attribute.Attribute
import org.bukkit.block.Block
import org.bukkit.damage.DamageSource
import org.bukkit.damage.DamageType
import org.bukkit.enchantments.Enchantment
import org.bukkit.entity.*
import org.bukkit.event.entity.CreatureSpawnEvent
import org.bukkit.inventory.ItemStack
import org.bukkit.persistence.PersistentDataType
import org.bukkit.potion.PotionEffect
import org.bukkit.potion.PotionEffectType
import org.bukkit.scheduler.BukkitTask
import org.bukkit.scoreboard.Team
import org.bukkit.util.Vector
import project.kompass.travellersTales.TravellersTales
import project.kompass.travellersTales.boss.bar.BossBarSettings
import project.kompass.travellersTales.listener.MobDropProtectionListener
import project.kompass.travellersTales.registry.MobKeys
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

class ActiveHerobrineFight(
    private val plugin: TravellersTales,
    val world: World,
    val spawnOrigin: Location,
    var config: HerobrineConfig,
    val summonerId: UUID? = null
) {
    private data class KillerInfo(
        val displayName: String,
        val playerUuid: UUID?,
        val entityType: EntityType?
    )

    val tablistUuid: UUID = UUID.randomUUID()
    lateinit var mannequin: Mannequin
        private set
    lateinit var mannequinId: UUID
        private set

    private val tasks = HashSet<BukkitTask>()
    val activeSteves = mutableListOf<SteveMinionController>()
    private val lastGolemSwingTick = HashMap<UUID, Int>()
    private var cachedNearbyGolems: List<IronGolem> = emptyList()
    private var herobrineTeam: Team? = null
    private var steveTeam: Team? = null

    // Reusable scratch locations for hot loops
    private val scratchLoc = Location(null, 0.0, 0.0, 0.0)
    private val scratchMannequinLoc = Location(null, 0.0, 0.0, 0.0)
    private val scratchPlayerLoc = Location(null, 0.0, 0.0, 0.0)

    // Saved world state for Day/Night sky flickering without advancing day count
    private val savedFullTime: Long = world.fullTime
    private val wasAdvanceTime: Boolean = world.getGameRuleValue(GameRules.ADVANCE_TIME)

    // 3x3 Slam Settings
    private val slamRadius: Double = 1.8
    private val slamBlockHalfSize: Int = 1
    private val phase1SlamDamage: Double = 4.0
    private val phase2SlamDamage: Double = 8.0
    private val phase3SlamDamage: Double = 10.0

    // Fight State Machine
    var currentPhase: Int = 0
        private set
    var isFloatingInvulnerable: Boolean = false
        private set
    var isDyingAnimation: Boolean = false
        private set
    private var inPhaseSequence: Boolean = false
    private var isSlamming: Boolean = false
    private var isLevitatingUp: Boolean = false
    private var waitingForStevesToDie: Boolean = false
    private var floatingSteveWaitTicks: Int = 0
    private var usingRangedStance: Boolean = false
    private var stanceSwitchTicks: Int = 0
    private var attackCooldownTicks: Int = 0
    private var lastMeleeBlinkMillis: Long = 0L
    private var damageSinceLastSteveWave: Double = 0.0
    private var currentTarget: Player? = null
    private var lastSentHeadYaw: Float = Float.NaN
    private var lastSentHeadPitch: Float = Float.NaN
    var isDeadOrRemoved: Boolean = false
        private set

    private val redstoneDust = Particle.DustOptions(Color.fromRGB(255, 15, 15), 1.6f)
    private val deepRedTransition = Particle.DustTransition(
        Color.fromRGB(255, 0, 0),
        Color.fromRGB(120, 0, 0),
        1.8f
    )
    private val rainbowTeamColors = listOf(
        NamedTextColor.RED,
        NamedTextColor.GOLD,
        NamedTextColor.YELLOW,
        NamedTextColor.GREEN,
        NamedTextColor.AQUA,
        NamedTextColor.BLUE,
        NamedTextColor.LIGHT_PURPLE,
        NamedTextColor.DARK_PURPLE
    )
    private val rainbowDustColors = listOf(
        Color.fromRGB(255, 0, 50),
        Color.fromRGB(255, 140, 0),
        Color.fromRGB(255, 235, 0),
        Color.fromRGB(0, 235, 80),
        Color.fromRGB(0, 225, 255),
        Color.fromRGB(60, 80, 255),
        Color.fromRGB(200, 0, 255)
    )
    private val preCachedRainbowTransitions = rainbowDustColors.indices.map { i ->
        Particle.DustTransition(rainbowDustColors[i], rainbowDustColors[(i + 1) % rainbowDustColors.size], 1.7f)
    }
    private val preCachedBodyRainbowTransitions = rainbowDustColors.indices.map { i ->
        Particle.DustTransition(rainbowDustColors[i], rainbowDustColors[(i + 1) % rainbowDustColors.size], 1.8f)
    }
    private var rainbowColorIndex: Int = 0

    @Suppress("UnstableApiUsage")
    fun start() {
        setupTeam()
        HerobrinePacketController.broadcastTablistAdd(tablistUuid, "Herobrine")

        mannequin = world.spawn(spawnOrigin, Mannequin::class.java, CreatureSpawnEvent.SpawnReason.CUSTOM) { m ->
            m.persistentDataContainer.set(MobKeys.MOB_ID, PersistentDataType.STRING, "herobrine")
            m.profile = HerobrineSkinUtil.createMannequinProfile(tablistUuid, "Herobrine")
            m.customName("<white>Herobrine</white>".mm())
            m.isCustomNameVisible = true
            m.description = null
            m.isImmovable = false
            m.setGravity(true)
            m.isPersistent = true

            m.getAttribute(Attribute.MAX_HEALTH)?.baseValue = config.maxHealth
            m.health = config.maxHealth
            m.getAttribute(Attribute.ATTACK_DAMAGE)?.baseValue = 12.0
            m.getAttribute(Attribute.KNOCKBACK_RESISTANCE)?.baseValue = 0.6
            m.getAttribute(Attribute.SAFE_FALL_DISTANCE)?.baseValue = 1000.0
            m.getAttribute(Attribute.FALL_DAMAGE_MULTIPLIER)?.baseValue = 0.0
        }
        mannequinId = mannequin.uniqueId
        herobrineTeam?.addEntity(mannequin)

        for (player in world.players) {
            player.getLocation(scratchPlayerLoc)
            if (scratchPlayerLoc.distanceSquared(spawnOrigin) <= 4096.0) { // 64^2
                player.addPotionEffect(PotionEffect(PotionEffectType.DARKNESS, 200, 0, false, false, true))
            }
        }

        Bukkit.broadcast("<yellow>Herobrine has joined the game.</yellow>".mm())
        DiscordSrvHook.sendJoinMessage()

        scheduleCoreLoops()
    }

    fun rebindMannequin(loaded: Mannequin) {
        val wasUnloaded = !this.mannequin.isValid
        this.mannequin = loaded
        herobrineTeam?.addEntity(loaded)
        plugin.bossBarManager.rebindEntity(loaded)
        syncPhaseBossBar()

        if (wasUnloaded && !isDyingAnimation && currentPhase > 0 && !waitingForStevesToDie && !inPhaseSequence) {
            isFloatingInvulnerable = false
            isSlamming = false
            isLevitatingUp = false
            loaded.setGravity(true)
            val groundLoc = loaded.location.clone().apply {
                y = findArenaGroundY(this, spawnOrigin.y)
            }
            loaded.teleport(groundLoc)
            loaded.equipment.setItemInMainHand(ItemStack(getPhaseSwordMaterial()))
        } else if (wasUnloaded && inPhaseSequence && !isDyingAnimation) {
            loaded.setGravity(false)
        }
    }

    private fun syncPhaseBossBar() {
        if (!::mannequin.isInitialized || currentPhase <= 0) return
        val (title, color) = when (currentPhase) {
            3 -> "<bold><light_purple>Herobrine</light_purple></bold>" to BossBar.Color.PURPLE
            2 -> "<bold><red>Herobrine</red></bold>" to BossBar.Color.RED
            else -> "<bold><white>Herobrine</white></bold>" to BossBar.Color.WHITE
        }
        val settings = BossBarSettings(
            enabled = true,
            title = title,
            color = color,
            overlay = BossBar.Overlay.NOTCHED_10,
            flags = setOf(BossBar.Flag.DARKEN_SCREEN),
            radius = 96.0
        )
        plugin.bossBarManager.createBossBar(mannequin, settings)
    }

    private fun ensureLiveMannequin(): Boolean {
        if (mannequin.isValid) return true
        val live = Bukkit.getEntity(mannequinId) as? Mannequin
        if (live != null && live.isValid) {
            rebindMannequin(live)
            return true
        }
        return false
    }

    private fun setupTeam() {
        val sb = Bukkit.getScoreboardManager().mainScoreboard
        val prefix = tablistUuid.toString().take(8)

        val hbTeamName = "HB_$prefix"
        sb.getTeam(hbTeamName)?.unregister()
        herobrineTeam = sb.registerNewTeam(hbTeamName).apply {
            setAllowFriendlyFire(false)
            color(NamedTextColor.WHITE)
        }

        val steveTeamName = "HBS_$prefix"
        sb.getTeam(steveTeamName)?.unregister()
        steveTeam = sb.registerNewTeam(steveTeamName).apply {
            setAllowFriendlyFire(false)
            setOption(Team.Option.NAME_TAG_VISIBILITY, Team.OptionStatus.NEVER)
            color(NamedTextColor.AQUA)
        }
    }

    // ========================================================================
    // IRON GOLEM INSTANT-KILL & DREADNOUGHT GOLEM 100-DAMAGE HANDLERS
    // ========================================================================

    fun damageOrKillGolem(golem: IronGolem) {
        if (!golem.isValid || golem.health <= 0.0) return
        val isDreadnought = plugin.dreadnoughtManager.isDreadnoughtEntity(golem)
        val sonicSource = DamageSource.builder(DamageType.SONIC_BOOM)
            .withCausingEntity(mannequin)
            .withDirectEntity(mannequin)
            .build()

        if (!isDreadnought) {
            golem.noDamageTicks = 0
            world.playSound(golem.location, Sound.ENTITY_IRON_GOLEM_DEATH, SoundCategory.HOSTILE, 2.0f, 0.7f)
            world.spawnParticle(Particle.DUST, golem.location.add(0.0, 1.4, 0.0), 30, 0.5, 0.6, 0.5, 0.0, redstoneDust)
            world.spawnParticle(Particle.ELECTRIC_SPARK, golem.location.add(0.0, 1.4, 0.0), 20, 0.4, 0.5, 0.4, 0.1)
            golem.damage(10000.0, sonicSource)
            if (golem.isValid && !golem.isDead) {
                golem.health = 0.0
            }
        } else {
            if (golem.noDamageTicks > 0) return
            world.playSound(golem.location, Sound.ENTITY_IRON_GOLEM_HURT, SoundCategory.HOSTILE, 2.5f, 0.6f)
            world.spawnParticle(Particle.DUST, golem.location.add(0.0, 1.4, 0.0), 25, 0.5, 0.6, 0.5, 0.0, redstoneDust)
            golem.damage(100.0, sonicSource)
        }
    }

    fun retaliateAgainstGolem(golem: IronGolem) {
        if (isDeadOrRemoved || isDyingAnimation || isFloatingInvulnerable) return
        if (!ensureLiveMannequin() || !golem.isValid || golem.health <= 0.0) return
        if (attackCooldownTicks > 0 && currentPhase > 0) return

        attackCooldownTicks = 15
        faceLocation(golem.eyeLocation)
        mannequin.equipment.setItemInMainHand(ItemStack(getPhaseSwordMaterial()))
        mannequin.swingMainHand()
        damageOrKillGolem(golem)
    }

    // ========================================================================
    // MOB FEAR & IRON GOLEM AGGRO LOOP
    // ========================================================================

    private fun tickMobFearAndIronGolemAggro() {
        if (!ensureLiveMannequin()) return

        val herobrineLoc = mannequin.location
        val threatCenters = mutableListOf<Pair<Location, Double>>()
        threatCenters.add(herobrineLoc to (24.0 * 24.0))

        val liveSteves = mutableListOf<Mannequin>()
        for (steve in activeSteves) {
            if (steve.ensureLiveMannequin() && steve.mannequin.health > 0.0) {
                liveSteves.add(steve.mannequin)
                threatCenters.add(steve.mannequin.location to (14.0 * 14.0))
            }
        }

        val scannedMobs = LinkedHashMap<UUID, Mob>()
        for (ent in herobrineLoc.getNearbyEntities(48.0, 32.0, 48.0)) {
            if (ent is Mob && ent.isValid && ent.health > 0.0) {
                scannedMobs[ent.uniqueId] = ent
            }
        }
        for (steveMannequin in liveSteves) {
            steveMannequin.getLocation(scratchLoc)
            if (scratchLoc.distanceSquared(herobrineLoc) > 576.0) {
                for (ent in scratchLoc.getNearbyEntities(24.0, 16.0, 24.0)) {
                    if (ent is Mob && ent.isValid && ent.health > 0.0) {
                        scannedMobs[ent.uniqueId] = ent
                    }
                }
            }
        }

        val currentTick = Bukkit.getCurrentTick()
        val candidateTargets = mutableListOf<LivingEntity>().apply {
            addAll(liveSteves)
            if (!isDyingAnimation) {
                add(mannequin)
            }
        }

        val golemsFound = mutableListOf<IronGolem>()
        val activeGolemIds = HashSet<UUID>()

        for (mob in scannedMobs.values) {
            if (isDyingAnimation || isDeadOrRemoved) return

            if (mob is IronGolem) {
                golemsFound.add(mob)
                activeGolemIds.add(mob.uniqueId)

                if (plugin.dreadnoughtManager.isDreadnoughtEntity(mob)) continue
                if (candidateTargets.isEmpty()) continue

                val gLoc = mob.location
                val targetPool = if (isFloatingInvulnerable && liveSteves.isNotEmpty()) {
                    liveSteves
                } else {
                    candidateTargets
                }

                val nearestTarget = targetPool
                    .filter { it.isValid && it.health > 0.0 && it.world == world }
                    .minByOrNull { it.location.distanceSquared(gLoc) }
                    ?: continue

                val distSq = gLoc.distanceSquared(nearestTarget.location)
                if (distSq > 2304.0) continue

                mob.target = nearestTarget
                val dir = nearestTarget.location.toVector().subtract(gLoc.toVector()).setY(0.0)
                if (dir.lengthSquared() > 1e-4) {
                    val rot = gLoc.clone().setDirection(dir)
                    mob.setRotation(rot.yaw, mob.pitch)
                }

                if (distSq > 9.0) {
                    mob.pathfinder.moveTo(nearestTarget, 1.25)
                }

                if (distSq <= 10.24 && abs(nearestTarget.location.y - gLoc.y) <= 2.8) {
                    val lastTick = lastGolemSwingTick[mob.uniqueId] ?: 0
                    if (currentTick - lastTick >= 20) {
                        lastGolemSwingTick[mob.uniqueId] = currentTick
                        mob.swingMainHand()
                        mob.attack(nearestTarget)
                        if (isDyingAnimation || isDeadOrRemoved) return
                    }
                }
                continue
            }

            val pdc = mob.persistentDataContainer
            if (mob is Boss || mob is Warden ||
                pdc.has(MobKeys.MOB_ID, PersistentDataType.STRING) ||
                pdc.has(MobKeys.HEROBRINE_MINION, PersistentDataType.BYTE)
            ) {
                continue
            }

            mob.getLocation(scratchLoc)
            var closestThreatLoc: Location? = null
            var closestDistSq = Double.MAX_VALUE
            for ((tLoc, radiusSq) in threatCenters) {
                val dSq = scratchLoc.distanceSquared(tLoc)
                if (dSq <= radiusSq && dSq < closestDistSq) {
                    closestDistSq = dSq
                    closestThreatLoc = tLoc
                }
            }

            if (closestThreatLoc != null) {
                if (mob.target != null) {
                    mob.target = null
                }
                if (mob is Creeper && mob.fuseTicks > 0) {
                    mob.fuseTicks = 0
                }

                val awayVec = scratchLoc.toVector().subtract(closestThreatLoc.toVector()).setY(0.0)
                if (awayVec.lengthSquared() < 1e-4) {
                    val angle = Random.nextDouble(0.0, 2.0 * PI)
                    awayVec.setX(cos(angle)).setZ(sin(angle))
                } else {
                    awayVec.normalize()
                }

                val rotLoc = scratchLoc.clone().setDirection(awayVec)
                mob.setRotation(rotLoc.yaw, 0f)

                val fleeDest = scratchLoc.clone().add(awayVec.clone().multiply(10.0))
                fleeDest.y = findArenaGroundY(fleeDest, scratchLoc.y)

                val moved = mob.pathfinder.moveTo(fleeDest, 1.45)
                val needsVelocityPush = !moved ||
                        mob is Slime ||
                        mob is Ghast ||
                        mob is Phantom ||
                        mob is Bat ||
                        mob is Blaze ||
                        mob is Bee

                if (needsVelocityPush) {
                    val curY = mob.velocity.y
                    val pushY = if (mob is Bat || mob is Phantom || mob is Ghast || mob is Bee) {
                        (curY + 0.05).coerceIn(-0.1, 0.25)
                    } else {
                        curY
                    }
                    mob.velocity = Vector(awayVec.x * 0.28, pushY, awayVec.z * 0.28)
                }
            }
        }

        cachedNearbyGolems = golemsFound
        if (lastGolemSwingTick.size > 32) {
            lastGolemSwingTick.keys.retainAll(activeGolemIds)
        }
    }

    // ========================================================================
    // SMOOTH GROUND-TO-AIR LEVITATION (WITH RESONATING BELL SOUND)
    // ========================================================================

    private fun levitateToFloatHeight(heightAboveFloor: Double = 5.2, durationTicks: Int = 25, onComplete: () -> Unit = {}) {
        isFloatingInvulnerable = true
        isLevitatingUp = true

        val startLoc = mannequin.location.clone()
        val floorY = findArenaGroundY(startLoc, spawnOrigin.y)
        val targetY = (floorY + heightAboveFloor).coerceAtLeast(startLoc.y + 1.5)

        mannequin.setGravity(false)
        mannequin.velocity = Vector(0.0, 0.0, 0.0)
        mannequin.equipment.setItemInMainHand(ItemStack(Material.AIR))

        world.playSound(startLoc, Sound.BLOCK_BELL_RESONATE, SoundCategory.HOSTILE, 3.0f, 0.8f)
        world.playSound(startLoc, Sound.BLOCK_BELL_USE, SoundCategory.HOSTILE, 2.5f, 0.7f)
        world.playSound(startLoc, Sound.ENTITY_ENDERMAN_TELEPORT, SoundCategory.HOSTILE, 2.0f, 0.6f)

        var step = 0
        var riseTask: BukkitTask? = null
        riseTask = runTimer(1L, 1L) {
            step++
            if (isDeadOrRemoved || !ensureLiveMannequin() || step > durationTicks) {
                isLevitatingUp = false
                cancelTask(riseTask)
                if (!isDeadOrRemoved && mannequin.isValid) {
                    onComplete()
                }
                return@runTimer
            }

            val progress = step.toDouble() / durationTicks
            val curY = startLoc.y + (targetY - startLoc.y) * progress
            mannequin.getLocation(scratchMannequinLoc)
            scratchMannequinLoc.set(startLoc.x, curY, startLoc.z)
            mannequin.teleport(scratchMannequinLoc)

            resolveCombatTarget()?.let { faceLocation(it.eyeLocation) }
            scratchMannequinLoc.y = curY + 0.8
            world.spawnParticle(Particle.DUST, scratchMannequinLoc, 6, 0.4, 0.4, 0.4, 0.0, redstoneDust)
            world.spawnParticle(Particle.ELECTRIC_SPARK, scratchMannequinLoc, 4, 0.3, 0.3, 0.3, 0.02)
        }
    }

    // ========================================================================
    // DISORIENTING COMBAT MELEE BLINK (CONFUSES PLAYERS WHEN MELEE'D)
    // ========================================================================

    fun tryCombatMeleeBlink(attacker: Player) {
        if (isDeadOrRemoved || isDyingAnimation || isFloatingInvulnerable || isSlamming || currentPhase <= 0) return
        if (!ensureLiveMannequin()) return

        val now = System.currentTimeMillis()
        if (now - lastMeleeBlinkMillis < 1200L) return
        lastMeleeBlinkMillis = now

        val origin = mannequin.location.clone()
        world.playSound(origin, Sound.ENTITY_ENDERMAN_TELEPORT, SoundCategory.HOSTILE, 2.0f, 1.2f)
        world.spawnParticle(Particle.DUST, origin.clone().add(0.0, 1.0, 0.0), 25, 0.4, 0.6, 0.4, 0.0, redstoneDust)
        world.spawnParticle(Particle.ELECTRIC_SPARK, origin.clone().add(0.0, 1.0, 0.0), 15, 0.4, 0.6, 0.4, 0.05)

        val pLoc = attacker.location
        var dest: Location? = null
        repeat(10) {
            val angle = Random.nextDouble(0.0, 2.0 * PI)
            val dist = Random.nextDouble(3.2, 5.5)
            val candidate = Location(world, pLoc.x + cos(angle) * dist, pLoc.y, pLoc.z + sin(angle) * dist)
            val bx = candidate.blockX
            val bz = candidate.blockZ
            if (!world.isChunkLoaded(bx shr 4, bz shr 4)) return@repeat
            val groundY = findArenaGroundY(candidate, pLoc.y)
            candidate.y = groundY
            if (candidate.block.isPassable && candidate.clone().add(0.0, 1.0, 0.0).block.isPassable) {
                dest = candidate
                return@repeat
            }
        }

        val finalDest = dest ?: return
        val lookDir = attacker.eyeLocation.toVector().subtract(finalDest.clone().add(0.0, 1.62, 0.0).toVector())
        if (lookDir.lengthSquared() > 1e-4) {
            finalDest.setDirection(lookDir)
        }

        mannequin.teleport(finalDest)
        faceLocation(attacker.eyeLocation)
        world.playSound(finalDest, Sound.ENTITY_ENDERMAN_TELEPORT, SoundCategory.HOSTILE, 2.0f, 0.8f)
        world.spawnParticle(Particle.DUST, finalDest.clone().add(0.0, 1.0, 0.0), 25, 0.4, 0.6, 0.4, 0.0, redstoneDust)
        world.spawnParticle(Particle.ELECTRIC_SPARK, finalDest.clone().add(0.0, 1.0, 0.0), 15, 0.4, 0.6, 0.4, 0.05)
    }

    // ========================================================================
    // PRE-PHASE 1 -> PHASE 1 AWAKENING
    // ========================================================================

    fun awakenPhase1(firstAttacker: Player?) {
        if (currentPhase > 0) return
        currentPhase = 1
        currentTarget = firstAttacker ?: resolveSummonerOrNearest()

        syncPhaseBossBar()

        world.setStorm(true)
        world.isThundering = true
        if (wasAdvanceTime) {
            world.setGameRule(GameRules.ADVANCE_TIME, false)
        }

        var toggleNight = true
        runTimer(10L, 40L) {
            if (isDeadOrRemoved) return@runTimer
            val currentDayBase = (savedFullTime / 24000L) * 24000L
            world.fullTime = currentDayBase + if (toggleNight) 18000L else 6000L
            toggleNight = !toggleNight
        }

        inPhaseSequence = true
        enterFloatingInvulnerableState(spawnSteves = false)
        runLater(45L) {
            inPhaseSequence = false
            if (!isDeadOrRemoved && ensureLiveMannequin()) {
                val slamTarget = pickRandomOrSolePlayer() ?: currentTarget ?: resolveSummonerOrNearest()
                if (slamTarget != null) {
                    performPhase1RedstoneSlam(slamTarget)
                } else {
                    isFloatingInvulnerable = false
                    isSlamming = false
                    mannequin.setGravity(true)
                    mannequin.equipment.setItemInMainHand(ItemStack(Material.IRON_SWORD))
                }
            }
        }
    }

    // ========================================================================
    // PHASE TRANSITIONS (EVERY 500 HP MARK + SMOOTH FLOAT + DARKNESS)
    // ========================================================================

    private fun playPhaseTransitionAnimation(isPhase3Rainbow: Boolean, onExplosionComplete: () -> Unit) {
        inPhaseSequence = true
        damageSinceLastSteveWave = 0.0
        waitingForStevesToDie = false
        floatingSteveWaitTicks = 0
        activeSteves.forEach { if (it.mannequin.isValid) it.mannequin.remove() }
        activeSteves.clear()

        mannequin.getLocation(scratchMannequinLoc)
        for (player in world.players) {
            player.getLocation(scratchPlayerLoc)
            if (scratchPlayerLoc.distanceSquared(scratchMannequinLoc) <= 9216.0) { // 96^2
                player.addPotionEffect(PotionEffect(PotionEffectType.DARKNESS, 95, 0, false, false, true))
            }
        }

        levitateToFloatHeight(heightAboveFloor = 5.5, durationTicks = 25) {
            listOf(15L, 30L, 45L, 60L).forEach { delay ->
                runLater(delay) {
                    if (isDeadOrRemoved || !ensureLiveMannequin()) return@runLater
                    val loc = mannequin.location
                    world.strikeLightningEffect(loc)
                    world.playSound(loc, Sound.ENTITY_LIGHTNING_BOLT_THUNDER, SoundCategory.HOSTILE, 3.0f, 0.8f)
                    world.spawnParticle(
                        Particle.DUST_COLOR_TRANSITION,
                        loc.clone().add(0.0, 1.0, 0.0),
                        60, 1.2, 1.2, 1.2, 0.0,
                        deepRedTransition
                    )
                }
            }

            runLater(70L) {
                if (isDeadOrRemoved || !ensureLiveMannequin()) {
                    inPhaseSequence = false
                    return@runLater
                }
                val loc = mannequin.location
                val arenaFloorLoc = Location(world, loc.x, findArenaGroundY(loc, spawnOrigin.y), loc.z)

                for (player in world.players) {
                    player.getLocation(scratchPlayerLoc)
                    if (scratchPlayerLoc.distanceSquared(loc) <= 16384.0) { // 128^2
                        player.removePotionEffect(PotionEffectType.DARKNESS)
                    }
                }

                val explosionPower = if (isPhase3Rainbow) 6.0f else 4.0f
                world.createExplosion(arenaFloorLoc, explosionPower, false, false, mannequin)
                world.spawnParticle(Particle.EXPLOSION_EMITTER, loc, 1)
                world.spawnParticle(Particle.EXPLOSION_EMITTER, arenaFloorLoc, 1)

                if (isPhase3Rainbow) {
                    for (dx in listOf(-1.0, 0.0, 1.0)) {
                        for (dz in listOf(-1.0, 0.0, 1.0)) {
                            val lLoc = arenaFloorLoc.clone().add(dx, 0.0, dz)
                            lLoc.y = findArenaGroundY(lLoc, arenaFloorLoc.y)
                            world.strikeLightningEffect(lLoc)
                        }
                    }
                }

                onExplosionComplete()
            }
        }
    }

    private fun enterPhase2() {
        if (currentPhase >= 2) return
        currentPhase = 2
        mannequin.health = config.phase2Threshold // 1000.0 HP

        mannequin.customName("<bold><red>Herobrine</red></bold>".mm())
        syncPhaseBossBar()

        playPhaseTransitionAnimation(isPhase3Rainbow = false) {
            val target = pickRandomOrSolePlayer() ?: resolveCombatTarget()
            if (target != null) {
                performPhase2PreSlamSequence(target)
            } else {
                inPhaseSequence = false
                isFloatingInvulnerable = false
                isSlamming = false
                mannequin.setGravity(true)
                mannequin.equipment.setItemInMainHand(ItemStack(Material.DIAMOND_SWORD))
            }
        }
    }

    private fun enterPhase3() {
        if (currentPhase >= 3) return
        currentPhase = 3
        mannequin.health = config.phase3Threshold // 500.0 HP

        mannequin.isGlowing = true
        mannequin.customName("<bold><light_purple>Herobrine</light_purple></bold>".mm())
        syncPhaseBossBar()

        playPhaseTransitionAnimation(isPhase3Rainbow = true) {
            val target = pickRandomOrSolePlayer() ?: resolveCombatTarget()
            if (target != null) {
                performPhase3PreSlamSequence(target)
            } else {
                inPhaseSequence = false
                isFloatingInvulnerable = false
                isSlamming = false
                mannequin.setGravity(true)
                mannequin.equipment.setItemInMainHand(ItemStack(Material.NETHERITE_SWORD))
            }
        }
    }

    // ========================================================================
    // 32x32 PHASE-CHANGING ARENA PARTICLE AURA (radius = 16.0 blocks, ZERO-ALLOC)
    // ========================================================================

    private fun tickPhaseArenaAura(center: Location) {
        if (currentPhase <= 0) return
        val halfSize = 16.0
        val groundY = findArenaGroundY(center, spawnOrigin.y) + 0.2
        val cx = center.x
        val cz = center.z
        scratchLoc.world = world

        for (i in 0 until 24) {
            val px = cx + Random.nextDouble(-halfSize, halfSize)
            val py = groundY + Random.nextDouble(0.0, 5.5)
            val pz = cz + Random.nextDouble(-halfSize, halfSize)
            scratchLoc.set(px, py, pz)

            when (currentPhase) {
                1 -> {
                    world.spawnParticle(Particle.DUST, scratchLoc, 1, 0.1, 0.2, 0.1, 0.0, redstoneDust)
                    if (i % 3 == 0) {
                        world.spawnParticle(Particle.END_ROD, scratchLoc, 1, 0.05, 0.1, 0.05, 0.01)
                        world.spawnParticle(Particle.ELECTRIC_SPARK, scratchLoc, 1, 0.05, 0.1, 0.05, 0.02)
                    }
                }
                2 -> {
                    world.spawnParticle(Particle.DUST_COLOR_TRANSITION, scratchLoc, 1, 0.15, 0.3, 0.15, 0.0, deepRedTransition)
                    if (i % 3 == 0) {
                        world.spawnParticle(Particle.SOUL_FIRE_FLAME, scratchLoc, 1, 0.05, 0.1, 0.05, 0.01)
                        world.spawnParticle(Particle.LARGE_SMOKE, scratchLoc, 1, 0.1, 0.1, 0.1, 0.01)
                    }
                }
                else -> {
                    val transition = preCachedRainbowTransitions[Random.nextInt(preCachedRainbowTransitions.size)]
                    world.spawnParticle(Particle.DUST_COLOR_TRANSITION, scratchLoc, 1, 0.15, 0.35, 0.15, 0.0, transition)
                    if (i % 3 == 0) {
                        world.spawnParticle(Particle.END_ROD, scratchLoc, 1, 0.05, 0.1, 0.05, 0.02)
                        world.spawnParticle(Particle.PORTAL, scratchLoc, 2, 0.1, 0.1, 0.1, 0.05)
                    }
                }
            }
        }
    }

    // ========================================================================
    // CORE AI & AMBIENT PARTICLES
    // ========================================================================

    private fun scheduleCoreLoops() {
        runTimer(5L, 5L) {
            if (isDeadOrRemoved || isDyingAnimation) return@runTimer
            tickMobFearAndIronGolemAggro()
        }

        // 2-Tick Loop: Body Aura + 32x32 Arena Aura
        runTimer(2L, 2L) {
            if (isDeadOrRemoved || isDyingAnimation) return@runTimer
            if (!ensureLiveMannequin() || mannequin.health <= 0.0) return@runTimer
            mannequin.getLocation(scratchMannequinLoc)

            tickPhaseArenaAura(scratchMannequinLoc)

            scratchMannequinLoc.y += 1.1
            if (currentPhase >= 3) {
                rainbowColorIndex = (rainbowColorIndex + 1) % rainbowTeamColors.size
                herobrineTeam?.color(rainbowTeamColors[rainbowColorIndex])
                val bodyTransition = preCachedBodyRainbowTransitions[rainbowColorIndex % preCachedBodyRainbowTransitions.size]
                world.spawnParticle(
                    Particle.DUST_COLOR_TRANSITION,
                    scratchMannequinLoc,
                    6, 0.4, 0.6, 0.4, 0.0,
                    bodyTransition
                )
                world.spawnParticle(Particle.ELECTRIC_SPARK, scratchMannequinLoc, 3, 0.35, 0.5, 0.35, 0.02)
                scratchMannequinLoc.y += 0.5
                world.spawnParticle(Particle.ENCHANT, scratchMannequinLoc, 5, 0.4, 0.5, 0.4, 0.5)
            } else if (currentPhase == 2) {
                world.spawnParticle(Particle.DUST_COLOR_TRANSITION, scratchMannequinLoc, 6, 0.4, 0.6, 0.4, 0.0, deepRedTransition)
                world.spawnParticle(Particle.DUST, scratchMannequinLoc, 4, 0.35, 0.5, 0.35, 0.0, redstoneDust)
                scratchMannequinLoc.y += 0.5
                world.spawnParticle(Particle.ENCHANT, scratchMannequinLoc, 4, 0.4, 0.5, 0.4, 0.5)
            } else {
                world.spawnParticle(Particle.DUST, scratchMannequinLoc, 3, 0.35, 0.5, 0.35, 0.0, redstoneDust)
                world.spawnParticle(Particle.ELECTRIC_SPARK, scratchMannequinLoc, 3, 0.35, 0.5, 0.35, 0.02)
                scratchMannequinLoc.y += 0.5
                world.spawnParticle(Particle.ENCHANT, scratchMannequinLoc, 4, 0.4, 0.5, 0.4, 0.5)
            }
        }

        // 1-Tick AI Loop
        runTimer(1L, 1L) {
            if (isDeadOrRemoved || isDyingAnimation) return@runTimer
            if (!ensureLiveMannequin() || mannequin.health <= 0.0) return@runTimer
            if (attackCooldownTicks > 0) attackCooldownTicks--

            mannequin.getLocation(scratchMannequinLoc)
            if (scratchMannequinLoc.distanceSquared(spawnOrigin) > config.maxCombatDistance * config.maxCombatDistance) {
                mannequin.teleport(spawnOrigin)
                mannequin.getLocation(scratchMannequinLoc)
            }

            if (currentPhase == 0) {
                mannequin.velocity = Vector(0.0, mannequin.velocity.y.coerceAtMost(0.0), 0.0)
                val stareTarget = resolveSummonerOrNearest() ?: return@runTimer
                faceLocation(stareTarget.eyeLocation)
                return@runTimer
            }

            activeSteves.removeIf { it.mannequin.health <= 0.0 }

            val target = resolveCombatTarget()
            if (activeSteves.isNotEmpty()) {
                for (steve in activeSteves) {
                    val sLoc = steve.mannequin.location
                    var nearbyGolem: IronGolem? = null
                    var bestGolemSq = 25.0
                    for (g in cachedNearbyGolems) {
                        if (!g.isValid || g.health <= 0.0) continue
                        g.getLocation(scratchLoc)
                        val gSq = scratchLoc.distanceSquared(sLoc)
                        if (gSq <= bestGolemSq) {
                            bestGolemSq = gSq
                            nearbyGolem = g
                        }
                    }
                    val steveTarget: LivingEntity? = when {
                        nearbyGolem != null && (target == null || bestGolemSq < target.location.distanceSquared(sLoc)) -> nearbyGolem
                        else -> target
                    }
                    if (steveTarget != null) {
                        steve.tick(steveTarget)
                    }
                }
            }

            if (waitingForStevesToDie && !isLevitatingUp) {
                floatingSteveWaitTicks++

                if (currentPhase >= 3 && floatingSteveWaitTicks % 160 == 60 && activeSteves.isNotEmpty()) {
                    triggerTridentDomeVolley()
                }

                if (activeSteves.isEmpty() || floatingSteveWaitTicks >= 1200) {
                    waitingForStevesToDie = false
                    floatingSteveWaitTicks = 0
                    activeSteves.forEach { if (it.mannequin.isValid) it.mannequin.remove() }
                    activeSteves.clear()

                    val chosen = pickRandomOrSolePlayer() ?: target
                    if (chosen != null) {
                        when (currentPhase) {
                            1 -> performPhase1RedstoneSlam(chosen)
                            2 -> performPhase2PreSlamSequence(chosen)
                            else -> performPhase3PreSlamSequence(chosen)
                        }
                    } else {
                        inPhaseSequence = false
                        isFloatingInvulnerable = false
                        isSlamming = false
                        mannequin.setGravity(true)
                        mannequin.equipment.setItemInMainHand(ItemStack(getPhaseSwordMaterial()))
                    }
                    return@runTimer
                }
            }

            if (isFloatingInvulnerable) {
                if (!isLevitatingUp) {
                    mannequin.velocity = Vector(0.0, sin(Bukkit.getCurrentTick() * 0.15) * 0.04, 0.0)
                }
                if (target != null) {
                    faceLocation(target.eyeLocation)
                }
                return@runTimer
            }

            if (isSlamming) return@runTimer

            var meleeGolem: IronGolem? = null
            var bestMeleeSq = 20.25
            var distantGolem: IronGolem? = null
            var bestDistantSq = config.followRange * config.followRange

            for (g in cachedNearbyGolems) {
                if (!g.isValid || g.health <= 0.0) continue
                g.getLocation(scratchLoc)
                val dSq = scratchLoc.distanceSquared(scratchMannequinLoc)
                if (dSq <= bestMeleeSq) {
                    bestMeleeSq = dSq
                    meleeGolem = g
                } else if (dSq <= bestDistantSq) {
                    bestDistantSq = dSq
                    distantGolem = g
                }
            }

            if (meleeGolem != null && attackCooldownTicks <= 0) {
                attackCooldownTicks = 15
                faceLocation(meleeGolem.eyeLocation)
                mannequin.equipment.setItemInMainHand(ItemStack(getPhaseSwordMaterial()))
                mannequin.swingMainHand()
                damageOrKillGolem(meleeGolem)
                return@runTimer
            }

            if (target != null) {
                tickGroundCombat(target)
            } else if (distantGolem != null) {
                faceLocation(distantGolem.eyeLocation)
                val flatDiff = distantGolem.location.toVector().subtract(scratchMannequinLoc.toVector()).setY(0.0)
                if (flatDiff.lengthSquared() > 5.0) {
                    val moveDir = flatDiff.normalize()
                    val ahead = scratchMannequinLoc.clone().add(moveDir).block
                    val jumpY = if (mannequin.isOnGround && ahead.type.isSolid && ahead.getRelative(0, 1, 0).isPassable) 0.42 else mannequin.velocity.y
                    mannequin.velocity = Vector(moveDir.x * config.movementSpeed, jumpY, moveDir.z * config.movementSpeed)
                }
            }
        }
    }

    private fun getPhaseSwordMaterial(): Material = when (currentPhase) {
        3 -> Material.NETHERITE_SWORD
        2 -> Material.DIAMOND_SWORD
        else -> Material.IRON_SWORD
    }

    private fun getPhaseAxeMaterial(): Material = when (currentPhase) {
        3 -> Material.NETHERITE_AXE
        2 -> Material.DIAMOND_AXE
        else -> Material.IRON_AXE
    }

    private fun createPhaseRangedWeapon(): ItemStack {
        return if (currentPhase >= 3) {
            ItemStack(Material.CROSSBOW).apply {
                editMeta { meta ->
                    meta.addEnchant(Enchantment.QUICK_CHARGE, 3, true)
                    meta.addEnchant(Enchantment.PIERCING, 4, true)
                }
            }
        } else {
            ItemStack(Material.BOW)
        }
    }

    private fun tickGroundCombat(target: Player) {
        faceLocation(target.eyeLocation)
        stanceSwitchTicks++

        if (stanceSwitchTicks >= 160) {
            stanceSwitchTicks = 0
            usingRangedStance = !usingRangedStance
            val weapon = if (usingRangedStance) createPhaseRangedWeapon() else ItemStack(getPhaseSwordMaterial())
            mannequin.equipment.setItemInMainHand(weapon)
            world.playSound(mannequin.location, Sound.ITEM_ARMOR_EQUIP_IRON, SoundCategory.HOSTILE, 1.5f, 1.0f)
        }

        mannequin.getLocation(scratchMannequinLoc)
        target.getLocation(scratchPlayerLoc)
        val flatDiff = scratchPlayerLoc.toVector().subtract(scratchMannequinLoc.toVector()).setY(0.0)
        val distSq = flatDiff.lengthSquared()

        if (!usingRangedStance) {
            if (distSq > 5.5) {
                val moveDir = flatDiff.clone().normalize()
                val ahead = scratchMannequinLoc.clone().add(moveDir).block
                val jumpY = if (mannequin.isOnGround && ahead.type.isSolid && ahead.getRelative(0, 1, 0).isPassable) 0.42 else mannequin.velocity.y
                mannequin.velocity = Vector(moveDir.x * config.movementSpeed, jumpY, moveDir.z * config.movementSpeed)
            }

            if (distSq <= 9.0 && abs(scratchPlayerLoc.y - scratchMannequinLoc.y) <= 2.5 && attackCooldownTicks <= 0) {
                attackCooldownTicks = 15
                executePvpMeleeStrike(target)
            }
        } else {
            if (distSq < 64.0) {
                val backDir = scratchMannequinLoc.toVector().subtract(scratchPlayerLoc.toVector()).setY(0.0).normalize()
                mannequin.velocity = Vector(backDir.x * 0.25, mannequin.velocity.y, backDir.z * 0.25)
            } else if (distSq > 324.0) {
                val moveDir = flatDiff.clone().normalize()
                mannequin.velocity = Vector(moveDir.x * 0.28, mannequin.velocity.y, moveDir.z * 0.28)
            }

            if (attackCooldownTicks <= 0) {
                attackCooldownTicks = if (currentPhase >= 3) 26 else 35
                fireHomingArrow(target)
            }
        }
    }

    private fun isFrontalHit(victim: LivingEntity, attacker: Entity): Boolean {
        val yawRad = Math.toRadians(victim.yaw.toDouble())
        val lookX = -sin(yawRad)
        val lookZ = cos(yawRad)
        val toAttackerX = attacker.location.x - victim.location.x
        val toAttackerZ = attacker.location.z - victim.location.z
        return (lookX * toAttackerX + lookZ * toAttackerZ) >= 0.0
    }

    private fun executePvpMeleeStrike(target: Player) {
        val isPlayerShielding = target.isBlocking
        val swordMat = getPhaseSwordMaterial()
        val axeMat = getPhaseAxeMaterial()

        if (isPlayerShielding && Random.nextDouble() < 0.20) {
            mannequin.equipment.setItemInMainHand(ItemStack(axeMat))
            mannequin.swingMainHand()

            target.setCooldown(Material.SHIELD, 100)
            target.clearActiveItem()
            world.playSound(target.location, Sound.ITEM_SHIELD_BREAK, SoundCategory.HOSTILE, 2.0f, 0.9f)
            world.spawnParticle(Particle.DUST, target.location.add(0.0, 1.0, 0.0), 20, 0.3, 0.4, 0.3, 0.0, redstoneDust)

            val axeSource = DamageSource.builder(DamageType.MOB_ATTACK)
                .withCausingEntity(mannequin)
                .withDirectEntity(mannequin)
                .build()
            val axeDmg = when (currentPhase) {
                3 -> 18.0
                2 -> 16.0
                else -> 14.0
            }
            target.damage(axeDmg, axeSource)

            runLater(12L) {
                if (!usingRangedStance && mannequin.isValid) {
                    mannequin.equipment.setItemInMainHand(ItemStack(swordMat))
                }
            }
        } else {
            mannequin.equipment.setItemInMainHand(ItemStack(swordMat))
            mannequin.swingMainHand()

            if (isPlayerShielding) {
                world.playSound(target.location, Sound.ITEM_SHIELD_BLOCK, SoundCategory.PLAYERS, 1.5f, 1.0f)
                val push = target.location.toVector().subtract(mannequin.location.toVector()).setY(0.0).normalize()
                target.velocity = target.velocity.add(push.multiply(0.4).setY(0.2))
            } else {
                val swordSource = DamageSource.builder(DamageType.MOB_ATTACK)
                    .withCausingEntity(mannequin)
                    .withDirectEntity(mannequin)
                    .build()
                val swordDmg = when (currentPhase) {
                    3 -> 15.0
                    2 -> 13.0
                    else -> 11.0
                }
                target.damage(swordDmg, swordSource)
            }
        }
    }

    private fun fireHomingArrow(target: Player) {
        mannequin.swingMainHand()
        val eye = mannequin.location.add(0.0, 1.62, 0.0)
        val initialDir = target.eyeLocation.toVector().subtract(eye.toVector()).normalize()

        val shootSound = if (currentPhase >= 3) Sound.ITEM_CROSSBOW_SHOOT else Sound.ENTITY_ARROW_SHOOT
        world.playSound(eye, shootSound, SoundCategory.HOSTILE, 1.5f, 0.8f)

        val arrow = world.spawn(eye.add(initialDir), Arrow::class.java, CreatureSpawnEvent.SpawnReason.CUSTOM) { a ->
            a.shooter = mannequin
            a.velocity = initialDir.multiply(1.45)
            a.damage = if (currentPhase >= 3) 8.5 else 7.0
            if (currentPhase >= 3) {
                a.pierceLevel = 4
            }
            a.pickupStatus = AbstractArrow.PickupStatus.DISALLOWED
        }

        var ticks = 0
        var homingTask: BukkitTask? = null
        homingTask = runTimer(1L, 1L) {
            ticks++
            if (isDeadOrRemoved || !arrow.isValid || arrow.isDead || arrow.isInBlock || !target.isValid || target.isDead || ticks > 70) {
                cancelTask(homingTask)
                return@runTimer
            }

            val desired = target.eyeLocation.toVector().subtract(arrow.location.toVector())
            if (desired.lengthSquared() > 1e-4) {
                desired.normalize()
                val cur = arrow.velocity
                val speed = cur.length().coerceIn(1.1, 1.6)
                val steered = cur.normalize().multiply(0.75).add(desired.multiply(0.25)).normalize()
                arrow.velocity = steered.multiply(speed)
            }
            world.spawnParticle(Particle.DUST, arrow.location, 2, 0.05, 0.05, 0.05, 0.0, redstoneDust)
        }
    }

    // ========================================================================
    // STEVE WAVES (PHASE 1 = 4-4, PHASE 2 = 7-7, PHASE 3 = 10-10 + BELL SOUND)
    // ========================================================================

    private fun enterFloatingInvulnerableState(spawnSteves: Boolean) {
        val baseLoc = mannequin.location.clone()
        val arenaFloorY = findArenaGroundY(baseLoc, spawnOrigin.y)

        if (spawnSteves) {
            waitingForStevesToDie = true
            floatingSteveWaitTicks = 0
        }

        levitateToFloatHeight(heightAboveFloor = 5.0, durationTicks = 25) {
            if (spawnSteves) {
                spawnSteveWave(phaseTier = currentPhase, referenceLoc = Location(world, baseLoc.x, arenaFloorY, baseLoc.z))
            }
        }
    }

    private fun spawnSteveWave(phaseTier: Int, referenceLoc: Location) {
        val countPerType = when (phaseTier) {
            3 -> 10
            2 -> 7
            else -> 4
        }
        val total = countPerType * 2

        world.playSound(referenceLoc, Sound.BLOCK_BELL_RESONATE, SoundCategory.HOSTILE, 3.5f, 0.65f)
        world.playSound(referenceLoc, Sound.BLOCK_BELL_USE, SoundCategory.HOSTILE, 3.0f, 0.6f)
        world.playSound(referenceLoc, Sound.BLOCK_END_PORTAL_FRAME_FILL, SoundCategory.HOSTILE, 2.5f, 0.5f)

        for (i in 0 until total) {
            val angle = 2.0 * PI * i / total
            val ringRadius = 4.0 + (i % 3) * 2.2
            val candidate = referenceLoc.clone().add(cos(angle) * ringRadius, 0.0, sin(angle) * ringRadius)
            candidate.y = findArenaGroundY(candidate, referenceLoc.y)
            if (i % 2 == 0) {
                world.strikeLightningEffect(candidate)
            }

            val isArcher = i >= countPerType
            val controller = SteveMinionController.spawnSteve(candidate, isArcher = isArcher, phaseTier = phaseTier)
            steveTeam?.addEntity(controller.mannequin)
            activeSteves.add(controller)
        }
    }

    // ========================================================================
    // PHASE 2 PRE-SLAM SEQUENCE
    // ========================================================================

    private fun performPhase2PreSlamSequence(target: Player) {
        inPhaseSequence = true
        isFloatingInvulnerable = true
        isSlamming = true
        currentTarget = target

        scheduleWaveThenStarCycle(startDelay = 0L, applyWither = false)

        runLater(175L) {
            if (isDeadOrRemoved || !ensureLiveMannequin()) return@runLater
            spawnGuardianLaserLockOn(durationTicks = 40, fallbackTarget = target)
        }

        runLater(218L) {
            if (isDeadOrRemoved || !ensureLiveMannequin()) return@runLater
            throwTridentVolleyAtAllPlayers(fallbackTarget = target)
        }

        runLater(250L) {
            if (isDeadOrRemoved || !ensureLiveMannequin()) return@runLater
            triggerTridentDomeVolley()
        }

        runLater(345L) {
            if (isDeadOrRemoved || !ensureLiveMannequin()) {
                inPhaseSequence = false
                return@runLater
            }
            scheduleThreeSecondDelayedSlam(fallbackTarget = target, isPhase3 = false)
        }
    }

    // ========================================================================
    // PHASE 3 PRE-SLAM SEQUENCE
    // ========================================================================

    private fun performPhase3PreSlamSequence(target: Player) {
        inPhaseSequence = true
        isFloatingInvulnerable = true
        isSlamming = true
        currentTarget = target

        scheduleWaveThenStarCycle(startDelay = 0L, applyWither = true)

        runLater(175L) {
            if (isDeadOrRemoved || !ensureLiveMannequin()) return@runLater
            spawnGuardianLaserLockOn(durationTicks = 40, fallbackTarget = target)
        }

        listOf(218L, 244L, 270L).forEach { delay ->
            runLater(delay) {
                if (isDeadOrRemoved || !ensureLiveMannequin()) return@runLater
                throwTridentVolleyAtAllPlayers(fallbackTarget = target)
            }
        }

        runLater(300L) {
            if (isDeadOrRemoved || !ensureLiveMannequin()) return@runLater
            triggerTridentDomeVolley()
        }
        runLater(395L) {
            if (isDeadOrRemoved || !ensureLiveMannequin()) return@runLater
            triggerTridentDomeVolley()
        }

        runLater(490L) {
            if (isDeadOrRemoved || !ensureLiveMannequin()) return@runLater
            triggerPhase3DragonLaserSweep()
        }

        runLater(610L) {
            if (isDeadOrRemoved || !ensureLiveMannequin()) {
                inPhaseSequence = false
                return@runLater
            }
            scheduleThreeSecondDelayedSlam(fallbackTarget = target, isPhase3 = true)
        }
    }

    // ========================================================================
    // GUARDIAN LASER LOCK-ON & MULTI-PLAYER CHANNELING TRIDENT VOLLEYS
    // ========================================================================

    private fun spawnGuardianLaserLockOn(durationTicks: Int, fallbackTarget: Player) {
        val eye = mannequin.location.add(0.0, 1.62, 0.0)
        val laserGuardians = mutableListOf<Guardian>()

        val targets = collectSurvivalPlayersWithin(eye, config.followRange)
            .ifEmpty { listOfNotNull(fallbackTarget.takeIf { !it.isDead && it.world == world }) }

        for (p in targets) {
            val g = world.spawn(eye, Guardian::class.java, CreatureSpawnEvent.SpawnReason.CUSTOM) { guardian ->
                guardian.persistentDataContainer.set(MobKeys.HEROBRINE_MINION, PersistentDataType.BYTE, 1)
                guardian.isInvisible = true
                guardian.setInvulnerable(true)
                guardian.isSilent = false
                guardian.setAI(true)
                guardian.setGravity(false)
                guardian.target = p
                guardian.setLaser(true)
            }
            laserGuardians.add(g)
        }

        var laserTick = 0
        var laserTask: BukkitTask? = null
        laserTask = runTimer(1L, 2L) {
            laserTick += 2
            if (isDeadOrRemoved || !ensureLiveMannequin() || laserTick >= durationTicks) {
                cancelTask(laserTask)
                laserGuardians.forEach { it.remove() }
                return@runTimer
            }

            mannequin.getLocation(scratchMannequinLoc)
            scratchMannequinLoc.y += 1.62
            laserGuardians.forEach { if (it.isValid) it.teleport(scratchMannequinLoc) }

            val pitch = 0.6f + (laserTick / durationTicks.toFloat()) * 1.4f
            world.playSound(scratchMannequinLoc, Sound.ENTITY_GUARDIAN_ATTACK, SoundCategory.HOSTILE, 2.0f, pitch)
        }

        runLater(durationTicks.toLong()) {
            laserGuardians.forEach { it.remove() }
        }
    }

    private fun throwTridentVolleyAtAllPlayers(fallbackTarget: Player) {
        val tridentStack = ItemStack(Material.TRIDENT).apply {
            editMeta { it.addEnchant(Enchantment.CHANNELING, 1, true) }
        }
        mannequin.equipment.setItemInMainHand(tridentStack)
        mannequin.swingMainHand()

        val eye = mannequin.location.add(0.0, 1.62, 0.0)
        world.playSound(eye, Sound.ITEM_TRIDENT_THUNDER, SoundCategory.HOSTILE, 3.0f, 1.2f)
        world.playSound(eye, Sound.ITEM_TRIDENT_THROW, SoundCategory.HOSTILE, 2.5f, 0.9f)

        val targets = collectSurvivalPlayersWithin(eye, config.followRange)
            .ifEmpty { listOfNotNull(fallbackTarget.takeIf { !it.isDead && it.world == world }) }

        for (target in targets) {
            faceLocation(target.eyeLocation)
            val throwDir = target.eyeLocation.toVector().subtract(eye.toVector()).normalize()

            val trident = world.spawn(eye.clone().add(throwDir), Trident::class.java, CreatureSpawnEvent.SpawnReason.CUSTOM) { t ->
                t.shooter = mannequin
                t.itemStack = tridentStack
                t.velocity = throwDir.multiply(2.2)
                t.damage = 0.0
                t.pickupStatus = AbstractArrow.PickupStatus.DISALLOWED
                t.persistentDataContainer.set(MobKeys.HEROBRINE_TRIDENT, PersistentDataType.BYTE, 1)
            }

            var flightTicks = 0
            var watchTask: BukkitTask? = null
            watchTask = runTimer(1L, 1L) {
                flightTicks++
                if (isDeadOrRemoved || !trident.isValid || trident.isDead || trident.isInBlock || flightTicks > 50) {
                    if (trident.isValid && (trident.isInBlock || flightTicks > 50)) {
                        world.strikeLightningEffect(trident.location)
                        trident.remove()
                    }
                    cancelTask(watchTask)
                    return@runTimer
                }
                trident.getLocation(scratchLoc)
                world.spawnParticle(Particle.DUST_COLOR_TRANSITION, scratchLoc, 3, 0.1, 0.1, 0.1, 0.0, deepRedTransition)
            }
        }

        runLater(10L) {
            if (!isDeadOrRemoved && mannequin.isValid && isFloatingInvulnerable) {
                mannequin.equipment.setItemInMainHand(ItemStack(Material.AIR))
            }
        }
    }

    // ========================================================================
    // 3D TRIDENT DOME VOLLEY
    // ========================================================================

    private fun triggerTridentDomeVolley() {
        if (isDeadOrRemoved || !ensureLiveMannequin()) return
        val center = mannequin.location.clone().add(0.0, 1.2, 0.0)
        val totalTridents = 26
        val goldenAngle = PI * (3.0 - sqrt(5.0))

        val tridentItem = ItemStack(Material.TRIDENT).apply {
            editMeta { it.addEnchant(Enchantment.CHANNELING, 1, true) }
        }

        data class DomeTridentEntry(val trident: Trident, val domeDir: Vector)
        val domeEntries = mutableListOf<DomeTridentEntry>()

        world.playSound(center, Sound.ITEM_TRIDENT_RIPTIDE_3, SoundCategory.HOSTILE, 2.5f, 0.9f)
        world.playSound(center, Sound.ENTITY_WARDEN_SONIC_BOOM, SoundCategory.HOSTILE, 2.0f, 1.8f)

        for (i in 0 until totalTridents) {
            val y = 0.10 + (i.toDouble() / (totalTridents - 1)) * 0.88
            val horizR = sqrt((1.0 - y * y).coerceAtLeast(0.0))
            val theta = goldenAngle * i
            val domeDir = Vector(cos(theta) * horizR, y, sin(theta) * horizR).normalize()
            val spawnLoc = center.clone().add(domeDir.clone().multiply(0.9))
            spawnLoc.setDirection(domeDir)

            val trident = world.spawn(spawnLoc, Trident::class.java, CreatureSpawnEvent.SpawnReason.CUSTOM) { t ->
                t.shooter = mannequin
                t.itemStack = tridentItem
                t.setGravity(false)
                t.isGlowing = true
                t.damage = 0.0
                t.velocity = Vector(0.0, 0.0, 0.0)
                t.pickupStatus = AbstractArrow.PickupStatus.DISALLOWED
                t.persistentDataContainer.set(MobKeys.HEROBRINE_TRIDENT, PersistentDataType.BYTE, 2)
                t.addScoreboardTag("hb_dome_charging")
                herobrineTeam?.addEntity(t)
            }
            domeEntries.add(DomeTridentEntry(trident, domeDir))
        }

        var expandTick = 0
        var expandTask: BukkitTask? = null
        expandTask = runTimer(1L, 1L) {
            expandTick++
            if (isDeadOrRemoved || !ensureLiveMannequin() || expandTick > 20) {
                cancelTask(expandTask)
                return@runTimer
            }

            val currentCenter = mannequin.location.clone().add(0.0, 1.2, 0.0)
            val radius = 0.9 + (expandTick / 20.0) * 3.3
            for ((t, dir) in domeEntries) {
                if (!t.isValid || t.isDead) continue
                val nextLoc = currentCenter.clone().add(dir.clone().multiply(radius))
                if (world.isChunkLoaded(nextLoc.blockX shr 4, nextLoc.blockZ shr 4) && nextLoc.block.isPassable) {
                    nextLoc.setDirection(dir)
                    t.teleport(nextLoc)
                    t.velocity = Vector(0.0, 0.0, 0.0)
                }
                if (expandTick % 2 == 0) {
                    t.getLocation(scratchLoc)
                    world.spawnParticle(Particle.DUST, scratchLoc, 1, 0.05, 0.05, 0.05, 0.0, redstoneDust)
                }
            }
        }

        runLater(20L) {
            if (isDeadOrRemoved) {
                domeEntries.forEach { if (it.trident.isValid) it.trident.remove() }
                return@runLater
            }

            val target = pickRandomOrSolePlayer() ?: resolveCombatTarget()
            domeEntries.filter { it.trident.isValid }.forEach { (t, _) ->
                t.velocity = Vector(0.0, 0.0, 0.0)
                t.setGravity(false)
                t.isGlowing = true
                if (target != null) {
                    val dir = target.eyeLocation.toVector().subtract(t.location.toVector())
                    if (dir.lengthSquared() > 1e-4) {
                        val rot = t.location.setDirection(dir)
                        t.setRotation(rot.yaw, rot.pitch)
                    }
                }
            }

            listOf(8L to 0.5f, 16L to 0.8f, 24L to 1.3f).forEach { (delay, pitch) ->
                runLater(delay) {
                    val p = pickRandomOrSolePlayer() ?: resolveCombatTarget() ?: return@runLater
                    p.playSound(p.location, Sound.ENTITY_EXPERIENCE_ORB_PICKUP, SoundCategory.HOSTILE, 1.0f, pitch)
                    domeEntries.filter { it.trident.isValid }.forEach { (t, _) ->
                        val dir = p.eyeLocation.toVector().subtract(t.location.toVector())
                        if (dir.lengthSquared() > 1e-4) {
                            val rot = t.location.setDirection(dir)
                            t.setRotation(rot.yaw, rot.pitch)
                        }
                        t.getLocation(scratchLoc)
                        world.spawnParticle(Particle.ELECTRIC_SPARK, scratchLoc, 2, 0.05, 0.05, 0.05, 0.01)
                    }
                }
            }

            runLater(32L) {
                val validTridents = domeEntries.map { it.trident }.filterTo(mutableListOf()) { it.isValid && !it.isDead }
                if (isDeadOrRemoved || validTridents.isEmpty()) {
                    validTridents.forEach { it.remove() }
                    return@runLater
                }

                val initialTarget = pickRandomOrSolePlayer() ?: resolveCombatTarget()
                world.playSound(mannequin.location, Sound.ITEM_TRIDENT_THROW, SoundCategory.HOSTILE, 3.0f, 0.8f)
                world.playSound(mannequin.location, Sound.ITEM_TRIDENT_THUNDER, SoundCategory.HOSTILE, 2.0f, 1.3f)

                for (t in validTridents) {
                    t.removeScoreboardTag("hb_dome_charging")
                    if (initialTarget != null) {
                        val launchDir = initialTarget.eyeLocation.toVector().subtract(t.location.toVector())
                        if (launchDir.lengthSquared() > 1e-4) {
                            t.velocity = launchDir.normalize().multiply(1.35)
                        }
                    }
                }

                var homeStep = 0
                var homeTask: BukkitTask? = null
                homeTask = runTimer(1L, 1L) {
                    homeStep++
                    val liveTarget = resolveCombatTarget()
                    validTridents.removeIf { !it.isValid || it.isDead }

                    if (isDeadOrRemoved || validTridents.isEmpty() || homeStep > 45) {
                        validTridents.forEach { t ->
                            t.getLocation(scratchLoc)
                            world.spawnParticle(Particle.ELECTRIC_SPARK, scratchLoc, 6, 0.2, 0.2, 0.2, 0.05)
                            t.remove()
                        }
                        validTridents.clear()
                        cancelTask(homeTask)
                        return@runTimer
                    }

                    val golems = cachedNearbyGolems
                    val iter = validTridents.iterator()
                    while (iter.hasNext()) {
                        val t = iter.next()
                        t.getLocation(scratchLoc)
                        if (liveTarget != null) {
                            val desired = liveTarget.eyeLocation.toVector().subtract(scratchLoc.toVector())
                            if (desired.lengthSquared() > 1e-4) {
                                desired.normalize()
                                val cur = t.velocity
                                val steered = if (cur.lengthSquared() > 1e-4) {
                                    cur.normalize().multiply(0.72).add(desired.multiply(0.28)).normalize()
                                } else {
                                    desired
                                }
                                t.velocity = steered.multiply(1.35)
                            }
                        }

                        world.spawnParticle(Particle.DUST, scratchLoc, 1, 0.05, 0.05, 0.05, 0.0, redstoneDust)

                        var hitGolem: IronGolem? = null
                        for (g in golems) {
                            if (g.isValid && g.health > 0.0) {
                                g.getLocation(scratchPlayerLoc)
                                if (scratchPlayerLoc.distanceSquared(scratchLoc) <= 3.24) {
                                    hitGolem = g
                                    break
                                }
                            }
                        }
                        if (hitGolem != null) {
                            damageOrKillGolem(hitGolem)
                            t.remove()
                            iter.remove()
                            continue
                        }

                        var hitPlayer: Player? = null
                        for (p in world.players) {
                            if (!p.isDead && (p.gameMode == GameMode.SURVIVAL || p.gameMode == GameMode.ADVENTURE)) {
                                p.getLocation(scratchPlayerLoc)
                                if (scratchPlayerLoc.distanceSquared(scratchLoc) <= 2.25) {
                                    hitPlayer = p
                                    break
                                }
                            }
                        }
                        if (hitPlayer != null) {
                            if (hitPlayer.isBlocking && isFrontalHit(hitPlayer, t)) {
                                hitPlayer.world.playSound(hitPlayer.location, Sound.ITEM_SHIELD_BLOCK, SoundCategory.PLAYERS, 1.5f, 1.0f)
                                hitPlayer.world.spawnParticle(Particle.CRIT, scratchLoc, 12, 0.25, 0.25, 0.25, 0.1)
                                val push = hitPlayer.location.toVector().subtract(scratchLoc.toVector()).setY(0.0)
                                if (push.lengthSquared() > 1e-4) push.normalize()
                                hitPlayer.velocity = hitPlayer.velocity.add(push.multiply(0.35).setY(0.15))
                            } else {
                                world.strikeLightningEffect(hitPlayer.location)
                                world.playSound(hitPlayer.location, Sound.ITEM_TRIDENT_THUNDER, SoundCategory.HOSTILE, 2.0f, 1.1f)
                                val tridentSource = DamageSource.builder(DamageType.TRIDENT)
                                    .withCausingEntity(mannequin)
                                    .withDirectEntity(t)
                                    .build()
                                hitPlayer.damage(6.0, tridentSource)
                            }
                            t.remove()
                            iter.remove()
                        }
                    }
                }
            }
        }
    }

    // ========================================================================
    // PHASE 3 FLOATING SKILL: OUTWARD-SPIRALING ENDER DRAGON LASER BEAM (ZERO-ALLOC)
    // ========================================================================

    private fun triggerPhase3DragonLaserSweep() {
        val origin = mannequin.location.clone()
        val chargeTicks = 30
        val spiralTicks = 80
        val totalTicks = chargeTicks + spiralTicks
        val groundDebrisData = Material.REDSTONE_BLOCK.createBlockData()

        world.playSound(origin, Sound.ENTITY_WARDEN_SONIC_CHARGE, SoundCategory.HOSTILE, 5.0f, 0.95f)
        world.playSound(origin, Sound.BLOCK_BELL_RESONATE, SoundCategory.HOSTILE, 4.0f, 1.2f)

        var tick = 0
        var laserTask: BukkitTask? = null
        laserTask = runTimer(1L, 1L) {
            tick++
            if (isDeadOrRemoved || !ensureLiveMannequin() || tick > totalTicks) {
                cancelTask(laserTask)
                return@runTimer
            }

            mannequin.getLocation(scratchMannequinLoc)
            val ax = scratchMannequinLoc.x
            val ay = scratchMannequinLoc.y + 1.62
            val az = scratchMannequinLoc.z

            if (tick <= chargeTicks) {
                scratchLoc.world = world
                scratchLoc.set(ax, ay, az)
                world.spawnParticle(Particle.END_ROD, scratchLoc, 8, 1.2, 1.2, 1.2, 0.05)
                if (tick % 6 == 0) {
                    world.spawnParticle(Particle.FLASH, scratchLoc, 1, 0.1, 0.1, 0.1, 0.0, Color.WHITE)
                }
                return@runTimer
            }

            val laserStep = tick - chargeTicks
            if (laserStep == 1) {
                scratchLoc.world = world
                scratchLoc.set(ax, ay, az)
                world.playSound(scratchLoc, Sound.ENTITY_WARDEN_SONIC_BOOM, SoundCategory.HOSTILE, 5.0f, 0.85f)
                world.playSound(scratchLoc, Sound.ENTITY_GENERIC_EXPLODE, SoundCategory.HOSTILE, 4.0f, 0.9f)
                world.spawnParticle(Particle.FLASH, scratchLoc, 2, 0.2, 0.2, 0.2, 0.0, Color.WHITE)
            }

            val spiralProgress = laserStep.toDouble() / spiralTicks
            val currentRadius = 2.0 + spiralProgress * 22.0
            val angleDeg = (laserStep * 16.0) % 360.0
            val angleRad = Math.toRadians(angleDeg)

            val bx = ax + cos(angleRad) * currentRadius
            val bz = az + sin(angleRad) * currentRadius
            scratchLoc.world = world
            scratchLoc.set(bx, spawnOrigin.y, bz)
            val by = findArenaGroundY(scratchLoc, spawnOrigin.y)

            val diffX = bx - ax
            val diffY = by - ay
            val diffZ = bz - az
            val totalDistSq = diffX * diffX + diffY * diffY + diffZ * diffZ
            if (totalDistSq < 1e-8) return@runTimer
            val totalDist = sqrt(totalDistSq)
            val invDist = 1.0 / totalDist
            val dirX = diffX * invDist
            val dirY = diffY * invDist
            val dirZ = diffZ * invDist

            val beamVec = Vector(diffX, diffY, diffZ)
            val rotLoc = scratchMannequinLoc.clone().setDirection(beamVec)
            mannequin.setRotation(rotLoc.yaw, rotLoc.pitch.coerceIn(-65f, 65f))
            sendHeadRotationIfChanged(scratchMannequinLoc, rotLoc.yaw, rotLoc.pitch.coerceIn(-65f, 65f))

            val colorIdx = laserStep % rainbowDustColors.size
            val c1 = rainbowDustColors[colorIdx]
            val rainbowLaserDust = preCachedBodyRainbowTransitions[colorIdx]

            var d = 0.0
            while (d <= totalDist) {
                scratchLoc.set(ax + dirX * d, ay + dirY * d, az + dirZ * d)
                world.spawnParticle(Particle.END_ROD, scratchLoc, 2, 0.06, 0.06, 0.06, 0.01)
                world.spawnParticle(Particle.DRAGON_BREATH, scratchLoc, 2, 0.1, 0.1, 0.1, 0.01, 1.0f)
                world.spawnParticle(Particle.DUST_COLOR_TRANSITION, scratchLoc, 1, 0.08, 0.08, 0.08, 0.0, rainbowLaserDust)
                d += 1.3
            }

            for (p in world.players) {
                if (p.isDead || (p.gameMode != GameMode.SURVIVAL && p.gameMode != GameMode.ADVENTURE)) continue
                p.getLocation(scratchPlayerLoc)
                val px = scratchPlayerLoc.x
                val py = scratchPlayerLoc.y
                val pz = scratchPlayerLoc.z
                val segDistSq = min(
                    pointToSegmentDistanceSquared(px, py, pz, ax, ay, az, bx, by, bz),
                    pointToSegmentDistanceSquared(px, py + p.eyeHeight, pz, ax, ay, az, bx, by, bz)
                )
                val impactSq = (px - bx) * (px - bx) + (py - by) * (py - by) + (pz - bz) * (pz - bz)
                if (segDistSq <= 4.0 || impactSq <= 5.76) {
                    inflictUnavoidableHerobrineLaserDamage(p, 4.0)
                }
            }

            for (g in cachedNearbyGolems) {
                if (!g.isValid || g.health <= 0.0) continue
                g.getLocation(scratchPlayerLoc)
                val gx = scratchPlayerLoc.x
                val gy = scratchPlayerLoc.y + 1.4
                val gz = scratchPlayerLoc.z
                val impactSq = (gx - bx) * (gx - bx) + (gy - by) * (gy - by) + (gz - bz) * (gz - bz)
                if (pointToSegmentDistanceSquared(gx, gy, gz, ax, ay, az, bx, by, bz) <= 4.0 || impactSq <= 5.76) {
                    damageOrKillGolem(g)
                }
            }

            scratchLoc.set(bx, by + 0.3, bz)
            world.spawnParticle(Particle.FLASH, scratchLoc, 1, 0.15, 0.15, 0.15, 0.0, c1)
            world.spawnParticle(Particle.EXPLOSION, scratchLoc, 2, 0.4, 0.2, 0.4, 0.0)
            world.spawnParticle(Particle.BLOCK, scratchLoc, 20, 0.6, 0.3, 0.6, 0.15, groundDebrisData)
            world.spawnParticle(Particle.GUST, scratchLoc, 2, 0.5, 0.2, 0.5, 0.0)
            scratchLoc.set(bx, by, bz)
            world.spawnParticle(Particle.DRAGON_BREATH, scratchLoc, 15, 1.0, 0.3, 1.0, 0.04, 1.0f)

            if (laserStep % 3 == 0) {
                world.playSound(scratchLoc, Sound.ENTITY_DRAGON_FIREBALL_EXPLODE, SoundCategory.HOSTILE, 2.8f, 1.2f)
                world.playSound(scratchLoc, Sound.ENTITY_GENERIC_EXPLODE, SoundCategory.HOSTILE, 2.2f, 0.9f)
                world.playSound(scratchLoc, Sound.ITEM_MACE_SMASH_GROUND, SoundCategory.HOSTILE, 2.2f, 0.85f)
            }
        }
    }

    private fun inflictUnavoidableHerobrineLaserDamage(player: Player, damage: Double) {
        player.noDamageTicks = 0
        val unblockableSource = DamageSource.builder(DamageType.SONIC_BOOM)
            .withCausingEntity(mannequin)
            .withDirectEntity(mannequin)
            .build()
        val hpBefore = player.health
        player.damage(damage, unblockableSource)
        if (player.isValid && !player.isDead && (hpBefore - player.health) < damage * 0.9) {
            val newHp = (hpBefore - damage).coerceAtLeast(0.0)
            if (newHp <= 0.0) {
                player.health = 0.0
            } else {
                player.health = newHp
                player.playHurtAnimation(0f)
                player.world.playSound(player.location, Sound.ENTITY_PLAYER_HURT, SoundCategory.PLAYERS, 1.0f, 1.0f)
            }
        }
    }

    // ========================================================================
    // CONDENSED 5-WAVE LIGHTNING CIRCLES + CENTER STRIKE + 5-POINTED STAR
    // ========================================================================

    private fun scheduleWaveThenStarCycle(startDelay: Long, applyWither: Boolean) {
        val armorIgnoreSource = DamageSource.builder(DamageType.SONIC_BOOM)
            .withCausingEntity(mannequin)
            .withDirectEntity(mannequin)
            .build()

        val waveRadii = listOf(1.5, 3.2, 5.0, 7.0, 9.5)
        waveRadii.forEachIndexed { waveIdx, radius ->
            val telegraphDelay = startDelay + waveIdx * 18L

            runLater(telegraphDelay) {
                if (isDeadOrRemoved) return@runLater
                val targetLoc = resolveCombatTarget()?.location ?: spawnOrigin
                val arenaLoc = targetLoc.clone().apply {
                    y = findArenaGroundY(this, targetLoc.y)
                }

                world.playSound(arenaLoc, Sound.BLOCK_RESPAWN_ANCHOR_CHARGE, SoundCategory.HOSTILE, 2.5f, 0.7f + waveIdx * 0.15f)
                val points = (radius * 8).toInt().coerceAtLeast(16)
                scratchLoc.world = world
                for (i in 0 until points) {
                    val angle = 2.0 * PI * i / points
                    scratchLoc.set(arenaLoc.x + cos(angle) * radius, arenaLoc.y + 0.2, arenaLoc.z + sin(angle) * radius)
                    world.spawnParticle(Particle.DUST_COLOR_TRANSITION, scratchLoc, 3, 0.1, 0.1, 0.1, 0.0, deepRedTransition)
                }
                if (waveIdx == 0) {
                    world.spawnParticle(Particle.DUST_COLOR_TRANSITION, arenaLoc.clone().add(0.0, 0.2, 0.0), 12, 0.4, 0.1, 0.4, 0.0, deepRedTransition)
                }

                runLater(10L) {
                    if (isDeadOrRemoved) return@runLater

                    if (waveIdx == 0) {
                        world.strikeLightningEffect(arenaLoc)
                        strikePlayersAndGolemsAt(arenaLoc, 2.0, armorIgnoreSource, applyWither)
                    }

                    val strikes = 6 + waveIdx * 4
                    for (i in 0 until strikes) {
                        val angle = 2.0 * PI * i / strikes
                        val sLoc = arenaLoc.clone().add(cos(angle) * radius, 0.0, sin(angle) * radius)
                        sLoc.y = findArenaGroundY(sLoc, arenaLoc.y)
                        world.strikeLightningEffect(sLoc)
                        world.spawnParticle(Particle.DUST_COLOR_TRANSITION, sLoc.clone().add(0.0, 0.5, 0.0), 20, 0.6, 0.5, 0.6, 0.0, deepRedTransition)
                        strikePlayersAndGolemsAt(sLoc, 2.2, armorIgnoreSource, applyWither)
                    }
                }
            }
        }

        runLater(startDelay + 95L) {
            if (isDeadOrRemoved) return@runLater
            val targetLoc = resolveCombatTarget()?.location ?: spawnOrigin
            val starCenter = targetLoc.clone().apply {
                y = findArenaGroundY(this, targetLoc.y)
            }
            val starPoints = buildFivePointedStarLocations(starCenter, starRadius = 8.0)

            starPoints.forEach { pt ->
                world.spawnParticle(Particle.DUST_COLOR_TRANSITION, pt.clone().add(0.0, 0.2, 0.0), 15, 0.3, 0.1, 0.3, 0.0, deepRedTransition)
            }

            starPoints.forEachIndexed { idx, strikePt ->
                runLater(10L + idx * 7L) {
                    if (isDeadOrRemoved) return@runLater
                    val groundPt = strikePt.clone()
                    groundPt.y = findArenaGroundY(groundPt, starCenter.y)

                    world.strikeLightningEffect(groundPt)
                    world.playSound(groundPt, Sound.ENTITY_LIGHTNING_BOLT_IMPACT, SoundCategory.HOSTILE, 2.0f, 1.1f)
                    world.spawnParticle(Particle.DUST_COLOR_TRANSITION, groundPt.clone().add(0.0, 0.5, 0.0), 30, 1.0, 0.6, 1.0, 0.0, deepRedTransition)
                    strikePlayersAndGolemsAt(groundPt, 2.6, armorIgnoreSource, applyWither)
                }
            }
        }
    }

    private fun strikePlayersAndGolemsAt(
        center: Location,
        radius: Double,
        source: DamageSource,
        applyWither: Boolean
    ) {
        val radiusSq = radius * radius
        for (g in cachedNearbyGolems) {
            if (g.isValid && g.health > 0.0) {
                g.getLocation(scratchLoc)
                if (scratchLoc.distanceSquared(center) <= radiusSq) {
                    damageOrKillGolem(g)
                }
            }
        }
        for (p in world.players) {
            if (!p.isDead && (p.gameMode == GameMode.SURVIVAL || p.gameMode == GameMode.ADVENTURE)) {
                p.getLocation(scratchPlayerLoc)
                if (scratchPlayerLoc.distanceSquared(center) <= radiusSq) {
                    p.damage(5.0, source)
                    if (applyWither) {
                        p.addPotionEffect(PotionEffect(PotionEffectType.WITHER, 200, 0, false, true, true))
                    }
                }
            }
        }
    }

    private fun buildFivePointedStarLocations(center: Location, starRadius: Double): List<Location> {
        val vertices = (0 until 5).map { i ->
            val angle = Math.toRadians(-90.0 + i * 72.0)
            center.clone().add(cos(angle) * starRadius, 0.0, sin(angle) * starRadius)
        }
        val starOrder = listOf(0, 2, 4, 1, 3)
        val tenPoints = mutableListOf<Location>()

        for (step in 0 until 5) {
            val vStart = vertices[starOrder[step]]
            val vEnd = vertices[starOrder[(step + 1) % 5]]
            val midpoint = vStart.clone().add(vEnd).multiply(0.5)
            tenPoints.add(vStart)
            tenPoints.add(midpoint)
        }
        return tenPoints
    }

    // ========================================================================
    // 3-SECOND DELAYED SLAM TELEGRAPH & 3x3 SLAMS
    // ========================================================================

    private fun scheduleThreeSecondDelayedSlam(fallbackTarget: Player, isPhase3: Boolean) {
        var lockedSlamLoc = (pickRandomOrSolePlayer() ?: fallbackTarget).location.clone().apply {
            y = findArenaGroundY(this, this.y)
        }

        runLater(30L) {
            if (isDeadOrRemoved || !ensureLiveMannequin()) return@runLater
            val chosen = pickRandomOrSolePlayer()
                ?: fallbackTarget.takeIf { it.world == world && it.location.distanceSquared(spawnOrigin) <= config.maxCombatDistance * config.maxCombatDistance }
            lockedSlamLoc = (chosen?.location?.clone() ?: spawnOrigin.clone()).apply {
                y = findArenaGroundY(this, this.y)
            }

            world.playSound(mannequin.location, Sound.BLOCK_RESPAWN_ANCHOR_CHARGE, SoundCategory.HOSTILE, 3.0f, 0.8f)
            world.playSound(lockedSlamLoc, Sound.BLOCK_NOTE_BLOCK_PLING, SoundCategory.HOSTILE, 2.5f, 0.6f)

            var telegraphTick = 0
            var telegraphTask: BukkitTask? = null
            telegraphTask = runTimer(1L, 2L) {
                telegraphTick += 2
                if (isDeadOrRemoved || telegraphTick >= 30) {
                    cancelTask(telegraphTask)
                    return@runTimer
                }
                scratchLoc.world = world
                for (i in 0 until 24) {
                    val angle = 2.0 * PI * i / 24
                    scratchLoc.set(lockedSlamLoc.x + cos(angle) * slamRadius, lockedSlamLoc.y + 0.15, lockedSlamLoc.z + sin(angle) * slamRadius)
                    world.spawnParticle(Particle.DUST_COLOR_TRANSITION, scratchLoc, 2, 0.05, 0.05, 0.05, 0.0, deepRedTransition)
                }
            }
        }

        runLater(60L) {
            if (isDeadOrRemoved || !ensureLiveMannequin()) {
                inPhaseSequence = false
                return@runLater
            }
            if (isPhase3) {
                executePhase3FinalSlam(lockedSlamLoc)
            } else {
                executePhase2InstantLightningSlam(lockedSlamLoc)
            }
        }
    }

    private fun executePhase3FinalSlam(targetLocation: Location) {
        if (isDeadOrRemoved || !ensureLiveMannequin()) return
        inPhaseSequence = false
        isFloatingInvulnerable = false
        isSlamming = false
        usingRangedStance = false
        stanceSwitchTicks = 0

        val slamLoc = targetLocation.clone()
        slamLoc.y = findArenaGroundY(slamLoc, targetLocation.y)

        mannequin.setGravity(true)
        mannequin.teleport(slamLoc)
        mannequin.equipment.setItemInMainHand(ItemStack(Material.NETHERITE_SWORD))

        world.strikeLightningEffect(slamLoc)
        terraformSlamArea(slamLoc, slamBlockHalfSize)

        world.playSound(slamLoc, Sound.ENTITY_LIGHTNING_BOLT_THUNDER, SoundCategory.HOSTILE, 4.0f, 0.7f)
        world.playSound(slamLoc, Sound.ITEM_MACE_SMASH_GROUND_HEAVY, SoundCategory.HOSTILE, 4.0f, 0.7f)
        world.playSound(slamLoc, Sound.ENTITY_GENERIC_EXPLODE, SoundCategory.HOSTILE, 3.0f, 0.75f)
        world.spawnParticle(Particle.EXPLOSION_EMITTER, slamLoc, 1)

        applySlamDamageInRadius(slamLoc, phase3SlamDamage, 1.3)
    }

    fun executePhase2InstantLightningSlam(impactLocation: Location) {
        if (isDeadOrRemoved || !ensureLiveMannequin()) return
        if (!isFloatingInvulnerable && !isSlamming) return

        inPhaseSequence = false
        isFloatingInvulnerable = false
        isSlamming = false
        usingRangedStance = false
        stanceSwitchTicks = 0

        val slamLoc = impactLocation.clone()
        slamLoc.y = findArenaGroundY(slamLoc, impactLocation.y)

        mannequin.setGravity(true)
        mannequin.teleport(slamLoc)
        mannequin.equipment.setItemInMainHand(ItemStack(Material.DIAMOND_SWORD))

        world.strikeLightningEffect(slamLoc)
        terraformSlamArea(slamLoc, slamBlockHalfSize)

        world.playSound(slamLoc, Sound.ENTITY_LIGHTNING_BOLT_THUNDER, SoundCategory.HOSTILE, 4.0f, 0.7f)
        world.playSound(slamLoc, Sound.ITEM_MACE_SMASH_GROUND_HEAVY, SoundCategory.HOSTILE, 4.0f, 0.7f)
        world.playSound(slamLoc, Sound.ENTITY_GENERIC_EXPLODE, SoundCategory.HOSTILE, 3.0f, 0.75f)

        world.spawnParticle(Particle.GUST_EMITTER_LARGE, slamLoc.clone().add(0.0, 0.4, 0.0), 2, 0.8, 0.2, 0.8, 0.0)
        world.spawnParticle(
            Particle.BLOCK,
            slamLoc.clone().add(0.0, 0.5, 0.0),
            60, 1.2, 0.4, 1.2, 0.15,
            Material.REDSTONE_BLOCK.createBlockData()
        )

        for (wave in 1..2) {
            val r = (slamRadius / 2.0) * wave
            runLater((wave * 2).toLong()) {
                val points = 16
                scratchLoc.world = world
                for (i in 0 until points) {
                    val angle = 2.0 * PI * i / points
                    scratchLoc.set(slamLoc.x + cos(angle) * r, slamLoc.y + 0.2, slamLoc.z + sin(angle) * r)
                    world.spawnParticle(Particle.DUST_COLOR_TRANSITION, scratchLoc, 2, 0.1, 0.05, 0.1, 0.0, deepRedTransition)
                }
            }
        }

        applySlamDamageInRadius(slamLoc, phase2SlamDamage, 1.25)
    }

    private fun performPhase1RedstoneSlam(target: Player) {
        isFloatingInvulnerable = false
        isSlamming = true
        currentTarget = target

        val slamTargetLoc = if (target.world == world &&
            target.location.distanceSquared(spawnOrigin) <= config.maxCombatDistance * config.maxCombatDistance
        ) {
            target.location.clone()
        } else {
            spawnOrigin.clone()
        }
        slamTargetLoc.y = findArenaGroundY(slamTargetLoc, slamTargetLoc.y)

        world.playSound(mannequin.location, Sound.BLOCK_RESPAWN_ANCHOR_CHARGE, SoundCategory.HOSTILE, 3.0f, 0.7f)
        world.playSound(slamTargetLoc, Sound.BLOCK_NOTE_BLOCK_PLING, SoundCategory.HOSTILE, 2.5f, 0.5f)

        var telegraphTick = 0
        var telegraphTask: BukkitTask? = null
        telegraphTask = runTimer(1L, 2L) {
            telegraphTick += 2
            if (isDeadOrRemoved || telegraphTick >= 30) {
                cancelTask(telegraphTask)
                return@runTimer
            }
            scratchLoc.world = world
            for (i in 0 until 24) {
                val angle = 2.0 * PI * i / 24
                scratchLoc.set(slamTargetLoc.x + cos(angle) * slamRadius, slamTargetLoc.y + 0.15, slamTargetLoc.z + sin(angle) * slamRadius)
                world.spawnParticle(Particle.DUST, scratchLoc, 2, 0.05, 0.05, 0.05, 0.0, redstoneDust)
            }
            val innerR = slamRadius * (1.0 - (telegraphTick / 30.0))
            for (i in 0 until 12) {
                val angle = 2.0 * PI * i / 12
                scratchLoc.set(slamTargetLoc.x + cos(angle) * innerR, slamTargetLoc.y + 0.15, slamTargetLoc.z + sin(angle) * innerR)
                world.spawnParticle(Particle.DUST, scratchLoc, 1, 0.0, 0.0, 0.0, 0.0, redstoneDust)
            }
        }

        runLater(30L) {
            if (isDeadOrRemoved || !ensureLiveMannequin()) return@runLater
            mannequin.setGravity(true)
            val plungeVec = slamTargetLoc.toVector().subtract(mannequin.location.toVector())
            mannequin.velocity = plungeVec.multiply(0.18).setY(-1.4)

            runLater(10L) {
                if (isDeadOrRemoved || !ensureLiveMannequin()) return@runLater
                mannequin.teleport(slamTargetLoc)
                isSlamming = false
                usingRangedStance = false
                stanceSwitchTicks = 0
                mannequin.equipment.setItemInMainHand(ItemStack(Material.IRON_SWORD))

                terraformSlamArea(slamTargetLoc, slamBlockHalfSize)

                world.playSound(slamTargetLoc, Sound.ITEM_MACE_SMASH_GROUND_HEAVY, SoundCategory.HOSTILE, 3.5f, 0.75f)
                world.playSound(slamTargetLoc, Sound.ENTITY_GENERIC_EXPLODE, SoundCategory.HOSTILE, 2.5f, 0.8f)

                world.spawnParticle(Particle.GUST_EMITTER_LARGE, slamTargetLoc.clone().add(0.0, 0.4, 0.0), 2, 0.8, 0.2, 0.8, 0.0)
                world.spawnParticle(Particle.DUST_PLUME, slamTargetLoc.clone().add(0.0, 0.2, 0.0), 45, 1.2, 0.3, 1.2, 0.06)
                world.spawnParticle(
                    Particle.BLOCK,
                    slamTargetLoc.clone().add(0.0, 0.5, 0.0),
                    60, 1.2, 0.4, 1.2, 0.15,
                    Material.REDSTONE_BLOCK.createBlockData()
                )

                for (wave in 1..2) {
                    val r = (slamRadius / 2.0) * wave
                    runLater((wave * 2).toLong()) {
                        val points = 16
                        scratchLoc.world = world
                        for (i in 0 until points) {
                            val angle = 2.0 * PI * i / points
                            scratchLoc.set(slamTargetLoc.x + cos(angle) * r, slamTargetLoc.y + 0.2, slamTargetLoc.z + sin(angle) * r)
                            world.spawnParticle(Particle.DUST, scratchLoc, 2, 0.1, 0.05, 0.1, 0.0, redstoneDust)
                        }
                    }
                }

                applySlamDamageInRadius(slamTargetLoc, phase1SlamDamage, 1.1)
            }
        }
    }

    private fun applySlamDamageInRadius(slamLoc: Location, damage: Double, knockbackScale: Double) {
        val radiusSq = slamRadius * slamRadius
        val unblockableSource = DamageSource.builder(DamageType.SONIC_BOOM)
            .withCausingEntity(mannequin)
            .withDirectEntity(mannequin)
            .build()

        slamLoc.getNearbyLivingEntities(slamRadius, 3.5, slamRadius).forEach { victim ->
            if (victim == mannequin) return@forEach
            if (victim.persistentDataContainer.has(MobKeys.HEROBRINE_MINION, PersistentDataType.BYTE)) return@forEach
            if (victim is Player && (victim.isDead || (victim.gameMode != GameMode.SURVIVAL && victim.gameMode != GameMode.ADVENTURE))) {
                return@forEach
            }

            victim.getLocation(scratchPlayerLoc)
            val dx = scratchPlayerLoc.x - slamLoc.x
            val dz = scratchPlayerLoc.z - slamLoc.z
            if ((dx * dx + dz * dz) <= radiusSq) {
                if (victim is IronGolem) {
                    damageOrKillGolem(victim)
                    return@forEach
                }
                victim.damage(damage, unblockableSource)

                val kb = Vector(dx, 0.0, dz)
                if (kb.lengthSquared() > 1e-4) kb.normalize() else kb.setX(1.0)
                victim.velocity = victim.velocity.add(kb.multiply(knockbackScale).setY(0.55))
            }
        }
    }

    private fun terraformSlamArea(center: Location, halfSize: Int) {
        val cx = center.blockX
        val cy = center.blockY
        val cz = center.blockZ
        val minY = world.minHeight
        val maxY = world.maxHeight - 1

        for (x in -halfSize..halfSize) {
            val bx = cx + x
            for (z in -halfSize..halfSize) {
                val bz = cz + z
                if (!world.isChunkLoaded(bx shr 4, bz shr 4)) continue

                for (dy in -2..1) {
                    val by = (cy + dy).coerceIn(minY, maxY)
                    val ground = world.getBlockAt(bx, by, bz)
                    if (ground.type == Material.GRASS_BLOCK ||
                        ground.type == Material.MYCELIUM ||
                        ground.type == Material.PODZOL
                    ) {
                        ground.type = Material.DIRT
                    }
                }

                for (dy in -1..4) {
                    val by = (cy + dy).coerceIn(minY, maxY)
                    val b = world.getBlockAt(bx, by, bz)
                    if (isBreakableFoliage(b)) {
                        b.breakNaturally()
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
    // ENDER-DRAGON STYLE DEATH ANIMATION + NON-PLAYER KILLER SUPPORT
    // ========================================================================

    private fun resolveKillerInfo(killer: Entity?): KillerInfo {
        if (killer == null) {
            return KillerInfo("An unknown force", null, null)
        }
        if (killer is Player) {
            return KillerInfo(killer.name, killer.uniqueId, EntityType.PLAYER)
        }
        if (plugin.dreadnoughtManager.isDreadnoughtEntity(killer)) {
            return KillerInfo("Dreadnought Golem", null, EntityType.IRON_GOLEM)
        }

        val customMobId = killer.persistentDataContainer.get(MobKeys.MOB_ID, PersistentDataType.STRING)
        val bossTitle = when (customMobId) {
            "the_wither" -> "The Wither"
            "ender_dragon" -> "The Ender Dragon"
            "the_warden" -> "The Warden"
            "the_traveller" -> "The Traveller"
            "giant" -> "The Giant"
            "world_slime" -> "The World Slime"
            "magma_core" -> "The Magma Core"
            else -> null
        }
        if (bossTitle != null) {
            return KillerInfo(bossTitle, null, killer.type)
        }

        val customName = killer.customName()
        if (customName != null) {
            val plain = PlainTextComponentSerializer.plainText().serialize(customName).trim()
            if (plain.isNotEmpty()) {
                return KillerInfo(plain, null, killer.type)
            }
        }

        val formattedType = killer.type.name
            .lowercase()
            .split("_")
            .joinToString(" ") { word -> word.replaceFirstChar { it.uppercase() } }
        val article = if (formattedType.firstOrNull()?.uppercaseChar() in setOf('A', 'E', 'I', 'O', 'U')) "An" else "A"
        return KillerInfo("$article $formattedType", null, killer.type)
    }

    fun triggerDeathAnimation(killer: Entity?) {
        if (isDyingAnimation || isDeadOrRemoved) return
        isDyingAnimation = true
        isFloatingInvulnerable = true
        inPhaseSequence = false

        val killerInfo = resolveKillerInfo(killer)

        ensureLiveMannequin()
        tasks.toList().forEach { it.cancel() }
        tasks.clear()
        activeSteves.forEach { if (it.mannequin.isValid) it.mannequin.remove() }
        activeSteves.clear()

        if (!mannequin.isValid || mannequin.health <= 0.0) {
            completeHerobrineDeath(mannequin.location.clone(), killerInfo, killEntity = false)
            return
        }

        mannequin.health = 1.0
        mannequin.setGravity(false)
        mannequin.setInvulnerable(true)
        mannequin.equipment.setItemInMainHand(ItemStack(Material.AIR))

        val baseGroundLoc = mannequin.location.clone()
        baseGroundLoc.y = findArenaGroundY(baseGroundLoc, spawnOrigin.y)
        world.playSound(baseGroundLoc, Sound.ENTITY_ENDER_DRAGON_DEATH, SoundCategory.HOSTILE, 5.0f, 0.85f)

        var lastAscendLoc = mannequin.location.clone()
        var tick = 0
        var deathTask: BukkitTask? = null
        deathTask = runTimer(1L, 1L) {
            tick++
            if (!ensureLiveMannequin() || tick >= 120) {
                cancelTask(deathTask)
                if (mannequin.isValid) {
                    lastAscendLoc = mannequin.location.clone()
                }
                completeHerobrineDeath(lastAscendLoc, killerInfo, killEntity = true)
                return@runTimer
            }

            val nextLoc = mannequin.location.add(0.0, 0.06, 0.0)
            nextLoc.yaw += 14f
            nextLoc.pitch = -35f
            mannequin.teleport(nextLoc)
            lastAscendLoc = nextLoc.clone()
            HerobrinePacketController.broadcastHeadRotationNearby(
                mannequin.entityId,
                world,
                nextLoc.x,
                nextLoc.y,
                nextLoc.z,
                9216.0,
                nextLoc.yaw,
                nextLoc.pitch,
                scratchPlayerLoc
            )

            if (tick % 6 == 0) {
                val lx = baseGroundLoc.x + Random.nextDouble(-14.0, 14.0)
                val lz = baseGroundLoc.z + Random.nextDouble(-14.0, 14.0)
                val strikeCandidate = Location(world, lx, baseGroundLoc.y, lz)
                strikeCandidate.y = findArenaGroundY(strikeCandidate, baseGroundLoc.y)
                world.strikeLightningEffect(strikeCandidate)
            }

            if (tick % 2 == 0) {
                tickPhaseArenaAura(baseGroundLoc)
            }

            if (tick == 85) {
                mannequin.isGlowing = true
                herobrineTeam?.color(NamedTextColor.WHITE)
                mannequin.customName("<bold><white>Herobrine</white></bold>".mm())
                plugin.bossBarManager.updateBarAppearance(
                    mannequin,
                    titleMiniMessage = "<bold><white>Herobrine</white></bold>",
                    color = BossBar.Color.WHITE
                )
            }

            if (tick >= 85) {
                val pLoc = nextLoc.clone().add(0.0, 1.0, 0.0)
                world.spawnParticle(Particle.END_ROD, pLoc, 15, 0.6, 0.8, 0.6, 0.15)
                world.spawnParticle(Particle.FLASH, pLoc, 1, 0.0, 0.0, 0.0, 0.0, Color.WHITE)
            }
        }
    }

    fun completeImmediateDeathFromEntityDeathEvent(killer: Entity?) {
        if (isDyingAnimation || isDeadOrRemoved) return
        isDyingAnimation = true
        val killerInfo = resolveKillerInfo(killer)
        completeHerobrineDeath(mannequin.location.clone(), killerInfo, killEntity = false)
    }

    private fun completeHerobrineDeath(finalAscensionLoc: Location, killerInfo: KillerInfo, killEntity: Boolean) {
        try {
            world.playSound(finalAscensionLoc, Sound.ENTITY_GENERIC_EXPLODE, SoundCategory.HOSTILE, 4.0f, 0.7f)
            world.playSound(finalAscensionLoc, Sound.UI_TOAST_CHALLENGE_COMPLETE, SoundCategory.PLAYERS, 2.0f, 1.0f)
            world.spawnParticle(Particle.EXPLOSION_EMITTER, finalAscensionLoc, 2)
            world.spawnParticle(Particle.FLASH, finalAscensionLoc, 4, 0.0, 0.0, 0.0, 0.0, Color.WHITE)
            world.spawnParticle(Particle.END_ROD, finalAscensionLoc, 200, 2.0, 2.0, 2.0, 0.35)

            val dropFloorY = findArenaGroundY(finalAscensionLoc, spawnOrigin.y)
            val dropLoc = Location(world, finalAscensionLoc.x, dropFloorY + 0.8, finalAscensionLoc.z)

            // Defer night bosses (Traveller & Giant) for 3 days for all nearby participants & killer
            val deferred = HashSet<Player>()
            killerInfo.playerUuid?.let { Bukkit.getPlayer(it)?.let { p -> deferred.add(p) } }
            for (p in world.players) {
                p.getLocation(scratchPlayerLoc)
                if (scratchPlayerLoc.distanceSquared(dropLoc) <= 4096.0) { // 64^2
                    deferred.add(p)
                }
            }
            deferred.forEach { plugin.travellerManager.deferNaturalBossesForThreeDays(it) }

            val rewards = listOf(
                ItemStack(Material.ENCHANTED_GOLDEN_APPLE, 32),
                plugin.herobrineManager.createHerosTunneler()
            )
            for (stack in rewards) {
                world.dropItemNaturally(dropLoc, stack) { item ->
                    item.isGlowing = true
                    item.isUnlimitedLifetime = true
                    MobDropProtectionListener.protectDrop(item)
                    item.velocity = Vector(0.0, 0.35, 0.0)
                }
            }

            ExperienceUtil.spawnLevelOrbs(dropLoc, levels = config.expLevelsDropped, orbCount = 30)

            Bukkit.broadcast("<white>${killerInfo.displayName} has slain Herobrine.</white>".mm())
            DiscordSrvHook.sendHerobrineSlainByEntity(
                killerName = killerInfo.displayName,
                playerUuid = killerInfo.playerUuid,
                entityType = killerInfo.entityType
            )

            Bukkit.getScheduler().runTaskLater(plugin, Runnable {
                Bukkit.broadcast("<yellow>Herobrine has left the game.</yellow>".mm())
                DiscordSrvHook.sendLeaveMessage()
                HerobrinePacketController.broadcastTablistRemove(tablistUuid)
            }, 20L)
        } finally {
            forceCleanup(killEntity = killEntity, removeTablistImmediately = false)
            plugin.herobrineManager.activeFights.remove(mannequinId)
        }
    }

    // ========================================================================
    // DAMAGE, ARENA FLOOR FINDER & PHASE CHECKS
    // ========================================================================

    fun onDamaged(damageAmount: Double, attacker: Player?) {
        if (isDyingAnimation || isDeadOrRemoved) return
        if (attacker != null) {
            currentTarget = attacker
        }

        if (currentPhase == 1 && mannequin.health <= config.phase2Threshold) {
            enterPhase2()
            return
        }

        if (currentPhase == 2 && mannequin.health <= config.phase3Threshold) {
            enterPhase3()
            return
        }

        if (!isFloatingInvulnerable && !isSlamming) {
            damageSinceLastSteveWave += damageAmount
            if (damageSinceLastSteveWave >= 100.0) {
                damageSinceLastSteveWave = 0.0
                enterFloatingInvulnerableState(spawnSteves = true)
            }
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

    private fun findArenaGroundY(loc: Location, referenceY: Double = spawnOrigin.y): Double {
        val bx = floor(loc.x).toInt()
        val bz = floor(loc.z).toInt()
        if (!world.isChunkLoaded(bx shr 4, bz shr 4)) return referenceY

        val baseY = referenceY.toInt()
        val minY = world.minHeight + 1
        val maxY = world.maxHeight - 2

        for (dy in 5 downTo -12) {
            val y = (baseY + dy).coerceIn(minY, maxY)
            val ground = world.getBlockAt(bx, y - 1, bz)
            val feet = world.getBlockAt(bx, y, bz)
            val head = world.getBlockAt(bx, y + 1, bz)
            if (ground.type.isSolid && !ground.isLiquid && feet.isPassable && head.isPassable) {
                return y.toDouble()
            }
        }
        return referenceY
    }

    private fun collectSurvivalPlayersWithin(center: Location, radius: Double): List<Player> {
        val radiusSq = radius * radius
        val result = mutableListOf<Player>()
        for (p in world.players) {
            if (!p.isDead && (p.gameMode == GameMode.SURVIVAL || p.gameMode == GameMode.ADVENTURE)) {
                p.getLocation(scratchPlayerLoc)
                if (scratchPlayerLoc.distanceSquared(center) <= radiusSq) {
                    result.add(p)
                }
            }
        }
        return result
    }

    private fun pickRandomOrSolePlayer(): Player? {
        val maxDistSq = config.maxCombatDistance * config.maxCombatDistance
        val followSq = config.followRange * config.followRange
        mannequin.getLocation(scratchMannequinLoc)
        val candidates = mutableListOf<Player>()

        for (p in world.players) {
            if (!p.isDead && (p.gameMode == GameMode.SURVIVAL || p.gameMode == GameMode.ADVENTURE)) {
                p.getLocation(scratchPlayerLoc)
                if (scratchPlayerLoc.distanceSquared(scratchMannequinLoc) <= followSq &&
                    scratchPlayerLoc.distanceSquared(spawnOrigin) <= maxDistSq
                ) {
                    candidates.add(p)
                }
            }
        }
        return if (candidates.isNotEmpty()) candidates.random() else null
    }

    private fun resolveSummonerOrNearest(): Player? {
        val maxDistSq = config.maxCombatDistance * config.maxCombatDistance
        summonerId?.let { id ->
            val p = Bukkit.getPlayer(id)
            if (p != null && p.isOnline && !p.isDead && p.world == world &&
                p.location.distanceSquared(spawnOrigin) <= maxDistSq
            ) {
                return p
            }
        }
        return pickRandomOrSolePlayer()
    }

    private fun resolveCombatTarget(): Player? {
        val maxDistSq = config.maxCombatDistance * config.maxCombatDistance
        val cur = currentTarget
        if (cur != null && cur.isOnline && !cur.isDead && cur.world == world &&
            (cur.gameMode == GameMode.SURVIVAL || cur.gameMode == GameMode.ADVENTURE) &&
            cur.location.distanceSquared(spawnOrigin) <= maxDistSq
        ) {
            return cur
        }
        val next = pickRandomOrSolePlayer()
        currentTarget = next
        return next
    }

    private fun faceLocation(targetLocation: Location) {
        mannequin.getLocation(scratchMannequinLoc)
        val dx = targetLocation.x - scratchMannequinLoc.x
        val dy = targetLocation.y - (scratchMannequinLoc.y + 1.62)
        val dz = targetLocation.z - scratchMannequinLoc.z
        val horizSq = dx * dx + dz * dz
        if (horizSq + dy * dy > 1e-4) {
            val yaw = Math.toDegrees(kotlin.math.atan2(-dx, dz)).toFloat()
            val pitch = Math.toDegrees(-kotlin.math.atan2(dy, sqrt(horizSq))).toFloat().coerceIn(-45f, 45f)
            mannequin.setRotation(yaw, pitch)
            sendHeadRotationIfChanged(scratchMannequinLoc, yaw, pitch)
        }
    }

    private fun sendHeadRotationIfChanged(mLoc: Location, yaw: Float, pitch: Float) {
        if (!lastSentHeadYaw.isNaN() &&
            abs(yaw - lastSentHeadYaw) < 0.5f &&
            abs(pitch - lastSentHeadPitch) < 0.5f
        ) {
            return
        }
        lastSentHeadYaw = yaw
        lastSentHeadPitch = pitch
        HerobrinePacketController.broadcastHeadRotationNearby(
            mannequin.entityId,
            world,
            mLoc.x,
            mLoc.y,
            mLoc.z,
            4096.0,
            yaw,
            pitch,
            scratchPlayerLoc
        )
    }

    fun onKilledByPlayer(killer: Player?) {
        triggerDeathAnimation(killer)
    }

    fun forceCleanup(killEntity: Boolean, removeTablistImmediately: Boolean = true) {
        isDeadOrRemoved = true
        inPhaseSequence = false
        tasks.toList().forEach { it.cancel() }
        tasks.clear()
        lastGolemSwingTick.clear()
        cachedNearbyGolems = emptyList()

        world.setStorm(false)
        world.isThundering = false
        if (wasAdvanceTime) {
            world.setGameRule(GameRules.ADVANCE_TIME, true)
        }
        world.fullTime = savedFullTime

        herobrineTeam?.unregister()
        herobrineTeam = null
        steveTeam?.unregister()
        steveTeam = null

        activeSteves.forEach { if (it.mannequin.isValid) it.mannequin.remove() }
        activeSteves.clear()

        for (ent in world.getEntitiesByClasses(Mannequin::class.java, Guardian::class.java, Trident::class.java)) {
            val pdc = ent.persistentDataContainer
            if (pdc.has(MobKeys.HEROBRINE_MINION, PersistentDataType.BYTE) ||
                pdc.has(MobKeys.HEROBRINE_TRIDENT, PersistentDataType.BYTE)
            ) {
                ent.remove()
            }
        }

        if (::mannequinId.isInitialized) {
            plugin.bossBarManager.unregisterById(mannequinId)
            if (killEntity) {
                if (::mannequin.isInitialized && mannequin.isValid) {
                    mannequin.remove()
                } else {
                    (Bukkit.getEntity(mannequinId) as? Mannequin)?.remove()
                }
            }
        }
        if (removeTablistImmediately) {
            HerobrinePacketController.broadcastTablistRemove(tablistUuid)
        }
    }

    private fun runLater(delay: Long, action: () -> Unit): BukkitTask {
        lateinit var task: BukkitTask
        task = Bukkit.getScheduler().runTaskLater(plugin, Runnable {
            try {
                if (!isDeadOrRemoved) action()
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
}