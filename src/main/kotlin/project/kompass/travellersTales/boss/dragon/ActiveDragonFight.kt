package project.kompass.travellersTales.boss.dragon

import net.kyori.adventure.bossbar.BossBar
import org.bukkit.*
import org.bukkit.attribute.Attribute
import org.bukkit.boss.BarColor
import org.bukkit.boss.BarFlag
import org.bukkit.boss.BarStyle
import org.bukkit.damage.DamageSource
import org.bukkit.damage.DamageType
import org.bukkit.entity.*
import org.bukkit.event.entity.CreatureSpawnEvent
import org.bukkit.inventory.EquipmentSlot
import org.bukkit.inventory.ItemStack
import org.bukkit.persistence.PersistentDataType
import org.bukkit.potion.PotionEffect
import org.bukkit.potion.PotionEffectType
import org.bukkit.scheduler.BukkitTask
import org.bukkit.scoreboard.Team
import org.bukkit.util.Vector
import project.kompass.travellersTales.TravellersTales
import project.kompass.travellersTales.registry.MobKeys
import project.kompass.travellersTales.util.BossKillTracker
import project.kompass.travellersTales.util.ExperienceUtil
import project.kompass.travellersTales.util.mm
import java.util.UUID
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

class ActiveDragonFight(
    private val plugin: TravellersTales,
    var dragon: EnderDragon,
    var config: DragonConfig
) {
    private enum class SlamMode {
        DIRECT,
        NON_DIRECT,
        MULTI_NORMAL,
        MULTI_RANDOM
    }

    private enum class CycleAttack {
        DIRECT_SLAM,
        NON_DIRECT_SLAM,
        MULTI_DRAGON_SLAM_NORMAL,
        MULTI_DRAGON_SLAM_RANDOM,
        FIREBALL,
        DRAGON_BEAM,
        PERCH_1_SLAM,
        PERCH_2_SLAMS,
        PERCH_P4,
        PERCH_P5
    }

    private enum class TotemCycleAttack {
        SHOCKWAVE,
        DRAGON_BEAM
    }

    val dragonId: UUID = dragon.uniqueId
    val world: World
        get() = dragon.world

    private val tasks = HashSet<BukkitTask>()
    private val portalCenter: Location = Location(dragon.world, 0.5, 80.0, 0.5)
    private val endStoneData = Material.END_STONE.createBlockData()

    var currentHealth: Double = config.maxHealth
        private set

    var currentPhase: DragonPhaseType = DragonPhaseType.VOID
        private set

    private var dragonTeam: Team? = null
    private var inAttackSequence: Boolean = false
    private var isPerchedNow: Boolean = false
    private var isPerformingPerchHop: Boolean = false
    private var isFiringTotemBeam: Boolean = false
    private var allCrystalsDestroyed: Boolean = false
    private var cycleStepIndex: Int = 0
    private var totemCycleIndex: Int = 0
    private var lastCycleStepMillis: Long = 0L
    private var attackGeneration: Int = 0

    var inTotemClimax: Boolean = false
        private set
    var isTotemAscending: Boolean = false
        private set
    private var totemPopped: Boolean = false
    var hasDied: Boolean = false
        private set

    private var totemHoverLocation: Location? = null
    private var totemRepulseTimerTicks: Int = 0

    val spikePillars = listOf(
        Vector(42.0, 110.0, 0.0),
        Vector(33.0, 110.0, -25.0),
        Vector(12.0, 110.0, -40.0),
        Vector(-13.0, 110.0, -40.0),
        Vector(-34.0, 110.0, -25.0),
        Vector(-42.0, 110.0, -1.0),
        Vector(-34.0, 110.0, 24.0),
        Vector(-13.0, 110.0, 39.0),
        Vector(12.0, 110.0, 39.0),
        Vector(33.0, 110.0, 24.0)
    )

    fun start(preserveCurrentHealth: Boolean = false) {
        plugin.bossBarManager.unregisterById(dragonId)
        allCrystalsDestroyed = world.getEntitiesByClass(EnderCrystal::class.java).none { it.isValid && !it.isDead }

        setupTeam()
        configureDragonEntity(preserveCurrentHealth)
        syncNativeBossBar()
        setupCagedTowerPhantoms()
        scheduleCoreLoops()
    }

    fun onAllCrystalsDestroyed() {
        if (!allCrystalsDestroyed) {
            allCrystalsDestroyed = true
            cycleStepIndex = 0
        }
    }

    fun rebindDragon(loadedDragon: EnderDragon) {
        val wasUnloaded = !this.dragon.isValid
        this.dragon = loadedDragon
        plugin.bossBarManager.unregisterById(loadedDragon.uniqueId)
        loadedDragon.getAttribute(Attribute.SCALE)?.baseValue = 1.8
        dragonTeam?.addEntity(loadedDragon)
        syncNativeBossBar()

        if (wasUnloaded && !hasDied && !inTotemClimax) {
            attackGeneration++
            inAttackSequence = false
            isPerchedNow = false
            isPerformingPerchHop = false
            loadedDragon.phase = EnderDragon.Phase.CIRCLING
        }
    }

    private fun ensureLiveDragon(): Boolean {
        if (dragon.isValid) return true
        val live = Bukkit.getEntity(dragonId) as? EnderDragon
        if (live != null && live.isValid) {
            rebindDragon(live)
            return true
        }
        return false
    }

    private fun setupTeam() {
        val scoreboard = Bukkit.getScoreboardManager().mainScoreboard
        scoreboard.getTeam("EnderDragon")?.unregister()
        dragonTeam = scoreboard.registerNewTeam("EnderDragon").apply {
            setAllowFriendlyFire(false)
            setOption(Team.Option.NAME_TAG_VISIBILITY, Team.OptionStatus.NEVER)
            color(currentPhase.teamColor)
            addEntity(dragon)
        }
    }

    private fun configureDragonEntity(preserveCurrentHealth: Boolean) {
        val savedHealth = if (preserveCurrentHealth) {
            dragon.persistentDataContainer.get(MobKeys.BOSS_CUSTOM_HEALTH, PersistentDataType.DOUBLE)
                ?: config.maxHealth
        } else {
            config.maxHealth
        }

        currentHealth = savedHealth.coerceIn(1.0, config.maxHealth)
        dragon.persistentDataContainer.set(MobKeys.MOB_ID, PersistentDataType.STRING, "ender_dragon")
        dragon.persistentDataContainer.set(MobKeys.BOSS_CUSTOM_HEALTH, PersistentDataType.DOUBLE, currentHealth)

        val maxVanillaCap = 1024.0
        dragon.getAttribute(Attribute.MAX_HEALTH)?.baseValue = maxVanillaCap
        dragon.health = ((currentHealth / config.maxHealth) * maxVanillaCap).coerceIn(1.0, maxVanillaCap)
        dragon.getAttribute(Attribute.FOLLOW_RANGE)?.baseValue = config.followRange
        dragon.getAttribute(Attribute.KNOCKBACK_RESISTANCE)?.baseValue = 300.0
        dragon.getAttribute(Attribute.SCALE)?.baseValue = 1.8 // 0.8x larger than vanilla (1.0 + 0.8)

        if (!totemPopped) {
            dragon.equipment.setItemInMainHand(ItemStack(Material.TOTEM_OF_UNDYING))
            dragon.equipment.setDropChance(EquipmentSlot.HAND, 0f)
        }

        val resolvedPhase = when {
            currentHealth > config.phase2Threshold -> DragonPhaseType.VOID
            currentHealth > config.phase3Threshold -> DragonPhaseType.CRIMSON
            currentHealth > config.phase4Threshold -> DragonPhaseType.ICHOR
            else -> DragonPhaseType.ENDER
        }
        updatePhase(resolvedPhase)
    }

    fun syncNativeBossBar() {
        val title = config.phaseTitles[currentPhase] ?: currentPhase.defaultTitle
        if (dragon.isValid) {
            dragon.customName(title.mm())
        }

        val nativeBar = world.enderDragonBattle?.bossBar ?: return
        nativeBar.isVisible = config.barEnabled && !hasDied
        nativeBar.color = when (currentPhase.barColor) {
            BossBar.Color.PURPLE -> BarColor.PURPLE
            BossBar.Color.RED -> BarColor.RED
            BossBar.Color.PINK -> BarColor.PINK
            BossBar.Color.BLUE -> BarColor.BLUE
            BossBar.Color.GREEN -> BarColor.GREEN
            BossBar.Color.YELLOW -> BarColor.YELLOW
            BossBar.Color.WHITE -> BarColor.WHITE
        }
        nativeBar.style = when (config.barStyle) {
            BossBar.Overlay.PROGRESS -> BarStyle.SOLID
            BossBar.Overlay.NOTCHED_6 -> BarStyle.SEGMENTED_6
            BossBar.Overlay.NOTCHED_10 -> BarStyle.SEGMENTED_10
            BossBar.Overlay.NOTCHED_12 -> BarStyle.SEGMENTED_12
            BossBar.Overlay.NOTCHED_20 -> BarStyle.SEGMENTED_20
        }
        if (config.darkenSky) {
            nativeBar.addFlag(BarFlag.DARKEN_SKY)
        } else {
            nativeBar.removeFlag(BarFlag.DARKEN_SKY)
        }
        nativeBar.progress = (currentHealth / config.maxHealth).coerceIn(0.0, 1.0)
    }

    fun applyDamage(amount: Double, attacker: Player? = null): Boolean {
        if (hasDied || isTotemAscending) return false

        // In Phase 6 (Totem Climax), a single melee hit from a player finishes the dragon!
        if (inTotemClimax && totemPopped) {
            currentHealth = 0.0
            dragon.persistentDataContainer.set(MobKeys.BOSS_CUSTOM_HEALTH, PersistentDataType.DOUBLE, 0.0)
            onDeath(attacker)
            return true
        }

        currentHealth = (currentHealth - amount).coerceAtLeast(0.0)
        dragon.persistentDataContainer.set(MobKeys.BOSS_CUSTOM_HEALTH, PersistentDataType.DOUBLE, currentHealth)

        if (currentHealth <= 0.0 && !totemPopped) {
            popTotemAndAscendCenter()
            return false
        }

        val visualHealth = ((currentHealth / config.maxHealth) * 1024.0).coerceIn(1.0, 1024.0)
        if (dragon.isValid) {
            dragon.health = visualHealth
        }
        syncNativeBossBar()
        checkPhaseTransitions()

        if (currentHealth <= 0.0 && totemPopped) {
            onDeath(attacker)
            return true
        }

        return false
    }

    private fun checkPhaseTransitions() {
        if (inTotemClimax) return
        when {
            currentHealth > config.phase2Threshold -> {
                if (currentPhase != DragonPhaseType.VOID) updatePhase(DragonPhaseType.VOID)
            }
            currentHealth in (config.phase3Threshold + 0.1)..config.phase2Threshold -> {
                if (currentPhase != DragonPhaseType.CRIMSON) updatePhase(DragonPhaseType.CRIMSON)
            }
            currentHealth in (config.phase4Threshold + 0.1)..config.phase3Threshold -> {
                if (currentPhase != DragonPhaseType.ICHOR) updatePhase(DragonPhaseType.ICHOR)
            }
            currentHealth <= config.phase4Threshold -> {
                if (currentPhase != DragonPhaseType.ENDER) updatePhase(DragonPhaseType.ENDER)
            }
        }
    }

    private fun updatePhase(phase: DragonPhaseType) {
        if (currentPhase != phase) {
            cycleStepIndex = 0
        }
        currentPhase = phase
        dragon.isGlowing = true
        dragonTeam?.color(phase.teamColor)

        world.spawnParticle(
            Particle.DUST_COLOR_TRANSITION,
            dragon.location.add(0.0, 2.5, 0.0),
            120, 2.5, 2.5, 2.5, 0.2,
            dynamicDustTransition()
        )
        world.spawnParticle(phase.accentParticle, dragon.location.add(0.0, 2.5, 0.0), 60, 1.8, 1.8, 1.8, 0.1)
        syncNativeBossBar()
    }

    fun onDragonAttackHit(target: Player, damageDealt: Double) {
        when (currentPhase) {
            DragonPhaseType.VOID -> {
                target.addPotionEffect(
                    PotionEffect(PotionEffectType.LEVITATION, config.levitationTicks.coerceAtMost(60), 0, false, true, true)
                )
            }
            DragonPhaseType.CRIMSON -> {
                target.addPotionEffect(
                    PotionEffect(PotionEffectType.WITHER, config.witherTicks.coerceAtMost(140), 0, false, true, true)
                )
            }
            DragonPhaseType.ICHOR -> {
                val healAmount = (damageDealt * config.lifestealMultiplier).coerceAtMost(20.0)
                currentHealth = (currentHealth + healAmount).coerceAtMost(config.maxHealth)
                dragon.persistentDataContainer.set(MobKeys.BOSS_CUSTOM_HEALTH, PersistentDataType.DOUBLE, currentHealth)
                val visualHealth = ((currentHealth / config.maxHealth) * 1024.0).coerceIn(1.0, 1024.0)
                dragon.health = visualHealth
                syncNativeBossBar()
                world.spawnParticle(Particle.HEART, dragon.location.add(0.0, 2.5, 0.0), 12, 1.8, 1.8, 1.8, 0.1)
                world.playSound(dragon.location, Sound.ENTITY_PLAYER_BURP, SoundCategory.HOSTILE, 1.5f, 0.5f)
            }
            DragonPhaseType.ENDER -> {}
        }
    }

    // ========================================================================
    // DYNAMIC COLOR & PARTICLE PALETTE HELPERS
    // ========================================================================

    private fun blendColor(a: Color, b: Color, t: Double): Color {
        val clamped = t.coerceIn(0.0, 1.0)
        val r = (a.red + (b.red - a.red) * clamped).toInt().coerceIn(0, 255)
        val g = (a.green + (b.green - a.green) * clamped).toInt().coerceIn(0, 255)
        val bl = (a.blue + (b.blue - a.blue) * clamped).toInt().coerceIn(0, 255)
        return Color.fromRGB(r, g, bl)
    }

    private fun getDynamicPaletteForCurrentState(): List<Color> {
        if (inTotemClimax) {
            return listOf(
                Color.fromRGB(46, 204, 113),  // Totem Emerald
                Color.fromRGB(250, 204, 21),  // Totem Gold
                Color.fromRGB(168, 85, 247),  // Ender Amethyst
                Color.fromRGB(255, 255, 255)  // Pure Flash White
            )
        }
        return when (currentPhase) {
            DragonPhaseType.VOID -> listOf(
                Color.fromRGB(168, 85, 247),  // Amethyst Void
                Color.fromRGB(217, 70, 239),  // Neon Fuchsia
                Color.fromRGB(76, 29, 149)    // Deep Violet
            )
            DragonPhaseType.CRIMSON -> listOf(
                Color.fromRGB(239, 68, 68),   // Crimson Red
                Color.fromRGB(249, 115, 22),  // Blaze Orange
                Color.fromRGB(250, 204, 21)   // Ember Gold
            )
            DragonPhaseType.ICHOR -> listOf(
                Color.fromRGB(236, 72, 153),  // Ichor Pink
                Color.fromRGB(251, 191, 36),  // Amber Gold
                Color.fromRGB(190, 24, 93)    // Deep Rose
            )
            DragonPhaseType.ENDER -> listOf(
                Color.fromRGB(88, 28, 135),   // Deep Void Obsidian
                Color.fromRGB(192, 132, 252), // Radiant Lavender
                Color.fromRGB(255, 255, 255)  // Pure White
            )
        }
    }

    private fun currentDynamicPrimaryColor(phaseOffset: Double = 0.0): Color {
        val palette = getDynamicPaletteForCurrentState()
        val time = (Bukkit.getCurrentTick() * 0.06 + phaseOffset) % palette.size
        val idx = time.toInt() % palette.size
        val nextIdx = (idx + 1) % palette.size
        val frac = time - time.toInt()
        return blendColor(palette[idx], palette[nextIdx], frac)
    }

    private fun currentDynamicSecondaryColor(): Color = currentDynamicPrimaryColor(phaseOffset = 1.35)

    private fun dynamicDustOptions(size: Float = 1.6f): Particle.DustOptions =
        Particle.DustOptions(currentDynamicPrimaryColor(), size)

    private fun dynamicDustTransition(size: Float = 2.0f): Particle.DustTransition =
        Particle.DustTransition(currentDynamicPrimaryColor(), currentDynamicSecondaryColor(), size)

    // ========================================================================
    // 6-PHASE DETERMINISTIC ATTACK CYCLES
    // ========================================================================

    private fun getCurrentPhaseCycle(): List<CycleAttack> {
        return when (currentPhase) {
            DragonPhaseType.VOID -> {
                if (!allCrystalsDestroyed) {
                    // Phase 1 (End Crystals): Non-Direct Slam > Fireball > Direct Slam > Repeat
                    listOf(
                        CycleAttack.NON_DIRECT_SLAM,
                        CycleAttack.FIREBALL,
                        CycleAttack.DIRECT_SLAM
                    )
                } else {
                    // Phase 2 (Void Dragon): Non-Direct Slam > Fireball > Direct Slam > Fireball > (Perch - 1 Slam) > Repeat
                    listOf(
                        CycleAttack.NON_DIRECT_SLAM,
                        CycleAttack.FIREBALL,
                        CycleAttack.DIRECT_SLAM,
                        CycleAttack.FIREBALL,
                        CycleAttack.PERCH_1_SLAM
                    )
                }
            }
            DragonPhaseType.CRIMSON -> {
                // Phase 3 (Crimson Dragon): Slam > Non-Direct Slam > Fireball > Fireball > Slam > Non-Direct Slam > Dragon Beam > (Perch - 2 Slams) > Repeat
                listOf(
                    CycleAttack.DIRECT_SLAM,
                    CycleAttack.NON_DIRECT_SLAM,
                    CycleAttack.FIREBALL,
                    CycleAttack.FIREBALL,
                    CycleAttack.DIRECT_SLAM,
                    CycleAttack.NON_DIRECT_SLAM,
                    CycleAttack.DRAGON_BEAM,
                    CycleAttack.PERCH_2_SLAMS
                )
            }
            DragonPhaseType.ICHOR -> {
                // Phase 4 (Ichor Dragon): Direct Slam > Fireball > Non-Direct Slam > Fireball > Dragon Beam > Multi Dragon Slam (Random) > Fireball > (Perch - 1 Slam > 1 Multi Dragon Slam (Normal) > 1 Slam) > Dragon Beam > Repeat
                listOf(
                    CycleAttack.DIRECT_SLAM,
                    CycleAttack.FIREBALL,
                    CycleAttack.NON_DIRECT_SLAM,
                    CycleAttack.FIREBALL,
                    CycleAttack.DRAGON_BEAM,
                    CycleAttack.MULTI_DRAGON_SLAM_RANDOM,
                    CycleAttack.FIREBALL,
                    CycleAttack.PERCH_P4,
                    CycleAttack.DRAGON_BEAM
                )
            }
            DragonPhaseType.ENDER -> {
                // Phase 5 (Ender Dragon): Direct Slam > Fireball > Direct Slam > Fireball > Dragon Beam > Multi Dragon Slam (Random) > Fireball > (Perch - 2 Multi Dragon Slam (Normal) > 1 Slam) > Dragon Beam > Multi Dragon Slam (Normal) > Repeat
                listOf(
                    CycleAttack.DIRECT_SLAM,
                    CycleAttack.FIREBALL,
                    CycleAttack.DIRECT_SLAM,
                    CycleAttack.FIREBALL,
                    CycleAttack.DRAGON_BEAM,
                    CycleAttack.MULTI_DRAGON_SLAM_RANDOM,
                    CycleAttack.FIREBALL,
                    CycleAttack.PERCH_P5,
                    CycleAttack.DRAGON_BEAM,
                    CycleAttack.MULTI_DRAGON_SLAM_NORMAL
                )
            }
        }
    }

    private fun executeNextCycleAttack() {
        val cycle = getCurrentPhaseCycle()
        if (cycle.isEmpty()) return
        val step = cycle[cycleStepIndex % cycle.size]
        cycleStepIndex = (cycleStepIndex + 1) % cycle.size
        lastCycleStepMillis = System.currentTimeMillis()

        when (step) {
            CycleAttack.DIRECT_SLAM -> triggerDiveSequence(SlamMode.DIRECT)
            CycleAttack.NON_DIRECT_SLAM -> triggerDiveSequence(SlamMode.NON_DIRECT)
            CycleAttack.MULTI_DRAGON_SLAM_NORMAL -> triggerDiveSequence(SlamMode.MULTI_NORMAL)
            CycleAttack.MULTI_DRAGON_SLAM_RANDOM -> triggerDiveSequence(SlamMode.MULTI_RANDOM)
            CycleAttack.FIREBALL -> triggerUltraFireballSequence()
            CycleAttack.DRAGON_BEAM -> triggerLaserSequence(fromTotemHover = false)
            CycleAttack.PERCH_1_SLAM -> triggerControlledPerchSequence(
                listOf(SlamMode.DIRECT)
            )
            CycleAttack.PERCH_2_SLAMS -> triggerControlledPerchSequence(
                listOf(SlamMode.DIRECT, SlamMode.DIRECT)
            )
            CycleAttack.PERCH_P4 -> triggerControlledPerchSequence(
                listOf(SlamMode.DIRECT, SlamMode.MULTI_NORMAL, SlamMode.DIRECT)
            )
            CycleAttack.PERCH_P5 -> triggerControlledPerchSequence(
                listOf(SlamMode.MULTI_NORMAL, SlamMode.MULTI_NORMAL, SlamMode.DIRECT)
            )
        }
    }

    private fun executeNextTotemCycleAttack() {
        if (!inTotemClimax || isTotemAscending || inAttackSequence || hasDied) return
        val steps = TotemCycleAttack.entries
        val step = steps[totemCycleIndex % steps.size]
        totemCycleIndex = (totemCycleIndex + 1) % steps.size
        lastCycleStepMillis = System.currentTimeMillis()

        when (step) {
            TotemCycleAttack.SHOCKWAVE -> triggerTotemShockwaveAttack()
            TotemCycleAttack.DRAGON_BEAM -> triggerLaserSequence(fromTotemHover = true)
        }
    }

    // ========================================================================
    // CORE LOOPS, AMBIENT PORTAL PARTICLES & VERTICAL GROUND GEYSERS
    // ========================================================================

    private fun scheduleCoreLoops() {
        // 1-Tick Loop: Dragon Trail & Totem Hover Lock
        runTimer(1L, 1L) {
            if (hasDied) return@runTimer
            if (!ensureLiveDragon() || dragon.isDead) return@runTimer

            if (config.dragonParticleTrail) {
                val tailLoc = dragon.location.add(0.0, 2.5, 0.0)
                world.spawnParticle(
                    Particle.DUST_COLOR_TRANSITION,
                    tailLoc,
                    3, 0.9, 0.6, 0.9, 0.0,
                    dynamicDustTransition()
                )
                world.spawnParticle(Particle.DRAGON_BREATH, tailLoc, 2, 0.6, 0.5, 0.6, 0.01, 1.0f)
                world.spawnParticle(currentPhase.accentParticle, tailLoc, 1, 0.5, 0.5, 0.5, 0.01)
                if (inTotemClimax) {
                    world.spawnParticle(Particle.TOTEM_OF_UNDYING, tailLoc, 3, 1.4, 1.0, 1.4, 0.08)
                }
            }

            if (inTotemClimax && !isTotemAscending && !isFiringTotemBeam) {
                totemHoverLocation?.let { hoverLoc ->
                    hoverLoc.yaw = (hoverLoc.yaw + 2.5f) % 360f
                    dragon.teleport(hoverLoc)
                    dragon.velocity = Vector(0.0, 0.0, 0.0)
                    dragon.phase = EnderDragon.Phase.HOVER
                }
            }
        }

        // 4-Tick Loop: Portal Area Ambient Particles (both while perching and while no dragon is perched)
        runTimer(4L, 4L) {
            if (hasDied) return@runTimer
            tickPortalAmbientParticles()
        }

        // 16-Tick Loop: Random Vertical Shulker-Bullet-Style Ground Geysers (circle -> vertical line up)
        runTimer(16L, 16L) {
            if (hasDied || !ensureLiveDragon() || dragon.isDead) return@runTimer
            if (world.players.none { isValidPlayer(it) }) return@runTimer
            spawnRandomGroundGeyserColumn()
        }

        // 20-Tick Loop: BossBar Sync, Crystal Check, Arena Bounds & Deterministic Cycle Driver
        runTimer(20L, 20L) {
            if (hasDied) return@runTimer
            if (!ensureLiveDragon() || dragon.isDead) return@runTimer

            syncNativeBossBar()

            if (!allCrystalsDestroyed || config.crystalBeaconParticles) {
                val crystals = world.getEntitiesByClass(EnderCrystal::class.java)
                if (!allCrystalsDestroyed && crystals.none { it.isValid && !it.isDead }) {
                    onAllCrystalsDestroyed()
                }
                if (config.crystalBeaconParticles) {
                    val dust = dynamicDustTransition(1.3f)
                    for (crystal in crystals) {
                        if (!crystal.isValid || crystal.isDead) continue
                        val cLoc = crystal.location.add(0.0, 1.0, 0.0)
                        for (y in 0..24 step 2) {
                            val pt = cLoc.clone().add(0.0, y.toDouble(), 0.0)
                            world.spawnParticle(Particle.PORTAL, pt, 4, 0.15, 0.5, 0.15, 0.05)
                            world.spawnParticle(Particle.DUST_COLOR_TRANSITION, pt, 1, 0.1, 0.3, 0.1, 0.0, dust)
                        }
                        world.spawnParticle(Particle.END_ROD, crystal.location.add(0.0, 15.0, 0.0), 2, 0.0, 10.0, 0.0, 0.0, null, true)
                    }
                }
            }

            if (dragon.location.distanceSquared(portalCenter) > config.maxCombatDistanceSquared) {
                dragon.teleport(portalCenter)
            }

            // Prevent vanilla AI from independently perching or strafing outside our deterministic cycle
            if (!inAttackSequence && !inTotemClimax) {
                val p = dragon.phase
                if (p == EnderDragon.Phase.STRAFING ||
                    p == EnderDragon.Phase.FLY_TO_PORTAL ||
                    p == EnderDragon.Phase.LAND_ON_PORTAL ||
                    p == EnderDragon.Phase.SEARCH_FOR_BREATH_ATTACK_TARGET ||
                    p == EnderDragon.Phase.BREATH_ATTACK
                ) {
                    dragon.phase = EnderDragon.Phase.CIRCLING
                }
            }

            if (inAttackSequence || isTotemAscending) return@runTimer

            val now = System.currentTimeMillis()
            if (inTotemClimax) {
                if ((now - lastCycleStepMillis) >= 3500L && resolveTargetPlayer() != null) {
                    executeNextTotemCycleAttack()
                }
            } else {
                if ((now - lastCycleStepMillis) >= 3000L && resolveTargetPlayer() != null) {
                    executeNextCycleAttack()
                }
            }
        }
    }

    private fun tickPortalAmbientParticles() {
        val perchBase = getPortalPerchLocation()
        val floorCenter = Location(world, 0.5, (perchBase.y - 4.0).coerceAtLeast(58.0), 0.5)
        val dust = dynamicDustTransition(1.5f)

        if (!isPerchedNow) {
            // Ambient particles on the portal area while NO dragon is perched
            repeat(6) {
                val angle = Random.nextDouble(0.0, 2.0 * PI)
                val radius = Random.nextDouble(2.2, 3.6)
                val rimPt = floorCenter.clone().add(cos(angle) * radius, Random.nextDouble(0.2, 1.4), sin(angle) * radius)
                world.spawnParticle(Particle.PORTAL, rimPt, 2, 0.1, 0.2, 0.1, 0.05)
                world.spawnParticle(Particle.DUST_COLOR_TRANSITION, rimPt, 1, 0.1, 0.15, 0.1, 0.0, dust)
            }
            val pillarWisp = perchBase.clone().add(Random.nextDouble(-0.6, 0.6), Random.nextDouble(0.0, 2.5), Random.nextDouble(-0.6, 0.6))
            world.spawnParticle(Particle.END_ROD, pillarWisp, 1, 0.1, 0.2, 0.1, 0.01)
            world.spawnParticle(Particle.DRAGON_BREATH, floorCenter.clone().add(0.0, 0.5, 0.0), 2, 1.6, 0.2, 1.6, 0.01, 1.0f)
        } else {
            // Intensified portal aura while the dragon IS perched
            repeat(12) {
                val angle = Random.nextDouble(0.0, 2.0 * PI)
                val radius = Random.nextDouble(2.4, 5.2)
                val swirlPt = floorCenter.clone().add(cos(angle) * radius, Random.nextDouble(0.2, 2.2), sin(angle) * radius)
                world.spawnParticle(Particle.DRAGON_BREATH, swirlPt, 2, 0.2, 0.2, 0.2, 0.02, 1.0f)
                world.spawnParticle(Particle.DUST_COLOR_TRANSITION, swirlPt, 2, 0.15, 0.2, 0.15, 0.0, dust)
                if (it % 3 == 0) {
                    world.spawnParticle(Particle.FIREWORK, swirlPt, 1, 0.1, 0.1, 0.1, 0.03)
                }
            }
        }
    }

    /**
     * Random vertical shulker-bullet-style geyser emerging out of the End Island ground:
     * Forms a glowing circle on the ground, then shoots a vertical line straight up.
     */
    private fun spawnRandomGroundGeyserColumn() {
        val angle = Random.nextDouble(0.0, 2.0 * PI)
        val dist = Random.nextDouble(7.0, 36.0)
        val x = 0.5 + cos(angle) * dist
        val z = 0.5 + sin(angle) * dist
        val bx = x.toInt()
        val bz = z.toInt()
        if (!world.isChunkLoaded(bx shr 4, bz shr 4)) return

        val topY = world.getHighestBlockYAt(bx, bz)
        if (topY < 45) return
        val groundOrigin = Location(world, x, topY + 1.0, z)

        var tick = 0
        var geyserTask: BukkitTask? = null
        geyserTask = runTimer(1L, 1L) {
            tick++
            if (hasDied || tick > 34) {
                cancelTask(geyserTask)
                return@runTimer
            }

            val dust = dynamicDustTransition(1.5f)
            if (tick <= 10) {
                val ringRadius = 0.5 + (tick / 10.0) * 1.1
                val points = 14
                for (i in 0 until points) {
                    val theta = 2.0 * PI * i / points
                    val pt = groundOrigin.clone().add(cos(theta) * ringRadius, 0.15, sin(theta) * ringRadius)
                    world.spawnParticle(Particle.DUST_COLOR_TRANSITION, pt, 1, 0.02, 0.02, 0.02, 0.0, dust)
                    if (i % 3 == 0) {
                        world.spawnParticle(Particle.PORTAL, pt, 1, 0.02, 0.05, 0.02, 0.02)
                    }
                }
                if (tick == 10) {
                    world.spawnParticle(Particle.FIREWORK, groundOrigin.clone().add(0.0, 0.2, 0.0), 8, 0.3, 0.1, 0.3, 0.06)
                }
            } else {
                val climbStep = tick - 10 // 1..24
                val yHeight = climbStep * 0.95
                val linePt = groundOrigin.clone().add(0.0, yHeight, 0.0)
                world.spawnParticle(Particle.DUST_COLOR_TRANSITION, linePt, 3, 0.08, 0.25, 0.08, 0.0, dust)
                world.spawnParticle(Particle.END_ROD, linePt, 1, 0.04, 0.15, 0.04, 0.01)
                world.spawnParticle(Particle.DRAGON_BREATH, linePt, 1, 0.06, 0.15, 0.06, 0.0, 1.0f)
                if (climbStep % 3 == 0) {
                    world.spawnParticle(Particle.FIREWORK, linePt, 2, 0.08, 0.1, 0.08, 0.02)
                }
            }
        }
    }

    // ========================================================================
    // ENDERMAN INSTA-KILL HELPER
    // ========================================================================

    private fun instaKillEndermenAt(location: Location, radius: Double) {
        location.getNearbyEntitiesByType(Enderman::class.java, radius).forEach { enderman ->
            if (enderman.isValid && !enderman.isDead) {
                world.spawnParticle(Particle.PORTAL, enderman.location.add(0.0, 1.5, 0.0), 25, 0.4, 0.8, 0.4, 0.2)
                world.playSound(enderman.location, Sound.ENTITY_ENDERMAN_DEATH, SoundCategory.HOSTILE, 1.2f, 0.8f)
                enderman.health = 0.0
            }
        }
    }

    // ========================================================================
    // SKILL 1: SLIGHTLY SLOWER FIREBALL BARRAGE (GROUND-SNAPPED DRAGON'S BREATH)
    // ========================================================================

    fun triggerUltraFireballSequence() {
        if (!ensureLiveDragon() || inAttackSequence || inTotemClimax || hasDied) return
        val gen = ++attackGeneration
        inAttackSequence = true
        lastCycleStepMillis = System.currentTimeMillis()

        val shotCount = when (currentPhase) {
            DragonPhaseType.VOID -> Random.nextInt(2, 4)
            DragonPhaseType.CRIMSON -> Random.nextInt(3, 5)
            DragonPhaseType.ICHOR, DragonPhaseType.ENDER -> Random.nextInt(5, 7)
        }

        val headLoc = dragon.location.clone().add(0.0, 2.0, 0.0)
        world.playSound(headLoc, Sound.BLOCK_ENDER_CHEST_OPEN, SoundCategory.HOSTILE, 6f, 0.5f)
        world.playSound(headLoc, Sound.ENTITY_ENDER_DRAGON_GROWL, SoundCategory.HOSTILE, 7f, 0.8f)
        world.spawnParticle(Particle.FLASH, headLoc, 2, 0.3, 0.3, 0.3, 0.0, currentDynamicPrimaryColor())

        for (i in 0 until shotCount) {
            val delay = 10L + (i * 14L)
            val spreadOffset = if (i == 0) 0.02 else 0.10
            runLater(delay) {
                if (gen == attackGeneration && ensureLiveDragon() && !hasDied && !inTotemClimax) {
                    launchUltraFireball(spreadOffset)
                }
            }
        }

        runLater(18L + shotCount * 14L) {
            if (gen == attackGeneration) {
                inAttackSequence = false
                lastCycleStepMillis = System.currentTimeMillis()
            }
        }
    }

    private fun launchUltraFireball(spread: Double) {
        val target = resolveTargetPlayer() ?: return
        val origin = dragon.location.clone().add(0.0, 2.0, 0.0)
        val dir = target.location.clone().add(0.0, 0.8, 0.0).toVector().subtract(origin.toVector())
        if (dir.lengthSquared() < 1e-4) return
        dir.normalize()

        if (spread > 0) {
            dir.add(
                Vector(
                    (Math.random() - 0.5) * spread,
                    (Math.random() - 0.5) * spread,
                    (Math.random() - 0.5) * spread
                )
            ).normalize()
        }

        world.playSound(origin, Sound.ENTITY_ENDER_DRAGON_SHOOT, SoundCategory.HOSTILE, 5f, 1f)
        world.spawnParticle(Particle.FLASH, origin, 1, 0.0, 0.0, 0.0, 0.0, Color.WHITE)

        val fireballPhase = currentPhase
        var step = 0
        val currentLoc = origin.clone()
        // Slightly slower fireball speed for readable dodging
        var speed = 0.52

        var task: BukkitTask? = null
        task = runTimer(1L, 1L) {
            step++
            if (hasDied) {
                cancelTask(task)
                return@runTimer
            }
            speed = (speed + 0.03).coerceAtMost(1.20)
            val stepVec = dir.clone().multiply(speed)

            val dust = dynamicDustTransition(1.8f)
            val subSteps = 3
            for (s in 1..subSteps) {
                val interp = currentLoc.clone().add(stepVec.clone().multiply(s.toDouble() / subSteps))
                world.spawnParticle(Particle.DUST_COLOR_TRANSITION, interp, 3, 0.15, 0.15, 0.15, 0.0, dust)
                world.spawnParticle(Particle.DRAGON_BREATH, interp, 2, 0.1, 0.1, 0.1, 0.01, 1.0f)
                world.spawnParticle(fireballPhase.accentParticle, interp, 1, 0.1, 0.1, 0.1, 0.01)
            }

            currentLoc.add(stepVec)
            instaKillEndermenAt(currentLoc, 2.5)

            val hitBlock = world.isChunkLoaded(currentLoc.blockX shr 4, currentLoc.blockZ shr 4) && !currentLoc.block.isPassable
            val hitPlayer = world.players.any { isValidPlayer(it) && it.location.distanceSquared(currentLoc) <= 3.24 }

            if (hitBlock || hitPlayer || step > 120) {
                cancelTask(task)
                detonateUltraFireball(currentLoc, fireballPhase)
            }
        }
    }

    private fun detonateUltraFireball(impactLoc: Location, phase: DragonPhaseType) {
        val groundLoc = snapToSolidGroundBelow(impactLoc)
        val dust = dynamicDustTransition(2.0f)

        world.playSound(impactLoc, Sound.ENTITY_DRAGON_FIREBALL_EXPLODE, SoundCategory.HOSTILE, 4f, 1f)
        world.playSound(impactLoc, Sound.ENTITY_GENERIC_EXPLODE, SoundCategory.HOSTILE, 2.5f, 1.2f)

        world.spawnParticle(Particle.FLASH, impactLoc.clone().add(0.0, 0.5, 0.0), 2, 0.2, 0.2, 0.2, 0.0, currentDynamicPrimaryColor())
        world.spawnParticle(Particle.DUST_COLOR_TRANSITION, impactLoc, 70, 1.2, 0.6, 1.2, 0.2, dust)
        world.spawnParticle(Particle.FIREWORK, impactLoc, 18, 0.8, 0.5, 0.8, 0.12)
        world.spawnParticle(phase.accentParticle, impactLoc, 35, 1.0, 0.5, 1.0, 0.1)

        // If detonated above ground, visually rain the breath down onto the solid floor
        if (impactLoc.y > groundLoc.y + 1.2) {
            var y = impactLoc.y
            while (y >= groundLoc.y) {
                world.spawnParticle(
                    Particle.DRAGON_BREATH,
                    Location(world, groundLoc.x, y, groundLoc.z),
                    4, 0.5, 0.2, 0.5, 0.02, 1.0f
                )
                y -= 1.0
            }
        }

        world.spawnParticle(Particle.DRAGON_BREATH, groundLoc, 75, 1.8, 0.35, 1.8, 0.05, 1.0f)
        instaKillEndermenAt(impactLoc, 4.5)
        instaKillEndermenAt(groundLoc, 4.5)

        // Always spawn Dragon's Breath cloud directly on the ground surface
        world.spawn(groundLoc, AreaEffectCloud::class.java, CreatureSpawnEvent.SpawnReason.CUSTOM) { cloud ->
            cloud.ownerUniqueId = dragonId
            cloud.setParticle(Particle.DRAGON_BREATH, 1.0f)
            cloud.duration = 320
            cloud.radius = 4.0f
            cloud.radiusPerTick = -0.004f
            cloud.reapplicationDelay = 10
            cloud.addCustomEffect(PotionEffect(PotionEffectType.INSTANT_DAMAGE, 1, 0), true)
        }

        val attackSource = DamageSource.builder(DamageType.DRAGON_BREATH)
            .withCausingEntity(dragon)
            .withDirectEntity(dragon)
            .build()

        for (p in world.players) {
            if (!isValidPlayer(p)) continue
            if (p.location.distanceSquared(impactLoc) <= 14.44) { // 3.8^2
                p.damage(10.0, attackSource)
                onDragonAttackHit(p, 10.0)
            }
        }

        shatterEnderPearls(impactLoc, 3.8)
    }

    // ========================================================================
    // SKILL 2: DIRECT, NON-DIRECT, MULTI-NORMAL & MULTI-RANDOM DRAGON SLAMS
    // ========================================================================

    private fun triggerDiveSequence(mode: SlamMode) {
        if (!ensureLiveDragon() || inAttackSequence || inTotemClimax || hasDied) return
        val target = resolveTargetPlayer() ?: run {
            inAttackSequence = false
            return
        }

        val gen = ++attackGeneration
        inAttackSequence = true
        lastCycleStepMillis = System.currentTimeMillis()

        val groundTarget: Location = if (mode == SlamMode.NON_DIRECT) {
            pickNonDirectSlamGroundSpot(target.location)
        } else {
            val offsetAngle = Random.nextDouble(0.0, 2.0 * PI)
            val offsetDist = Random.nextDouble(1.8, 4.2)
            val rawX = (target.location.x + cos(offsetAngle) * offsetDist).coerceIn(-36.0, 36.0)
            val rawZ = (target.location.z + sin(offsetAngle) * offsetDist).coerceIn(-36.0, 36.0)
            val bx = rawX.toInt()
            val bz = rawZ.toInt()
            val groundY = if (world.isChunkLoaded(bx shr 4, bz shr 4)) {
                (world.getHighestBlockYAt(bx, bz) + 1).toDouble().coerceAtLeast(58.0)
            } else {
                target.location.y.coerceAtLeast(58.0)
            }
            Location(world, rawX, groundY, rawZ)
        }

        when (mode) {
            SlamMode.MULTI_NORMAL -> spawnSymmetricMirrorDecoyDragons(groundTarget)
            SlamMode.MULTI_RANDOM -> spawnRandomMultiDecoyDragons()
            else -> {}
        }

        val startPos = dragon.location.clone()

        if (mode == SlamMode.NON_DIRECT) {
            // Video Non-Direct Slam animation: sweeping curved Bezier swoop arc down to the impact spot
            val startVec = startPos.toVector()
            val endVec = groundTarget.toVector()
            val midVec = startVec.clone().add(endVec).multiply(0.5)
            val sidePerp = endVec.clone().subtract(startVec).setY(0.0)
            if (sidePerp.lengthSquared() > 1e-4) {
                sidePerp.normalize()
            } else {
                sidePerp.setX(1.0)
            }
            val arcSideSign = if (Random.nextBoolean()) 1.0 else -1.0
            val lateral = Vector(-sidePerp.z * arcSideSign, 0.0, sidePerp.x * arcSideSign).multiply(14.0)
            val controlVec = midVec.clone().add(lateral).apply {
                y = (maxOf(startPos.y, groundTarget.y + 14.0) + 12.0).coerceAtMost(108.0)
            }

            world.playSound(startPos, Sound.ENTITY_ENDER_DRAGON_GROWL, SoundCategory.HOSTILE, 6f, 0.95f)
            val totalTicks = 42
            var tick = 0
            var prevLoc = startPos.clone()
            var diveTask: BukkitTask? = null
            diveTask = runTimer(1L, 1L) {
                tick++
                if (gen != attackGeneration || !ensureLiveDragon() || hasDied || inTotemClimax) {
                    cancelTask(diveTask)
                    return@runTimer
                }

                if (tick % 6 == 0) {
                    world.playSound(dragon.location, Sound.ENTITY_ENDER_DRAGON_FLAP, SoundCategory.HOSTILE, 5f, 0.9f)
                }
                if (tick % 2 == 0) {
                    spawnGroundSlamTelegraphRing(groundTarget)
                }

                val t = tick.toDouble() / totalTicks
                val oneMinusT = 1.0 - t
                val nextVec = startVec.clone().multiply(oneMinusT * oneMinusT)
                    .add(controlVec.clone().multiply(2.0 * oneMinusT * t))
                    .add(endVec.clone().multiply(t * t))

                val nextLoc = nextVec.toLocation(world)
                val flightDelta = nextVec.clone().subtract(prevLoc.toVector())
                if (flightDelta.lengthSquared() > 1e-4) {
                    val lookLoc = nextLoc.clone().setDirection(flightDelta.clone().multiply(-1.0))
                    nextLoc.yaw = lookLoc.yaw
                    nextLoc.pitch = lookLoc.pitch
                }
                prevLoc = nextLoc.clone()
                dragon.teleport(nextLoc)

                if (tick >= totalTicks) {
                    cancelTask(diveTask)
                    impactDiveGround(groundTarget)
                    inAttackSequence = false
                    lastCycleStepMillis = System.currentTimeMillis()
                    if (dragon.isValid && !hasDied && !inTotemClimax) {
                        dragon.phase = EnderDragon.Phase.CIRCLING
                    }
                }
            }
        } else {
            val midHoriz = startPos.toVector().multiply(0.6).add(groundTarget.toVector().multiply(0.4))
            val climbApex = Location(
                world,
                midHoriz.x,
                (maxOf(startPos.y, groundTarget.y + 16.0) + 18.0).coerceAtMost(112.0),
                midHoriz.z
            )

            world.playSound(startPos, Sound.ENTITY_ENDER_DRAGON_GROWL, SoundCategory.HOSTILE, 6f, 1.0f)

            val climbTicks = 22
            val plungeTicks = 22
            val totalTicks = climbTicks + plungeTicks
            var tick = 0
            var prevLoc = startPos.clone()
            var diveTask: BukkitTask? = null
            diveTask = runTimer(1L, 1L) {
                tick++
                if (gen != attackGeneration || !ensureLiveDragon() || hasDied || inTotemClimax) {
                    cancelTask(diveTask)
                    return@runTimer
                }

                if (tick % 2 == 0) {
                    spawnGroundSlamTelegraphRing(groundTarget)
                }

                val nextVec = if (tick <= climbTicks) {
                    val t = tick.toDouble() / climbTicks
                    val smoothT = t * (2.0 - t)
                    if (tick % 6 == 0) {
                        world.playSound(dragon.location, Sound.ENTITY_ENDER_DRAGON_FLAP, SoundCategory.HOSTILE, 5f, 0.9f)
                    }
                    startPos.toVector().multiply(1.0 - smoothT).add(climbApex.toVector().multiply(smoothT))
                } else {
                    val t = (tick - climbTicks).toDouble() / plungeTicks
                    val smoothT = t * t
                    climbApex.toVector().multiply(1.0 - smoothT).add(groundTarget.toVector().multiply(smoothT))
                }

                val nextLoc = nextVec.toLocation(world)
                val flightDelta = nextVec.clone().subtract(prevLoc.toVector())
                if (flightDelta.lengthSquared() > 1e-4) {
                    val lookLoc = nextLoc.clone().setDirection(flightDelta.clone().multiply(-1.0))
                    nextLoc.yaw = lookLoc.yaw
                    nextLoc.pitch = lookLoc.pitch
                }
                prevLoc = nextLoc.clone()
                dragon.teleport(nextLoc)

                if (tick >= totalTicks) {
                    cancelTask(diveTask)
                    impactDiveGround(groundTarget)
                    inAttackSequence = false
                    lastCycleStepMillis = System.currentTimeMillis()
                    if (dragon.isValid && !hasDied && !inTotemClimax) {
                        dragon.phase = EnderDragon.Phase.CIRCLING
                    }
                }
            }
        }
    }

    private fun pickNonDirectSlamGroundSpot(avoidPlayerLoc: Location): Location {
        repeat(12) {
            val angle = Random.nextDouble(0.0, 2.0 * PI)
            val dist = Random.nextDouble(4.0, 28.0)
            val x = (0.5 + cos(angle) * dist).coerceIn(-34.0, 34.0)
            val z = (0.5 + sin(angle) * dist).coerceIn(-34.0, 34.0)
            val bx = x.toInt()
            val bz = z.toInt()
            if (!world.isChunkLoaded(bx shr 4, bz shr 4)) return@repeat

            val dx = x - avoidPlayerLoc.x
            val dz = z - avoidPlayerLoc.z
            if ((dx * dx + dz * dz) >= 100.0) {
                val y = (world.getHighestBlockYAt(bx, bz) + 1).toDouble().coerceAtLeast(58.0)
                return Location(world, x, y, z)
            }
        }
        return getPortalPerchLocation()
    }

    private fun spawnGroundSlamTelegraphRing(groundTarget: Location) {
        val dust = dynamicDustOptions(1.4f)
        for (i in 0 until 24) {
            val angle = 2.0 * PI * i / 24
            val ringLoc = groundTarget.clone().add(cos(angle) * 5.0, 0.2, sin(angle) * 5.0)
            world.spawnParticle(Particle.DRAGON_BREATH, ringLoc, 1, 0.05, 0.05, 0.05, 0.0, 1.0f)
            if (i % 3 == 0) {
                world.spawnParticle(Particle.DUST, ringLoc, 1, 0.02, 0.02, 0.02, 0.0, dust)
            }
        }
    }

    private fun spawnSymmetricMirrorDecoyDragons(groundCenter: Location) {
        val decoyOffsets = listOf(
            Vector(12.0, 0.0, 12.0),
            Vector(-12.0, 0.0, 12.0),
            Vector(12.0, 0.0, -12.0),
            Vector(-12.0, 0.0, -12.0)
        )
        decoyOffsets.forEach { offset ->
            val impactSpot = groundCenter.clone().add(offset).apply {
                x = x.coerceIn(-38.0, 38.0)
                z = z.coerceIn(-38.0, 38.0)
                val bx = x.toInt()
                val bz = z.toInt()
                y = if (world.isChunkLoaded(bx shr 4, bz shr 4)) {
                    (world.getHighestBlockYAt(bx, bz) + 1).toDouble().coerceAtLeast(58.0)
                } else {
                    groundCenter.y.coerceAtLeast(58.0)
                }
            }
            spawnDecoyMirrorDragon(impactSpot, offset.clone().multiply(0.4), windupTicks = 18)
        }
    }

    private fun spawnRandomMultiDecoyDragons() {
        val count = Random.nextInt(4, 6)
        repeat(count) { idx ->
            val angle = Random.nextDouble(0.0, 2.0 * PI)
            val radius = Random.nextDouble(8.0, 30.0)
            val ix = (0.5 + cos(angle) * radius).coerceIn(-38.0, 38.0)
            val iz = (0.5 + sin(angle) * radius).coerceIn(-38.0, 38.0)
            val bx = ix.toInt()
            val bz = iz.toInt()
            val iy = if (world.isChunkLoaded(bx shr 4, bz shr 4)) {
                (world.getHighestBlockYAt(bx, bz) + 1).toDouble().coerceAtLeast(58.0)
            } else {
                64.0
            }
            val impactSpot = Location(world, ix, iy, iz)

            val approachAngle = angle + Random.nextDouble(-0.8, 0.8)
            val approachOffset = Vector(cos(approachAngle) * 7.0, 0.0, sin(approachAngle) * 7.0)
            spawnDecoyMirrorDragon(impactSpot, approachOffset, windupTicks = 12 + idx * 4)
        }
    }

    private fun spawnDecoyMirrorDragon(impactSpot: Location, horizApproachOffset: Vector, windupTicks: Int) {
        val spawnLoc = impactSpot.clone().add(horizApproachOffset).add(0.0, 32.0, 0.0)
        val diveDir = impactSpot.toVector().subtract(spawnLoc.toVector())
        if (diveDir.lengthSquared() > 1e-4) {
            val look = spawnLoc.clone().setDirection(diveDir.clone().multiply(-1.0))
            spawnLoc.yaw = look.yaw
            spawnLoc.pitch = look.pitch
        }

        val decoy = world.spawn(spawnLoc, EnderDragon::class.java, CreatureSpawnEvent.SpawnReason.CUSTOM) { d ->
            d.persistentDataContainer.set(MobKeys.WITHER_TEMP_ENTITY, PersistentDataType.BYTE, 1)
            d.isSilent = true
            d.setInvulnerable(true)
            d.customName(null)
            d.isCustomNameVisible = false
            d.isGlowing = true
            d.getAttribute(Attribute.SCALE)?.baseValue = 1.8
            d.phase = EnderDragon.Phase.HOVER
            dragonTeam?.addEntity(d)
        }

        val diveSteps = 26
        val startVec = spawnLoc.toVector()
        val endVec = impactSpot.toVector()
        var tick = 0
        var decoyTask: BukkitTask? = null
        decoyTask = runTimer(1L, 1L) {
            tick++
            if (!decoy.isValid || hasDied) {
                if (decoy.isValid) decoy.remove()
                cancelTask(decoyTask)
                return@runTimer
            }

            if (tick <= windupTicks) {
                decoy.teleport(spawnLoc)
                decoy.phase = EnderDragon.Phase.HOVER
                world.spawnParticle(Particle.DRAGON_BREATH, spawnLoc.clone().add(0.0, 2.5, 0.0), 5, 1.2, 1.2, 1.2, 0.02, 1.0f)
                world.spawnParticle(Particle.DUST_COLOR_TRANSITION, spawnLoc.clone().add(0.0, 2.5, 0.0), 3, 1.0, 1.0, 1.0, 0.0, dynamicDustTransition())
                return@runTimer
            }

            val diveTick = tick - windupTicks
            if (diveTick >= diveSteps) {
                world.playSound(impactSpot, Sound.ENTITY_GENERIC_EXPLODE, SoundCategory.HOSTILE, 4f, 0.9f)
                world.playSound(impactSpot, Sound.ENTITY_WARDEN_SONIC_BOOM, SoundCategory.HOSTILE, 4f, 1.25f)
                world.spawnParticle(Particle.EXPLOSION_EMITTER, impactSpot, 1)
                world.spawnParticle(Particle.GUST_EMITTER_LARGE, impactSpot.clone().add(0.0, 0.5, 0.0), 2, 1.2, 0.3, 1.2, 0.0)
                world.spawnParticle(Particle.FIREWORK, impactSpot.clone().add(0.0, 0.8, 0.0), 22, 1.2, 0.5, 1.2, 0.15)
                world.spawnParticle(Particle.FLASH, impactSpot.clone().add(0.0, 0.8, 0.0), 1, 0.0, 0.0, 0.0, 0.0, currentDynamicPrimaryColor())
                world.spawnParticle(Particle.DRAGON_BREATH, impactSpot, 60, 2.5, 0.4, 2.5, 0.05, 1.0f)

                instaKillEndermenAt(impactSpot, 6.0)

                world.spawn(impactSpot, AreaEffectCloud::class.java, CreatureSpawnEvent.SpawnReason.CUSTOM) { cloud ->
                    cloud.ownerUniqueId = dragonId
                    cloud.setParticle(Particle.DRAGON_BREATH, 1.0f)
                    cloud.duration = 200
                    cloud.radius = 3.5f
                    cloud.reapplicationDelay = 10
                    cloud.addCustomEffect(PotionEffect(PotionEffectType.INSTANT_DAMAGE, 1, 0), true)
                }

                val decoySource = DamageSource.builder(DamageType.MOB_ATTACK)
                    .withCausingEntity(dragon)
                    .withDirectEntity(dragon)
                    .build()
                for (p in world.players) {
                    if (isValidPlayer(p) && p.location.distanceSquared(impactSpot) <= 25.0) {
                        p.damage(10.0, decoySource)
                    }
                }

                spawnConcentricShockwaves(impactSpot)
                decoy.remove()
                cancelTask(decoyTask)
                return@runTimer
            }

            val progress = diveTick.toDouble() / diveSteps
            val curLoc = startVec.clone().multiply(1.0 - progress).add(endVec.clone().multiply(progress)).toLocation(world)
            curLoc.yaw = spawnLoc.yaw
            curLoc.pitch = spawnLoc.pitch
            decoy.teleport(curLoc)
            decoy.phase = EnderDragon.Phase.HOVER
            world.spawnParticle(Particle.DRAGON_BREATH, curLoc.clone().add(0.0, 2.0, 0.0), 4, 1.0, 1.0, 1.0, 0.01, 1.0f)
        }
    }

    private fun impactDiveGround(loc: Location) {
        world.playSound(loc, Sound.ENTITY_GENERIC_EXPLODE, SoundCategory.HOSTILE, 6f, 0.8f)
        world.playSound(loc, Sound.ENTITY_WARDEN_SONIC_BOOM, SoundCategory.HOSTILE, 5f, 1.2f)
        world.spawnParticle(Particle.EXPLOSION_EMITTER, loc, 2)
        world.spawnParticle(Particle.GUST_EMITTER_LARGE, loc.clone().add(0.0, 0.6, 0.0), 3, 1.5, 0.3, 1.5, 0.0)
        world.spawnParticle(Particle.FIREWORK, loc.clone().add(0.0, 0.8, 0.0), 35, 1.8, 0.6, 1.8, 0.2)
        world.spawnParticle(Particle.FLASH, loc.clone().add(0.0, 1.0, 0.0), 2, 0.2, 0.2, 0.2, 0.0, currentDynamicPrimaryColor())
        world.spawnParticle(Particle.DRAGON_BREATH, loc, 100, 4.5, 0.4, 4.5, 0.05, 1.0f)

        instaKillEndermenAt(loc, 9.0)

        val slamSource = DamageSource.builder(DamageType.MOB_ATTACK)
            .withCausingEntity(dragon)
            .withDirectEntity(dragon)
            .build()

        for (p in world.players) {
            if (!isValidPlayer(p)) continue
            val distSq = p.location.distanceSquared(loc)
            if (distSq <= 64.0) { // 8.0^2
                val dmg = if (distSq <= 20.25) 16.0 else 10.0
                p.setCooldown(Material.SHIELD, 80)
                p.clearActiveItem()
                p.damage(dmg, slamSource)
                onDragonAttackHit(p, dmg)

                val kb = p.location.toVector().subtract(loc.toVector()).setY(0.0)
                if (kb.lengthSquared() > 1e-4) kb.normalize() else kb.setX(1.0)
                p.velocity = kb.multiply(1.25).setY(0.55)
            }
        }

        shatterEnderPearls(loc, 6.0)
        spawnConcentricShockwaves(loc)
    }

    // ========================================================================
    // SKILL 3: CONTROLLED PERCH (PLAYER TRACKING + BREATH + SCHEDULED SLAMS)
    // ========================================================================

    private fun triggerControlledPerchSequence(slamSchedule: List<SlamMode>) {
        if (!ensureLiveDragon() || inAttackSequence || inTotemClimax || hasDied) return
        val gen = ++attackGeneration
        inAttackSequence = true
        isPerchedNow = false
        isPerformingPerchHop = false
        lastCycleStepMillis = System.currentTimeMillis()

        val startLoc = dragon.location.clone()
        val perchLoc = getPortalPerchLocation()
        var prevLoc = startLoc.clone()
        val approachTicks = 30

        var tick = 0
        var approachTask: BukkitTask? = null
        approachTask = runTimer(1L, 1L) {
            tick++
            if (gen != attackGeneration || !ensureLiveDragon() || hasDied || inTotemClimax) {
                cancelTask(approachTask)
                isPerchedNow = false
                return@runTimer
            }

            if (tick <= approachTicks) {
                val t = tick.toDouble() / approachTicks
                val smoothT = t * t * (3.0 - 2.0 * t)
                val curVec = startLoc.toVector().multiply(1.0 - smoothT).add(perchLoc.toVector().multiply(smoothT))
                val curLoc = curVec.toLocation(world)

                val delta = curVec.clone().subtract(prevLoc.toVector())
                if (delta.lengthSquared() > 1e-4) {
                    val look = curLoc.clone().setDirection(delta.multiply(-1.0))
                    curLoc.yaw = look.yaw
                    curLoc.pitch = 0f
                }
                prevLoc = curLoc.clone()
                dragon.teleport(curLoc)
                return@runTimer
            }

            cancelTask(approachTask)
            dragon.teleport(perchLoc)
            isPerchedNow = true
            dragon.phase = EnderDragon.Phase.SEARCH_FOR_BREATH_ATTACK_TARGET
            world.playSound(perchLoc, Sound.ENTITY_ENDER_DRAGON_GROWL, SoundCategory.HOSTILE, 6f, 0.8f)
            spawnConcentricShockwaves(perchLoc)

            val holdPerchTicks = if (slamSchedule.size >= 3) 140 else 160
            holdPerchedForTicks(perchLoc, holdPerchTicks, gen) {
                executeScheduledPerchedSlams(perchLoc, slamSchedule, index = 0, gen = gen)
            }
        }
    }

    private fun executeScheduledPerchedSlams(
        perchLoc: Location,
        slamSchedule: List<SlamMode>,
        index: Int,
        gen: Int
    ) {
        if (gen != attackGeneration || !ensureLiveDragon() || hasDied || inTotemClimax) {
            isPerchedNow = false
            isPerformingPerchHop = false
            return
        }

        if (index >= slamSchedule.size) {
            holdPerchedForTicks(perchLoc, 100, gen) {
                isPerchedNow = false
                isPerformingPerchHop = false
                inAttackSequence = false
                lastCycleStepMillis = System.currentTimeMillis()
                if (dragon.isValid && !hasDied && !inTotemClimax) {
                    dragon.phase = EnderDragon.Phase.CIRCLING
                }
            }
            return
        }

        val slamMode = slamSchedule[index]
        val includeMultiNormal = (slamMode == SlamMode.MULTI_NORMAL)
        executeSinglePerchedHopSlam(perchLoc, includeMultiNormal, gen) {
            val midHoldTicks = if (slamSchedule.size >= 3) 140 else 160
            holdPerchedForTicks(perchLoc, midHoldTicks, gen) {
                executeScheduledPerchedSlams(perchLoc, slamSchedule, index + 1, gen)
            }
        }
    }

    private fun holdPerchedForTicks(perchLoc: Location, durationTicks: Int, gen: Int, onComplete: () -> Unit) {
        var step = 0
        var perchTask: BukkitTask? = null
        perchTask = runTimer(1L, 1L) {
            step++
            if (gen != attackGeneration || !ensureLiveDragon() || hasDied || inTotemClimax || step > durationTicks) {
                cancelTask(perchTask)
                if (gen == attackGeneration && !hasDied && !inTotemClimax) {
                    onComplete()
                }
                return@runTimer
            }

            isPerchedNow = true
            var currentYaw = dragon.location.yaw

            var nearestPlayer: Player? = null
            var bestDistSq = 784.0 // 28^2
            for (p in world.players) {
                if (!isValidPlayer(p)) continue
                val dSq = p.location.distanceSquared(perchLoc)
                if (dSq <= bestDistSq) {
                    bestDistSq = dSq
                    nearestPlayer = p
                }
            }

            val trackingActive = if (nearestPlayer != null) {
                val dx = nearestPlayer.location.x - perchLoc.x
                val dz = nearestPlayer.location.z - perchLoc.z
                (dx * dx + dz * dz) > 9.0 // Stop following when player is right below the dragon
            } else {
                false
            }

            if (trackingActive && nearestPlayer != null) {
                val toPlayer = nearestPlayer.location.toVector().subtract(perchLoc.toVector()).setY(0.0)
                if (toPlayer.lengthSquared() > 1e-4) {
                    val desiredLoc = perchLoc.clone().setDirection(toPlayer.clone().multiply(-1.0))
                    currentYaw = lerpAngleDegrees(currentYaw, desiredLoc.yaw, 7.5f)
                }

                dragon.phase = EnderDragon.Phase.BREATH_ATTACK

                if (step % 4 == 0 && !isPerformingPerchHop) {
                    emitPerchedDragonBreathStream(perchLoc, currentYaw, nearestPlayer, spawnCloud = (step % 20 == 0))
                }
            } else {
                dragon.phase = EnderDragon.Phase.SEARCH_FOR_BREATH_ATTACK_TARGET
            }

            val locked = perchLoc.clone().apply {
                yaw = currentYaw
                pitch = 0f
            }
            dragon.teleport(locked)
        }
    }

    private fun emitPerchedDragonBreathStream(
        perchLoc: Location,
        dragonYaw: Float,
        targetPlayer: Player,
        spawnCloud: Boolean
    ) {
        val yawRad = Math.toRadians(dragonYaw.toDouble())
        val forward = Vector(sin(yawRad), 0.0, -cos(yawRad)).normalize()
        val mouthOrigin = perchLoc.clone().add(forward.clone().multiply(4.2)).add(0.0, 2.0, 0.0)
        val streamVec = targetPlayer.location.clone().add(0.0, 0.8, 0.0).toVector().subtract(mouthOrigin.toVector())
        val streamDist = streamVec.length().coerceIn(4.0, 14.0)
        if (streamVec.lengthSquared() < 1e-4) return
        val streamDir = streamVec.normalize()
        val streamEnd = mouthOrigin.clone().add(streamDir.clone().multiply(streamDist))

        world.playSound(mouthOrigin, Sound.ENTITY_ENDER_DRAGON_GROWL, SoundCategory.HOSTILE, 1.4f, 1.15f)
        val dust = dynamicDustTransition(1.5f)

        var d = 0.8
        while (d <= streamDist) {
            val pt = mouthOrigin.clone().add(streamDir.clone().multiply(d))
            world.spawnParticle(Particle.DRAGON_BREATH, pt, 2, 0.25, 0.25, 0.25, 0.02, 1.0f)
            world.spawnParticle(Particle.DUST_COLOR_TRANSITION, pt, 1, 0.2, 0.2, 0.2, 0.0, dust)
            if (currentPhase == DragonPhaseType.CRIMSON) {
                world.spawnParticle(Particle.FLAME, pt, 1, 0.15, 0.15, 0.15, 0.01)
            }
            d += 1.2
        }

        // Single-pass 3D segment collision test against world.players
        val breathSource = DamageSource.builder(DamageType.DRAGON_BREATH)
            .withCausingEntity(dragon)
            .withDirectEntity(dragon)
            .build()
        val a = mouthOrigin.toVector()
        val b = streamEnd.toVector()
        for (p in world.players) {
            if (!isValidPlayer(p)) continue
            val dx = p.location.x - perchLoc.x
            val dz = p.location.z - perchLoc.z
            if ((dx * dx + dz * dz) <= 9.0) continue

            val pMid = p.location.add(0.0, 0.9, 0.0).toVector()
            if (pointToSegmentDistanceSquared(pMid, a, b) <= 4.0) { // 2.0^2
                p.damage(2.0, breathSource)
                onDragonAttackHit(p, 2.0)
            }
        }

        if (spawnCloud) {
            val cloudTarget = mouthOrigin.clone().add(streamDir.clone().multiply(streamDist.coerceAtMost(10.0)))
            val groundSpot = snapToSolidGroundBelow(cloudTarget)
            world.spawn(groundSpot, AreaEffectCloud::class.java, CreatureSpawnEvent.SpawnReason.CUSTOM) { cloud ->
                cloud.ownerUniqueId = dragonId
                cloud.setParticle(Particle.DRAGON_BREATH, 1.0f)
                cloud.duration = 90
                cloud.radius = 2.6f
                cloud.radiusPerTick = -0.01f
                cloud.reapplicationDelay = 10
                cloud.addCustomEffect(PotionEffect(PotionEffectType.INSTANT_DAMAGE, 1, 0), true)
            }
        }
    }

    private fun executeSinglePerchedHopSlam(
        perchLoc: Location,
        includeMultiNormal: Boolean,
        gen: Int,
        onFinished: () -> Unit
    ) {
        if (gen != attackGeneration || !ensureLiveDragon() || hasDied || inTotemClimax) return
        isPerformingPerchHop = true

        val apexLoc = perchLoc.clone().add(0.0, 18.0, 0.0)
        world.playSound(perchLoc, Sound.ENTITY_ENDER_DRAGON_FLAP, SoundCategory.HOSTILE, 6f, 0.8f)
        world.playSound(perchLoc, Sound.ENTITY_ENDER_DRAGON_GROWL, SoundCategory.HOSTILE, 6f, 1.1f)

        if (includeMultiNormal) {
            spawnSymmetricMirrorDecoyDragons(perchLoc)
        }

        val riseTicks = 18
        val slamTicks = 14
        val totalTicks = riseTicks + slamTicks
        var tick = 0
        var hopTask: BukkitTask? = null
        hopTask = runTimer(1L, 1L) {
            tick++
            if (gen != attackGeneration || !ensureLiveDragon() || hasDied || inTotemClimax) {
                cancelTask(hopTask)
                isPerformingPerchHop = false
                return@runTimer
            }

            val curY = if (tick <= riseTicks) {
                val t = tick.toDouble() / riseTicks
                perchLoc.y + (18.0 * (t * (2.0 - t)))
            } else {
                val t = (tick - riseTicks).toDouble() / slamTicks
                apexLoc.y - (18.0 * (t * t))
            }

            val stepLoc = Location(world, perchLoc.x, curY, perchLoc.z, dragon.location.yaw, 0f)
            dragon.teleport(stepLoc)
            dragon.phase = EnderDragon.Phase.HOVER

            if (tick >= totalTicks) {
                cancelTask(hopTask)
                isPerformingPerchHop = false
                dragon.teleport(perchLoc)
                dragon.phase = EnderDragon.Phase.SEARCH_FOR_BREATH_ATTACK_TARGET
                impactDiveGround(perchLoc)
                onFinished()
            }
        }
    }

    // ========================================================================
    // SKILL 4: SLOWER DRAGON BEAM (SLOW -> AVERAGE -> SLOW + FIREWORK HITS)
    // ========================================================================

    fun triggerLaserSequence(fromTotemHover: Boolean = false) {
        if (!ensureLiveDragon() || inAttackSequence || hasDied) return
        if (!fromTotemHover && inTotemClimax) return

        val gen = ++attackGeneration
        inAttackSequence = true
        if (fromTotemHover) {
            isFiringTotemBeam = true
        }
        lastCycleStepMillis = System.currentTimeMillis()

        val startLoc = dragon.location.clone()
        val fixedHoverLoc = if (fromTotemHover) {
            (totemHoverLocation ?: getPortalPerchLocation().clone().add(0.0, 32.0, 0.0)).clone()
        } else {
            Location(world, 0.5, 84.0, 0.5)
        }

        var prevLoc = startLoc.clone()
        val flyToCenterTicks = if (fromTotemHover) 0 else 30
        val sonicChargeTicks = 35
        val spiralLaserTicks = 150
        val totalTicks = flyToCenterTicks + sonicChargeTicks + spiralLaserTicks

        var accumulatedProgress = 0.0
        var totalWeightIntegral = 0.0
        for (i in 1..spiralLaserTicks) {
            val t = i.toDouble() / spiralLaserTicks
            totalWeightIntegral += 0.40 + 1.05 * sin(PI * t)
        }

        var tick = 0
        var laserTask: BukkitTask? = null
        laserTask = runTimer(1L, 1L) {
            tick++
            if (gen != attackGeneration || !ensureLiveDragon() || hasDied || (!fromTotemHover && inTotemClimax) || tick > totalTicks) {
                cancelTask(laserTask)
                isFiringTotemBeam = false
                if (gen == attackGeneration) {
                    inAttackSequence = false
                    lastCycleStepMillis = System.currentTimeMillis()
                    if (dragon.isValid && !hasDied && !inTotemClimax) {
                        dragon.phase = EnderDragon.Phase.CIRCLING
                    }
                }
                return@runTimer
            }

            if (tick <= flyToCenterTicks) {
                val t = tick.toDouble() / flyToCenterTicks
                val smoothT = t * t * (3.0 - 2.0 * t)
                val curVec = startLoc.toVector().multiply(1.0 - smoothT).add(fixedHoverLoc.toVector().multiply(smoothT))
                val curLoc = curVec.toLocation(world)

                val delta = curVec.clone().subtract(prevLoc.toVector())
                if (delta.lengthSquared() > 1e-4) {
                    val look = curLoc.clone().setDirection(delta.multiply(-1.0))
                    curLoc.yaw = look.yaw
                    curLoc.pitch = look.pitch
                }
                prevLoc = curLoc.clone()

                if (tick % 7 == 0) {
                    world.playSound(curLoc, Sound.ENTITY_ENDER_DRAGON_FLAP, SoundCategory.HOSTILE, 5f, 1.0f)
                }
                dragon.teleport(curLoc)
                return@runTimer
            }

            if (tick <= flyToCenterTicks + sonicChargeTicks) {
                val chargeStep = tick - flyToCenterTicks
                if (chargeStep == 1) {
                    world.playSound(fixedHoverLoc, Sound.ENTITY_WARDEN_SONIC_CHARGE, SoundCategory.HOSTILE, 10f, 0.9f)
                    world.playSound(fixedHoverLoc, Sound.BLOCK_BELL_RESONATE, SoundCategory.HOSTILE, 8f, 1.2f)
                }

                fixedHoverLoc.yaw = (fixedHoverLoc.yaw + 5f) % 360f
                fixedHoverLoc.pitch = 0f
                dragon.teleport(fixedHoverLoc)
                dragon.phase = EnderDragon.Phase.HOVER

                val headLoc = fixedHoverLoc.clone().add(0.0, 2.0, 0.0)
                world.spawnParticle(Particle.END_ROD, headLoc, 10, 2.0, 2.0, 2.0, 0.05)
                world.spawnParticle(Particle.FIREWORK, headLoc, 6, 1.5, 1.5, 1.5, 0.06)
                world.spawnParticle(Particle.DUST_COLOR_TRANSITION, headLoc, 12, 1.5, 1.5, 1.5, 0.0, dynamicDustTransition())
                if (chargeStep % 8 == 0) {
                    world.spawnParticle(Particle.FLASH, headLoc, 1, 0.2, 0.2, 0.2, 0.0, currentDynamicPrimaryColor())
                }
                return@runTimer
            }

            val laserStep = tick - (flyToCenterTicks + sonicChargeTicks)
            if (laserStep == 1) {
                world.playSound(fixedHoverLoc, Sound.ENTITY_WARDEN_SONIC_BOOM, SoundCategory.HOSTILE, 10f, 0.85f)
                world.playSound(fixedHoverLoc, Sound.ENTITY_ENDER_DRAGON_GROWL, SoundCategory.HOSTILE, 8f, 0.75f)
                world.spawnParticle(Particle.FLASH, fixedHoverLoc.clone().add(0.0, 2.0, 0.0), 3, 0.3, 0.3, 0.3, 0.0, Color.WHITE)
            }

            val rawT = laserStep.toDouble() / spiralLaserTicks
            val speedWeight = 0.40 + 1.05 * sin(PI * rawT)
            accumulatedProgress += speedWeight / totalWeightIntegral
            val spiralProgress = accumulatedProgress.coerceIn(0.0, 1.0)

            val currentRadius = 2.0 + spiralProgress * 42.0
            val angleDeg = (spiralProgress * 1620.0) % 360.0
            val angleRad = Math.toRadians(angleDeg)

            val targetX = 0.5 + cos(angleRad) * currentRadius
            val targetZ = 0.5 + sin(angleRad) * currentRadius
            val bx = targetX.toInt()
            val bz = targetZ.toInt()
            val targetY = if (world.isChunkLoaded(bx shr 4, bz shr 4)) {
                (world.getHighestBlockYAt(bx, bz) + 1).toDouble().coerceAtLeast(57.0)
            } else {
                64.0
            }
            val groundTargetLoc = Location(world, targetX, targetY, targetZ)

            val beamOrigin = fixedHoverLoc.clone().add(0.0, 1.5, 0.0)
            val beamVec = groundTargetLoc.toVector().subtract(beamOrigin.toVector())

            val dragonLook = fixedHoverLoc.clone().setDirection(beamVec.clone().multiply(-1.0))
            fixedHoverLoc.yaw = dragonLook.yaw
            fixedHoverLoc.pitch = dragonLook.pitch
            dragon.teleport(fixedHoverLoc)
            dragon.phase = EnderDragon.Phase.HOVER
            if (fromTotemHover) {
                totemHoverLocation = fixedHoverLoc.clone()
            }

            fireSpiralingLaserBeam(beamOrigin, groundTargetLoc, laserStep)
        }
    }

    /**
     * Condensed laser beam using O(N) single-pass 3D segment math (zero per-step spatial entity queries).
     */
    private fun fireSpiralingLaserBeam(beamOrigin: Location, groundImpactLoc: Location, stepTick: Int) {
        val a = beamOrigin.toVector()
        val b = groundImpactLoc.toVector()
        val diff = b.clone().subtract(a)
        val totalDist = diff.length()
        if (totalDist < 1e-4) return
        val dir = diff.clone().multiply(1.0 / totalDist)

        val dust = dynamicDustTransition(1.9f)

        // 1. Visual beam trail
        var d = 0.0
        var stepIdx = 0
        while (d <= totalDist) {
            val pt = beamOrigin.clone().add(dir.clone().multiply(d))
            world.spawnParticle(Particle.END_ROD, pt, 2, 0.04, 0.04, 0.04, 0.0)
            world.spawnParticle(Particle.DRAGON_BREATH, pt, 2, 0.06, 0.06, 0.06, 0.0, 1.0f)
            world.spawnParticle(Particle.DUST_COLOR_TRANSITION, pt, 2, 0.05, 0.05, 0.05, 0.0, dust)
            if (stepIdx % 3 == 0) {
                world.spawnParticle(Particle.FIREWORK, pt, 1, 0.06, 0.06, 0.06, 0.02)
            }
            d += 0.5
            stepIdx++
        }

        // 2. Single-pass 3D segment damage against world.players
        for (p in world.players) {
            if (!isValidPlayer(p)) continue
            val feet = p.location.toVector()
            val head = p.eyeLocation.toVector()
            val minSegDistSq = min(
                pointToSegmentDistanceSquared(feet, a, b),
                pointToSegmentDistanceSquared(head, a, b)
            )
            val hitImpactSq = feet.distanceSquared(b)
            if (minSegDistSq <= 4.84 || hitImpactSq <= 7.84) { // 2.2^2 beam / 2.8^2 impact
                inflictUnavoidableLaserDamage(p, 4.0)
            }
        }

        // 3. Single Enderman sweep along beam & impact
        for (enderman in dragon.location.getNearbyEntitiesByType(Enderman::class.java, 64.0)) {
            if (!enderman.isValid || enderman.isDead) continue
            val eMid = enderman.location.add(0.0, 1.4, 0.0).toVector()
            if (pointToSegmentDistanceSquared(eMid, a, b) <= 6.25 || eMid.distanceSquared(b) <= 12.25) {
                world.spawnParticle(Particle.PORTAL, enderman.location.add(0.0, 1.5, 0.0), 25, 0.4, 0.8, 0.4, 0.2)
                world.playSound(enderman.location, Sound.ENTITY_ENDERMAN_DEATH, SoundCategory.HOSTILE, 1.2f, 0.8f)
                enderman.health = 0.0
            }
        }

        // 4. Impact particles & firework explosive hits
        val hitLoc = groundImpactLoc.clone().add(0.0, 0.4, 0.0)
        world.spawnParticle(Particle.FLASH, hitLoc, 1, 0.2, 0.2, 0.2, 0.0, currentDynamicPrimaryColor())
        world.spawnParticle(Particle.EXPLOSION, hitLoc, 2, 0.5, 0.2, 0.5, 0.0)
        world.spawnParticle(Particle.BLOCK, hitLoc, 25, 0.8, 0.3, 0.8, 0.15, endStoneData)
        world.spawnParticle(Particle.DRAGON_BREATH, groundImpactLoc, 25, 1.2, 0.3, 1.2, 0.05, 1.0f)
        world.spawnParticle(Particle.GUST, hitLoc, 2, 0.6, 0.2, 0.6, 0.0)
        world.spawnParticle(Particle.CAMPFIRE_COSY_SMOKE, groundImpactLoc, 6, 0.6, 0.2, 0.6, 0.03)
        world.spawnParticle(Particle.FIREWORK, hitLoc, 16, 0.55, 0.45, 0.55, 0.18)
        world.spawnParticle(Particle.ELECTRIC_SPARK, hitLoc, 10, 0.6, 0.35, 0.6, 0.12)

        if (stepTick % 3 == 0) {
            world.playSound(groundImpactLoc, Sound.ENTITY_DRAGON_FIREBALL_EXPLODE, SoundCategory.HOSTILE, 3.0f, 1.2f)
            world.playSound(groundImpactLoc, Sound.ENTITY_GENERIC_EXPLODE, SoundCategory.HOSTILE, 2.5f, 0.9f)
            world.playSound(groundImpactLoc, Sound.ITEM_MACE_SMASH_GROUND, SoundCategory.HOSTILE, 2.5f, 0.8f)
            world.playSound(groundImpactLoc, Sound.ENTITY_FIREWORK_ROCKET_BLAST, SoundCategory.HOSTILE, 2.2f, 1.1f)
        }
        if (stepTick % 12 == 0) {
            world.playSound(groundImpactLoc, Sound.ENTITY_WARDEN_SONIC_BOOM, SoundCategory.HOSTILE, 3.5f, 1.3f)
            world.playSound(groundImpactLoc, Sound.ENTITY_FIREWORK_ROCKET_TWINKLE, SoundCategory.HOSTILE, 2.5f, 1.0f)
        }
    }

    private fun inflictUnavoidableLaserDamage(player: Player, damage: Double) {
        player.noDamageTicks = 0
        val unblockableSource = DamageSource.builder(DamageType.SONIC_BOOM)
            .withCausingEntity(dragon)
            .withDirectEntity(dragon)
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
        onDragonAttackHit(player, damage)
    }

    // ========================================================================
    // PHASE 6 (TOTEM CLIMAX): TOTEM PARTICLES, HEARTBEAT FIREWORK FLASH & CYCLE (SHOCKWAVE > BEAM)
    // ========================================================================

    private fun triggerTotemShockwaveAttack() {
        if (!inTotemClimax || isTotemAscending || inAttackSequence || hasDied) return
        val gen = ++attackGeneration
        inAttackSequence = true
        lastCycleStepMillis = System.currentTimeMillis()

        val dLoc = dragon.location.clone().add(0.0, 2.0, 0.0)
        val portalLoc = getPortalPerchLocation()

        world.playSound(dLoc, Sound.ENTITY_WARDEN_HEARTBEAT, SoundCategory.HOSTILE, 10f, 1.4f)
        world.playSound(portalLoc, Sound.ENTITY_WARDEN_SONIC_BOOM, SoundCategory.HOSTILE, 8f, 0.85f)
        world.spawnParticle(Particle.EXPLOSION_EMITTER, dLoc, 2)
        world.spawnParticle(Particle.FLASH, dLoc, 3, 0.4, 0.4, 0.4, 0.0, Color.WHITE)
        world.spawnParticle(Particle.FIREWORK, dLoc, 45, 2.0, 2.0, 2.0, 0.3)
        world.spawnParticle(Particle.TOTEM_OF_UNDYING, dLoc, 50, 2.0, 2.0, 2.0, 0.25)

        spawnConcentricShockwaves(portalLoc)

        runLater(45L) {
            if (gen == attackGeneration) {
                inAttackSequence = false
                lastCycleStepMillis = System.currentTimeMillis()
            }
        }
    }

    private fun popTotemAndAscendCenter() {
        if (totemPopped) return
        totemPopped = true
        val gen = ++attackGeneration
        inAttackSequence = true
        isPerchedNow = false
        isPerformingPerchHop = false
        isFiringTotemBeam = false
        inTotemClimax = true
        isTotemAscending = true
        totemCycleIndex = 0
        totemRepulseTimerTicks = 0

        currentHealth = 15.0
        dragon.persistentDataContainer.set(MobKeys.BOSS_CUSTOM_HEALTH, PersistentDataType.DOUBLE, currentHealth)
        if (dragon.isValid) {
            dragon.health = 10.0
            dragon.equipment.setItemInMainHand(ItemStack(Material.AIR))
        }
        updatePhase(DragonPhaseType.ENDER)

        val popLoc = dragon.location.clone()
        world.playSound(popLoc, Sound.ITEM_TOTEM_USE, SoundCategory.PLAYERS, 10f, 1f)
        world.spawnParticle(Particle.TOTEM_OF_UNDYING, popLoc.clone().add(0.0, 2.5, 0.0), 350, 3.0, 3.0, 3.0, 0.55)
        world.spawnParticle(Particle.FLASH, popLoc.clone().add(0.0, 2.5, 0.0), 3, 0.5, 0.5, 0.5, 0.0, Color.WHITE)
        world.spawnParticle(Particle.FIREWORK, popLoc.clone().add(0.0, 2.5, 0.0), 60, 2.0, 2.0, 2.0, 0.35)

        val perchBase = getPortalPerchLocation()
        val finalFloatLoc = perchBase.clone().add(0.0, 32.0, 0.0)
        totemHoverLocation = finalFloatLoc.clone()

        val startPos = dragon.location.clone()
        val ascendTicks = 75
        var step = 0
        var prevLoc = startPos.clone()
        var ascendTask: BukkitTask? = null
        ascendTask = runTimer(1L, 1L) {
            step++
            if (gen != attackGeneration || !ensureLiveDragon() || hasDied) {
                cancelTask(ascendTask)
                return@runTimer
            }

            val t = (step.toDouble() / ascendTicks).coerceIn(0.0, 1.0)
            val smoothT = t * t * (3.0 - 2.0 * t)
            val curVec = startPos.toVector().multiply(1.0 - smoothT).add(finalFloatLoc.toVector().multiply(smoothT))
            val curLoc = curVec.toLocation(world)

            val delta = curVec.clone().subtract(prevLoc.toVector())
            if (delta.lengthSquared() > 1e-4) {
                val look = curLoc.clone().setDirection(delta.multiply(-1.0))
                curLoc.yaw = look.yaw
                curLoc.pitch = 0f
            }
            prevLoc = curLoc.clone()

            dragon.teleport(curLoc)
            dragon.phase = EnderDragon.Phase.HOVER

            world.spawnParticle(Particle.DRAGON_BREATH, curLoc.clone().add(0.0, 2.0, 0.0), 10, 1.8, 1.8, 1.8, 0.05, 1.0f)
            world.spawnParticle(Particle.TOTEM_OF_UNDYING, curLoc.clone().add(0.0, 2.0, 0.0), 16, 2.0, 1.8, 2.0, 0.12)
            if (step % 18 == 0) {
                val pulseLoc = curLoc.clone().add(0.0, 2.0, 0.0)
                world.spawnParticle(Particle.EXPLOSION_EMITTER, pulseLoc, 1)
                world.spawnParticle(Particle.FLASH, pulseLoc, 2, 0.3, 0.3, 0.3, 0.0, currentDynamicPrimaryColor())
                world.spawnParticle(Particle.FLASH, pulseLoc, 2, 0.4, 0.4, 0.4, 0.0, Color.WHITE)
                world.spawnParticle(Particle.FIREWORK, pulseLoc, 45, 2.0, 2.0, 2.0, 0.3)
                world.spawnParticle(Particle.TOTEM_OF_UNDYING, pulseLoc, 40, 2.2, 2.0, 2.2, 0.25)
                world.playSound(curLoc, Sound.ENTITY_WARDEN_HEARTBEAT, SoundCategory.HOSTILE, 8f, 1.0f)
            }

            if (step >= ascendTicks) {
                cancelTask(ascendTask)
                isTotemAscending = false
                inAttackSequence = false
                lastCycleStepMillis = System.currentTimeMillis()
                totemHoverLocation = curLoc.clone()
            }
        }

        // Portal Levitation Stream + Totem Particles + Heartbeat Big Firework Flash & Repulse Loop
        var portalLoopTask: BukkitTask? = null
        portalLoopTask = runTimer(1L, 5L) {
            if (!ensureLiveDragon() || hasDied) {
                cancelTask(portalLoopTask)
                return@runTimer
            }
            val pCenter = getPortalPerchLocation()

            for (h in 1..30 step 3) {
                val colPt = pCenter.clone().add(0.0, h.toDouble(), 0.0)
                world.spawnParticle(Particle.BUBBLE_POP, colPt, 8, 1.8, 1.2, 1.8, 0.05)
                world.spawnParticle(Particle.END_ROD, colPt, 2, 1.4, 1.0, 1.4, 0.02)
            }

            for (p in world.players) {
                if (!isValidPlayer(p)) continue
                val dx = p.location.x - pCenter.x
                val dz = p.location.z - pCenter.z
                if ((dx * dx + dz * dz) <= 25.0 && p.location.y in (pCenter.y - 2.0)..(pCenter.y + 36.0)) {
                    p.addPotionEffect(PotionEffect(PotionEffectType.LEVITATION, 35, 5, false, false, true))
                    p.addPotionEffect(PotionEffect(PotionEffectType.SLOW_FALLING, 140, 0, false, false, true))
                }
            }

            if (!isTotemAscending) {
                totemRepulseTimerTicks += 5
                val dLoc = dragon.location.clone().add(0.0, 2.0, 0.0)

                world.spawnParticle(Particle.TOTEM_OF_UNDYING, dLoc, 10, 2.2, 1.8, 2.2, 0.14)

                if (totemRepulseTimerTicks % 25 == 0) {
                    val pitch = (0.9f + (totemRepulseTimerTicks / 140.0f) * 0.9f).coerceAtMost(2.0f)
                    world.playSound(dLoc, Sound.ENTITY_WARDEN_HEARTBEAT, SoundCategory.HOSTILE, 10f, pitch)
                    world.spawnParticle(Particle.EXPLOSION_EMITTER, dLoc, 1)
                    world.spawnParticle(Particle.FLASH, dLoc, 1, 0.2, 0.2, 0.2, 0.0, currentDynamicPrimaryColor())
                    world.spawnParticle(Particle.DRAGON_BREATH, dLoc, 45, 2.5, 2.0, 2.5, 0.08, 1.0f)
                    world.spawnParticle(Particle.FLASH, dLoc, 2, 0.4, 0.4, 0.4, 0.0, Color.WHITE)
                    world.spawnParticle(Particle.FIREWORK, dLoc, 50, 2.2, 2.2, 2.2, 0.32)
                    world.spawnParticle(Particle.TOTEM_OF_UNDYING, dLoc, 35, 2.2, 2.0, 2.2, 0.22)
                }

                if (totemRepulseTimerTicks >= 140) {
                    totemRepulseTimerTicks = 0
                    world.playSound(dLoc, Sound.ENTITY_WARDEN_SONIC_BOOM, SoundCategory.HOSTILE, 10f, 0.8f)
                    world.playSound(dLoc, Sound.ENTITY_GENERIC_EXPLODE, SoundCategory.HOSTILE, 8f, 0.7f)
                    world.spawnParticle(Particle.EXPLOSION_EMITTER, dLoc, 3)
                    world.spawnParticle(Particle.FLASH, dLoc, 3, 0.5, 0.5, 0.5, 0.0, Color.WHITE)
                    world.spawnParticle(Particle.FIREWORK, dLoc, 65, 2.5, 2.5, 2.5, 0.35)

                    for (p in world.players) {
                        if (!isValidPlayer(p)) continue
                        if (p.location.distanceSquared(dLoc) <= 324.0) { // 18^2
                            p.removePotionEffect(PotionEffectType.LEVITATION)
                            val push = p.location.toVector().subtract(dLoc.toVector())
                            if (push.lengthSquared() > 1e-4) push.normalize() else push.setX(1.0)
                            p.velocity = push.multiply(2.2).setY(-0.6)
                            p.sendActionBar(
                                "<bold><light_purple>[Ender Dragon]</light_purple></bold> <red>The dragon's heartbeat repulsed you! Ride the portal stream back up!</red>".mm()
                            )
                        }
                    }
                }
            }
        }
    }

    // ========================================================================
    // 64-BLOCK CIRCULAR SLAM SHOCKWAVE (CHUNK-SAFE + CACHED ENDERMAN CHECK)
    // ========================================================================

    private fun spawnConcentricShockwaves(center: Location) {
        val unblockableSource = DamageSource.builder(DamageType.MOB_ATTACK)
            .withCausingEntity(dragon)
            .withDirectEntity(dragon)
            .build()

        var step = 0
        val maxSteps = 80 // 80 steps * 0.8 blocks/tick = 64.0 blocks radius
        val hitPlayers = HashSet<UUID>()
        var cachedEndermen: Collection<Enderman> = emptyList()
        var task: BukkitTask? = null
        task = runTimer(1L, 1L) {
            step++
            if (step > maxSteps || !ensureLiveDragon() || hasDied) {
                cancelTask(task)
                return@runTimer
            }

            val radius = step * 0.8
            val pointCount = (radius * 4.0).toInt().coerceIn(20, 110)
            val dynDust = dynamicDustOptions(1.55f)

            for (i in 0 until pointCount) {
                val angle = 2.0 * PI * i / pointCount
                val x = center.x + cos(angle) * radius
                val z = center.z + sin(angle) * radius
                val bx = x.toInt()
                val bz = z.toInt()
                if (!world.isChunkLoaded(bx shr 4, bz shr 4)) continue

                val y = (world.getHighestBlockYAt(bx, bz) + 1).toDouble()
                val pLoc = Location(world, x, y + 0.15, z)

                world.spawnParticle(Particle.DRAGON_BREATH, pLoc, 1, 0.15, 0.05, 0.15, 0.0, 1.0f)
                world.spawnParticle(Particle.DUST, pLoc, 1, 0.15, 0.05, 0.15, 0.0, dynDust)
                if (i % 2 == 0) {
                    world.spawnParticle(Particle.FIREWORK, pLoc, 1, 0.12, 0.08, 0.12, 0.03)
                }
                if (i % 4 == 0) {
                    world.spawnParticle(Particle.END_ROD, pLoc, 1, 0.1, 0.05, 0.1, 0.01)
                    world.spawnParticle(currentPhase.accentParticle, pLoc, 1, 0.1, 0.05, 0.1, 0.0)
                }
            }

            if (step % 5 == 1) {
                cachedEndermen = center.getNearbyEntitiesByType(Enderman::class.java, 66.0)
            }
            for (enderman in cachedEndermen) {
                if (!enderman.isValid || enderman.isDead) continue
                val dx = enderman.location.x - center.x
                val dz = enderman.location.z - center.z
                val dist = sqrt(dx * dx + dz * dz)
                if (abs(dist - radius) <= 1.2) {
                    world.spawnParticle(Particle.PORTAL, enderman.location.add(0.0, 1.5, 0.0), 20, 0.4, 0.8, 0.4, 0.2)
                    enderman.health = 0.0
                }
            }

            for (p in world.players) {
                if (!isValidPlayer(p) || p.uniqueId in hitPlayers) continue
                val dx = p.location.x - center.x
                val dz = p.location.z - center.z
                val dist = sqrt(dx * dx + dz * dz)
                if (abs(dist - radius) <= 1.1) {
                    val pbx = p.location.blockX
                    val pbz = p.location.blockZ
                    if (!world.isChunkLoaded(pbx shr 4, pbz shr 4)) continue
                    val groundY = (world.getHighestBlockYAt(pbx, pbz) + 1).toDouble()
                    if (p.location.y <= groundY + 0.75) {
                        hitPlayers.add(p.uniqueId)
                        p.damage(10.0, unblockableSource)
                        onDragonAttackHit(p, 10.0)
                        p.velocity = p.velocity.add(Vector(0.0, 0.42, 0.0))
                    }
                }
            }
        }
    }

    // ========================================================================
    // CAGED TOWER GUARD PHANTOMS & PEARL SHATTERING
    // ========================================================================

    private fun setupCagedTowerPhantoms() {
        if (!config.cagedTowerPhantoms) return

        spikePillars.forEach { pillarVec ->
            val topLoc = pillarVec.toLocation(world)
            if (!world.isChunkLoaded(topLoc.blockX shr 4, topLoc.blockZ shr 4)) return@forEach

            val hasBars = (topLoc.block.type == Material.IRON_BARS) ||
                    (topLoc.clone().add(0.0, 1.0, 0.0).block.type == Material.IRON_BARS)

            if (hasBars) {
                listOf(
                    topLoc.clone().add(2.0, -2.0, 2.0),
                    topLoc.clone().add(-2.0, -2.0, 2.0),
                    topLoc.clone().add(-2.0, -2.0, -2.0),
                    topLoc.clone().add(2.0, -2.0, -2.0)
                ).forEach { it.block.type = Material.OBSIDIAN }

                spawnOrbitingGuardPhantom(topLoc)
            }
        }
    }

    private fun spawnOrbitingGuardPhantom(towerLoc: Location) {
        val phantom = world.spawn(towerLoc.clone().add(0.0, 8.0, 0.0), Phantom::class.java, CreatureSpawnEvent.SpawnReason.CUSTOM) { p ->
            p.persistentDataContainer.set(MobKeys.WITHER_TEMP_ENTITY, PersistentDataType.BYTE, 1)
            p.setAI(false)
            p.setInvulnerable(true)
        }

        var orbitAngle = 0.0
        var enrageDive = false
        var pTask: BukkitTask? = null
        pTask = runTimer(1L, 1L) {
            if (!phantom.isValid || !ensureLiveDragon() || hasDied) {
                phantom.remove()
                cancelTask(pTask)
                return@runTimer
            }

            if (!enrageDive) {
                orbitAngle = (orbitAngle + 3.0) % 360.0
                val rad = Math.toRadians(orbitAngle)
                val targetLoc = towerLoc.clone().add(cos(rad) * 10.0, 6.0, sin(rad) * 10.0)
                targetLoc.setDirection(towerLoc.toVector().subtract(targetLoc.toVector()))
                phantom.teleport(targetLoc)

                if (phantom.noDamageTicks > 0) {
                    enrageDive = true
                    phantom.setInvulnerable(false)
                    world.playSound(phantom.location, Sound.ENTITY_PHANTOM_HURT, SoundCategory.HOSTILE, 4f, 1f)
                }
            } else {
                val diveDir = towerLoc.toVector().subtract(phantom.location.toVector()).normalize().multiply(0.8)
                phantom.teleport(phantom.location.add(diveDir))

                if (phantom.location.distanceSquared(towerLoc) <= 4.0 || phantom.location.block.type == Material.IRON_BARS) {
                    for (x in -2..2) {
                        for (y in -3..3) {
                            for (z in -2..2) {
                                val b = towerLoc.clone().add(x.toDouble(), y.toDouble(), z.toDouble()).block
                                if (b.type == Material.IRON_BARS) b.type = Material.AIR
                            }
                        }
                    }
                    world.playSound(towerLoc, Sound.BLOCK_CHAIN_BREAK, SoundCategory.BLOCKS, 4f, 0.6f)
                    world.playSound(towerLoc, Sound.ENTITY_GENERIC_EXPLODE, SoundCategory.BLOCKS, 4f, 1.2f)
                    world.spawnParticle(Particle.EXPLOSION, towerLoc, 5)
                    phantom.remove()
                    cancelTask(pTask)
                }
            }
        }
    }

    private fun shatterEnderPearls(loc: Location, radius: Double) {
        if (!config.antiPearlFarming) return
        loc.getNearbyEntitiesByType(Item::class.java, radius).forEach { item ->
            if (item.itemStack.type == Material.ENDER_PEARL) {
                world.playSound(item.location, Sound.BLOCK_GLASS_BREAK, SoundCategory.BLOCKS, 0.7f, 1.6f)
                world.spawnParticle(Particle.BLOCK, item.location, 6, 0.1, 0.1, 0.1, Material.ENDER_CHEST.createBlockData())
                item.remove()
            }
        }
    }

    // ========================================================================
    // DEATH & CLEANUP
    // ========================================================================

    fun onDeath(killer: Player? = null) {
        if (hasDied) return
        hasDied = true
        attackGeneration++
        isPerchedNow = false
        isPerformingPerchHop = false
        isFiringTotemBeam = false

        cancelAllTasks()
        plugin.bossBarManager.unregisterById(dragonId)
        dragonTeam?.unregister()
        dragonTeam = null

        val participants = HashSet<Player>()
        killer?.let { participants.add(it) }
        val dLoc = dragon.location
        for (p in world.players) {
            if (p.location.distanceSquared(dLoc) <= 16384.0) { // 128^2
                participants.add(p)
            }
        }
        participants.forEach { BossKillTracker.recordBossKill(it, "ender_dragon") }

        world.playSound(dLoc, Sound.ENTITY_WARDEN_SONIC_BOOM, SoundCategory.HOSTILE, 6f, 0.5f)
        world.playSound(dLoc, Sound.ENTITY_ENDER_DRAGON_DEATH, SoundCategory.HOSTILE, 6f, 0.8f)

        val portalLoc = getPortalPerchLocation()
        ExperienceUtil.spawnLevelOrbs(portalLoc, config.expLevelsDropped, orbCount = 25)

        val dust = dynamicDustOptions()
        for (i in 0 until 72) {
            val angle = Math.toRadians(i * 5.0)
            val pDir = Vector(cos(angle), 0.0, sin(angle)).multiply(1.5)
            world.spawnParticle(Particle.DUST, portalLoc, 8, pDir.x, 0.1, pDir.z, 0.0, dust)
            world.spawnParticle(Particle.END_ROD, portalLoc, 4, pDir.x * 0.5, 0.1, pDir.z * 0.5, 0.05)
            world.spawnParticle(Particle.FIREWORK, portalLoc, 2, pDir.x * 0.6, 0.2, pDir.z * 0.6, 0.05)
        }

        killer?.sendMessage(
            """
            <gradient:#00b09b:#96c93d><bold>You have freed the end. You are no longer marked.</bold></gradient>
            <gray><i>(Hostile mobs will no longer spawn on the surface of the overworld. If you want to toggle this, do /tweakskompass surfacespawn)</i></gray>
            """.trimIndent().mm()
        )
    }

    fun forceCleanup() {
        attackGeneration++
        isPerchedNow = false
        isPerformingPerchHop = false
        isFiringTotemBeam = false
        cancelAllTasks()
        plugin.bossBarManager.unregisterById(dragonId)
        dragonTeam?.unregister()
        dragonTeam = null
        world.entities.forEach { ent ->
            if (ent.persistentDataContainer.has(MobKeys.WITHER_TEMP_ENTITY, PersistentDataType.BYTE)) {
                ent.remove()
            }
        }
    }

    // ========================================================================
    // GEOMETRY & TARGET HELPERS
    // ========================================================================

    private fun pointToSegmentDistanceSquared(p: Vector, a: Vector, b: Vector): Double {
        val abX = b.x - a.x
        val abY = b.y - a.y
        val abZ = b.z - a.z
        val abLenSq = abX * abX + abY * abY + abZ * abZ
        if (abLenSq < 1e-6) return p.distanceSquared(a)
        val apX = p.x - a.x
        val apY = p.y - a.y
        val apZ = p.z - a.z
        val t = ((apX * abX + apY * abY + apZ * abZ) / abLenSq).coerceIn(0.0, 1.0)
        val dx = p.x - (a.x + abX * t)
        val dy = p.y - (a.y + abY * t)
        val dz = p.z - (a.z + abZ * t)
        return dx * dx + dy * dy + dz * dz
    }

    private fun snapToSolidGroundBelow(loc: Location): Location {
        val bx = loc.blockX
        val bz = loc.blockZ
        if (world.isChunkLoaded(bx shr 4, bz shr 4)) {
            val minY = world.minHeight.coerceAtLeast(45)
            val startY = loc.blockY.coerceIn(minY, world.maxHeight - 2)
            for (y in startY downTo minY) {
                val block = world.getBlockAt(bx, y, bz)
                if (block.type.isSolid && !block.isLiquid) {
                    return Location(world, loc.x, y + 1.05, loc.z)
                }
            }
            val highestY = world.getHighestBlockYAt(bx, bz)
            if (highestY >= 45) {
                return Location(world, loc.x, highestY + 1.05, loc.z)
            }
        }
        val clampedX = loc.x.coerceIn(-38.0, 38.0)
        val clampedZ = loc.z.coerceIn(-38.0, 38.0)
        val cbx = clampedX.toInt()
        val cbz = clampedZ.toInt()
        val islandY = if (world.isChunkLoaded(cbx shr 4, cbz shr 4)) {
            world.getHighestBlockYAt(cbx, cbz).coerceAtLeast(58)
        } else {
            64
        }
        return Location(world, clampedX, islandY + 1.05, clampedZ)
    }

    private fun lerpAngleDegrees(current: Float, target: Float, maxDelta: Float): Float {
        var diff = ((target - current + 540f) % 360f) - 180f
        if (diff > maxDelta) diff = maxDelta
        if (diff < -maxDelta) diff = -maxDelta
        return current + diff
    }

    private fun getPortalPerchLocation(): Location {
        val bedrockY = if (world.isChunkLoaded(0, 0)) {
            world.getHighestBlockYAt(0, 0).coerceIn(58, 75)
        } else {
            64
        }
        return Location(world, 0.5, (bedrockY + 1).toDouble(), 0.5)
    }

    private fun resolveTargetPlayer(): Player? {
        val dLoc = dragon.location
        val followSq = config.followRange * config.followRange
        val candidates = mutableListOf<Player>()
        var nearestFallback: Player? = null
        var nearestFallbackSq = 16384.0 // 128^2

        for (p in world.players) {
            if (!isValidPlayer(p)) continue
            val dSq = p.location.distanceSquared(dLoc)
            if (dSq <= followSq) {
                candidates.add(p)
            } else if (dSq <= nearestFallbackSq) {
                nearestFallbackSq = dSq
                nearestFallback = p
            }
        }
        return if (candidates.isNotEmpty()) candidates.random() else nearestFallback
    }

    private fun isValidPlayer(player: Player): Boolean {
        return !player.isDead && (player.gameMode == GameMode.SURVIVAL || player.gameMode == GameMode.ADVENTURE)
    }

    private fun runLater(delay: Long, action: () -> Unit): BukkitTask {
        lateinit var task: BukkitTask
        task = Bukkit.getScheduler().runTaskLater(plugin, Runnable {
            try {
                if (!hasDied) action()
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