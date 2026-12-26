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
import org.bukkit.inventory.meta.FireworkMeta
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
import kotlin.math.floor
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
    private val enderChestData = Material.ENDER_CHEST.createBlockData()
    private val ironBarsData = Material.IRON_BARS.createBlockData()

    // Reusable scratch locations for zero-alloc hot loops
    private val scratchLoc = Location(null, 0.0, 0.0, 0.0)
    private val scratchDragonLoc = Location(null, 0.0, 0.0, 0.0)
    private val scratchPlayerLoc = Location(null, 0.0, 0.0, 0.0)

    private var cachedCrystals: List<EnderCrystal> = emptyList()
    private var crystalRefreshCounter: Int = 0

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
    private var isFlickeringCrystalTitle: Boolean = false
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

    // Pre-built FireworkEffects for silent True-Ending visual pops
    private val laserBurstFireworkEffect = FireworkEffect.builder()
        .with(FireworkEffect.Type.BURST)
        .withColor(Color.fromRGB(238, 0, 255), Color.fromRGB(241, 150, 255))
        .build()

    private val totemPopFireworkEffect1 = FireworkEffect.builder()
        .with(FireworkEffect.Type.BALL_LARGE)
        .withColor(Color.fromRGB(238, 0, 255), Color.fromRGB(241, 150, 255))
        .build()

    private val totemPopFireworkEffect2 = FireworkEffect.builder()
        .with(FireworkEffect.Type.BALL_LARGE)
        .withColor(Color.fromRGB(255, 51, 38), Color.fromRGB(255, 34, 52))
        .build()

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
        refreshCrystalCache()
        allCrystalsDestroyed = cachedCrystals.none { it.isValid && !it.isDead }

        setupTeam()
        configureDragonEntity(preserveCurrentHealth)
        syncNativeBossBar()
        setupCagedTowerPhantoms()
        scheduleCoreLoops()

        if (!preserveCurrentHealth) {
            dragon.getLocation(scratchDragonLoc)
            world.spawnParticle(Particle.DRAGON_BREATH, scratchDragonLoc, 140, 0.0, 0.0, 0.0, 1.0, 1.0f, true)
            world.spawnParticle(Particle.DRAGON_BREATH, scratchDragonLoc, 140, 0.0, 0.0, 0.0, 2.0, 1.0f, true)
        }
    }

    fun invalidateCrystalCache() {
        crystalRefreshCounter = 0
        refreshCrystalCache()
    }

    private fun refreshCrystalCache() {
        cachedCrystals = world.getEntitiesByClass(EnderCrystal::class.java).toList()
    }

    fun onAllCrystalsDestroyed() {
        if (allCrystalsDestroyed) return
        allCrystalsDestroyed = true
        cycleStepIndex = 0

        // True Ending crystal shatter celebration + gray/white BossBar title flicker
        dragon.getLocation(scratchDragonLoc)
        world.playSound(scratchDragonLoc, Sound.BLOCK_GLASS_BREAK, SoundCategory.HOSTILE, 7f, 2.0f)
        world.playSound(scratchDragonLoc, Sound.BLOCK_GLASS_BREAK, SoundCategory.HOSTILE, 7f, 0.5f)
        world.playSound(scratchDragonLoc, Sound.ITEM_TRIDENT_RETURN, SoundCategory.HOSTILE, 7f, 2.0f)
        world.playSound(scratchDragonLoc, Sound.ITEM_TRIDENT_RETURN, SoundCategory.HOSTILE, 7f, 0.7f)
        for (p in world.players) {
            p.getLocation(scratchPlayerLoc)
            if (scratchPlayerLoc.distanceSquared(scratchDragonLoc) <= 16384.0) {
                p.playSound(scratchPlayerLoc, Sound.BLOCK_BEACON_DEACTIVATE, SoundCategory.HOSTILE, 2f, 0.66f)
            }
        }

        isFlickeringCrystalTitle = true
        var flickerTick = 0
        var flickerTask: BukkitTask? = null
        flickerTask = runTimer(0L, 5L) {
            if (hasDied || !ensureLiveDragon() || flickerTick > 45) {
                isFlickeringCrystalTitle = false
                cancelTask(flickerTask)
                if (!hasDied && dragon.isValid) {
                    syncNativeBossBar()
                }
                return@runTimer
            }
            if (flickerTick == 20) {
                dragon.getLocation(scratchDragonLoc)
                scratchDragonLoc.y += 1.5
                world.spawnParticle(Particle.DRAGON_BREATH, scratchDragonLoc, 100, 0.0, 0.0, 0.0, 0.2, 1.0f, true)
                world.spawnParticle(Particle.DRAGON_BREATH, scratchDragonLoc, 100, 0.0, 0.0, 0.0, 0.4, 1.0f, true)
                world.playSound(scratchDragonLoc, Sound.ENTITY_ENDER_DRAGON_GROWL, SoundCategory.HOSTILE, 7f, 0.85f)
            }
            val colorTag = if ((flickerTick / 5) % 2 == 0) "<gray>" else "<white>"
            val closeTag = if ((flickerTick / 5) % 2 == 0) "</gray>" else "</white>"
            dragon.customName("$colorTag<bold>Ender Dragon</bold>$closeTag".mm())
            flickerTick += 5
        }
    }

    fun healFromCrystal(vanillaHealAmount: Double) {
        if (hasDied || inTotemClimax) return
        val scaledHeal = ((vanillaHealAmount / 1024.0) * config.maxHealth).coerceAtLeast(1.0)
        currentHealth = (currentHealth + scaledHeal).coerceAtMost(config.maxHealth)
        dragon.persistentDataContainer.set(MobKeys.BOSS_CUSTOM_HEALTH, PersistentDataType.DOUBLE, currentHealth)
        syncNativeBossBar()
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
        dragon.getAttribute(Attribute.SCALE)?.baseValue = 1.8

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
        if (!isFlickeringCrystalTitle && dragon.isValid) {
            val title = config.phaseTitles[currentPhase] ?: currentPhase.defaultTitle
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

    private val totemPalette = listOf(
        Color.fromRGB(46, 204, 113),
        Color.fromRGB(250, 204, 21),
        Color.fromRGB(168, 85, 247),
        Color.fromRGB(255, 255, 255)
    )
    private val voidPalette = listOf(
        Color.fromRGB(168, 85, 247),
        Color.fromRGB(217, 70, 239),
        Color.fromRGB(76, 29, 149)
    )
    private val crimsonPalette = listOf(
        Color.fromRGB(239, 68, 68),
        Color.fromRGB(249, 115, 22),
        Color.fromRGB(250, 204, 21)
    )
    private val ichorPalette = listOf(
        Color.fromRGB(236, 72, 153),
        Color.fromRGB(251, 191, 36),
        Color.fromRGB(190, 24, 93)
    )
    private val enderPalette = listOf(
        Color.fromRGB(88, 28, 135),
        Color.fromRGB(192, 132, 252),
        Color.fromRGB(255, 255, 255)
    )

    private fun getDynamicPaletteForCurrentState(): List<Color> {
        if (inTotemClimax) return totemPalette
        return when (currentPhase) {
            DragonPhaseType.VOID -> voidPalette
            DragonPhaseType.CRIMSON -> crimsonPalette
            DragonPhaseType.ICHOR -> ichorPalette
            DragonPhaseType.ENDER -> enderPalette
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
                    listOf(
                        CycleAttack.NON_DIRECT_SLAM,
                        CycleAttack.FIREBALL,
                        CycleAttack.DIRECT_SLAM
                    )
                } else {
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
            CycleAttack.PERCH_1_SLAM -> triggerControlledPerchSequence(listOf(SlamMode.DIRECT))
            CycleAttack.PERCH_2_SLAMS -> triggerControlledPerchSequence(listOf(SlamMode.DIRECT, SlamMode.DIRECT))
            CycleAttack.PERCH_P4 -> triggerControlledPerchSequence(listOf(SlamMode.DIRECT, SlamMode.MULTI_NORMAL, SlamMode.DIRECT))
            CycleAttack.PERCH_P5 -> triggerControlledPerchSequence(listOf(SlamMode.MULTI_NORMAL, SlamMode.MULTI_NORMAL, SlamMode.DIRECT))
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
    // CORE LOOPS, AMBIENT PORTAL PARTICLES & TRUE-ENDING GROUND GEYSERS
    // ========================================================================

    private fun scheduleCoreLoops() {
        // 1-Tick Loop: Dragon Trail & Totem Hover Lock
        runTimer(1L, 1L) {
            if (hasDied) return@runTimer
            if (!ensureLiveDragon() || dragon.isDead) return@runTimer

            if (config.dragonParticleTrail) {
                dragon.getLocation(scratchDragonLoc)
                scratchDragonLoc.y += 2.5
                world.spawnParticle(
                    Particle.DUST_COLOR_TRANSITION,
                    scratchDragonLoc,
                    3, 0.9, 0.6, 0.9, 0.0,
                    dynamicDustTransition()
                )
                world.spawnParticle(Particle.DRAGON_BREATH, scratchDragonLoc, 2, 0.6, 0.5, 0.6, 0.01, 1.0f)
                world.spawnParticle(currentPhase.accentParticle, scratchDragonLoc, 1, 0.5, 0.5, 0.5, 0.01)
                if (inTotemClimax) {
                    world.spawnParticle(Particle.TOTEM_OF_UNDYING, scratchDragonLoc, 3, 1.4, 1.0, 1.4, 0.08)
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

        // 4-Tick Loop: Portal Area Ambient Particles + True-Ending WHITE_ASH around End players
        runTimer(4L, 4L) {
            if (hasDied) return@runTimer
            tickPortalAmbientParticles()
            for (p in world.players) {
                if (!isValidPlayer(p)) continue
                p.getLocation(scratchPlayerLoc)
                if (scratchPlayerLoc.distanceSquared(portalCenter) <= 16384.0) {
                    p.spawnParticle(Particle.WHITE_ASH, scratchPlayerLoc, 5, 7.0, 7.0, 7.0, 1.0)
                }
            }
        }

        // 16-Tick Loop: Random Vertical True-Ending Ground-Ring -> Sky Geysers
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
                crystalRefreshCounter++
                if (crystalRefreshCounter >= 5) {
                    crystalRefreshCounter = 0
                    refreshCrystalCache()
                }
                if (!allCrystalsDestroyed && cachedCrystals.none { it.isValid && !it.isDead }) {
                    onAllCrystalsDestroyed()
                }
                if (config.crystalBeaconParticles && cachedCrystals.isNotEmpty()) {
                    val dust = dynamicDustTransition(1.3f)
                    scratchLoc.world = world
                    for (crystal in cachedCrystals) {
                        if (!crystal.isValid || crystal.isDead) continue
                        crystal.getLocation(scratchLoc)
                        val cx = scratchLoc.x
                        val baseY = scratchLoc.y + 1.0
                        val cz = scratchLoc.z
                        for (y in 0..24 step 2) {
                            scratchLoc.set(cx, baseY + y, cz)
                            world.spawnParticle(Particle.PORTAL, scratchLoc, 4, 0.15, 0.5, 0.15, 0.05)
                            world.spawnParticle(Particle.DUST_COLOR_TRANSITION, scratchLoc, 1, 0.1, 0.3, 0.1, 0.0, dust)
                        }
                        scratchLoc.set(cx, baseY + 14.0, cz)
                        world.spawnParticle(Particle.END_ROD, scratchLoc, 2, 0.0, 10.0, 0.0, 0.0, null, true)
                    }
                }
            }

            dragon.getLocation(scratchDragonLoc)
            if (scratchDragonLoc.distanceSquared(portalCenter) > config.maxCombatDistanceSquared) {
                dragon.teleport(portalCenter)
            }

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
        val floorY = (perchBase.y - 4.0).coerceAtLeast(58.0)
        val dust = dynamicDustTransition(1.5f)
        scratchLoc.world = world

        if (!isPerchedNow) {
            repeat(6) {
                val angle = Random.nextDouble(0.0, 2.0 * PI)
                val radius = Random.nextDouble(2.2, 3.6)
                scratchLoc.set(0.5 + cos(angle) * radius, floorY + Random.nextDouble(0.2, 1.4), 0.5 + sin(angle) * radius)
                world.spawnParticle(Particle.PORTAL, scratchLoc, 2, 0.1, 0.2, 0.1, 0.05)
                world.spawnParticle(Particle.DUST_COLOR_TRANSITION, scratchLoc, 1, 0.1, 0.15, 0.1, 0.0, dust)
            }
            scratchLoc.set(
                perchBase.x + Random.nextDouble(-0.6, 0.6),
                perchBase.y + Random.nextDouble(0.0, 2.5),
                perchBase.z + Random.nextDouble(-0.6, 0.6)
            )
            world.spawnParticle(Particle.END_ROD, scratchLoc, 1, 0.1, 0.2, 0.1, 0.01)
            scratchLoc.set(0.5, floorY + 0.5, 0.5)
            world.spawnParticle(Particle.DRAGON_BREATH, scratchLoc, 2, 1.6, 0.2, 1.6, 0.01, 1.0f)
        } else {
            repeat(12) {
                val angle = Random.nextDouble(0.0, 2.0 * PI)
                val radius = Random.nextDouble(2.4, 5.2)
                scratchLoc.set(0.5 + cos(angle) * radius, floorY + Random.nextDouble(0.2, 2.2), 0.5 + sin(angle) * radius)
                world.spawnParticle(Particle.DRAGON_BREATH, scratchLoc, 2, 0.2, 0.2, 0.2, 0.02, 1.0f)
                world.spawnParticle(Particle.DUST_COLOR_TRANSITION, scratchLoc, 2, 0.15, 0.2, 0.15, 0.0, dust)
                if (it % 3 == 0) {
                    world.spawnParticle(Particle.FIREWORK, scratchLoc, 1, 0.1, 0.1, 0.1, 0.03)
                }
            }
        }
    }

    /**
     * True-Ending style ground-ring (`wave_particle`) + vertical sky geyser (`dragon_entity`).
     */
    private fun spawnRandomGroundGeyserColumn() {
        val angle = Random.nextDouble(0.0, 2.0 * PI)
        val dist = Random.nextDouble(7.0, 36.0)
        val x = 0.5 + cos(angle) * dist
        val z = 0.5 + sin(angle) * dist
        val bx = floor(x).toInt()
        val bz = floor(z).toInt()
        if (!world.isChunkLoaded(bx shr 4, bz shr 4)) return

        val topY = world.getHighestBlockYAt(bx, bz)
        if (topY < 45) return
        val gy = topY + 1.0

        // Outward directional ground ring wave (like true_ending:ambience/wave_particle)
        scratchLoc.world = world
        scratchLoc.set(x, gy + 0.2, z)
        for (i in 0 until 18) {
            val theta = 2.0 * PI * i / 18.0
            world.spawnParticle(
                Particle.DRAGON_BREATH,
                scratchLoc,
                0,
                cos(theta), 0.0, sin(theta),
                0.08,
                1.0f
            )
        }

        var tick = 0
        var geyserTask: BukkitTask? = null
        geyserTask = runTimer(1L, 1L) {
            tick++
            if (hasDied || tick > 34) {
                cancelTask(geyserTask)
                return@runTimer
            }

            val dust = dynamicDustTransition(1.5f)
            scratchLoc.world = world
            if (tick <= 10) {
                val ringRadius = 0.5 + (tick / 10.0) * 1.1
                val points = 14
                for (i in 0 until points) {
                    val theta = 2.0 * PI * i / points
                    scratchLoc.set(x + cos(theta) * ringRadius, gy + 0.15, z + sin(theta) * ringRadius)
                    world.spawnParticle(Particle.DUST_COLOR_TRANSITION, scratchLoc, 1, 0.02, 0.02, 0.02, 0.0, dust)
                    if (i % 3 == 0) {
                        world.spawnParticle(Particle.PORTAL, scratchLoc, 1, 0.02, 0.05, 0.02, 0.02)
                    }
                }
                if (tick == 10) {
                    scratchLoc.set(x, gy + 0.2, z)
                    world.spawnParticle(Particle.FIREWORK, scratchLoc, 8, 0.3, 0.1, 0.3, 0.06)
                }
            } else {
                val climbStep = tick - 10
                scratchLoc.set(x, gy + climbStep * 0.95, z)
                world.spawnParticle(Particle.DUST_COLOR_TRANSITION, scratchLoc, 3, 0.08, 0.25, 0.08, 0.0, dust)
                world.spawnParticle(Particle.END_ROD, scratchLoc, 1, 0.04, 0.15, 0.04, 0.01)
                world.spawnParticle(Particle.DRAGON_BREATH, scratchLoc, 1, 0.06, 0.15, 0.06, 0.0, 1.0f)
                if (climbStep % 3 == 0) {
                    world.spawnParticle(Particle.FIREWORK, scratchLoc, 2, 0.08, 0.1, 0.08, 0.02)
                }
            }
        }
    }

    // ========================================================================
    // ENDERMAN INSTA-KILL HELPER
    // ========================================================================

    private fun instaKillEndermenAt(location: Location, radius: Double) {
        for (enderman in location.getNearbyEntitiesByType(Enderman::class.java, radius)) {
            if (enderman.isValid && !enderman.isDead) {
                enderman.getLocation(scratchLoc)
                scratchLoc.y += 1.5
                world.spawnParticle(Particle.PORTAL, scratchLoc, 25, 0.4, 0.8, 0.4, 0.2)
                world.playSound(scratchLoc, Sound.ENTITY_ENDERMAN_DEATH, SoundCategory.HOSTILE, 1.2f, 0.8f)
                enderman.health = 0.0
            }
        }
    }

    // ========================================================================
    // SKILL 1: ULTRA FIREBALL BARRAGE (ALTERNATING AIMED/SPREAD + SPLIT SHIELD DMG)
    // ========================================================================

    fun triggerUltraFireballSequence() {
        if (!ensureLiveDragon() || inAttackSequence || inTotemClimax || hasDied) return
        val gen = ++attackGeneration
        inAttackSequence = true
        lastCycleStepMillis = System.currentTimeMillis()

        val shotCount = when (currentPhase) {
            DragonPhaseType.VOID -> Random.nextInt(3, 5)
            DragonPhaseType.CRIMSON -> Random.nextInt(4, 6)
            DragonPhaseType.ICHOR, DragonPhaseType.ENDER -> Random.nextInt(6, 9)
        }

        val headLoc = dragon.location.clone().add(0.0, 2.0, 0.0)
        world.playSound(headLoc, Sound.BLOCK_ENDER_CHEST_OPEN, SoundCategory.HOSTILE, 6f, 0.5f)
        world.playSound(headLoc, Sound.ENTITY_ENDER_DRAGON_HURT, SoundCategory.HOSTILE, 6f, 0.7f)
        world.spawnParticle(Particle.FLASH, headLoc, 2, 0.3, 0.3, 0.3, 0.0, currentDynamicPrimaryColor())

        runLater(16L) {
            if (gen == attackGeneration && ensureLiveDragon() && !hasDied && !inTotemClimax) {
                val rLoc = dragon.location.clone().add(0.0, 1.5, 0.0)
                world.spawnParticle(Particle.DRAGON_BREATH, rLoc, 100, 0.0, 0.0, 0.0, 0.2, 1.0f, true)
                world.spawnParticle(Particle.DRAGON_BREATH, rLoc, 100, 0.0, 0.0, 0.0, 0.4, 1.0f, true)
                world.playSound(rLoc, Sound.ENTITY_ENDER_DRAGON_GROWL, SoundCategory.HOSTILE, 7f, 0.8f)
            }
        }

        for (i in 0 until shotCount) {
            val delay = 24L + (i * 10L)
            val isSpreadShot = (i % 2 == 1)
            runLater(delay) {
                if (gen == attackGeneration && ensureLiveDragon() && !hasDied && !inTotemClimax) {
                    launchUltraFireball(isSpreadShot)
                }
            }
        }

        runLater(32L + shotCount * 10L) {
            if (gen == attackGeneration) {
                inAttackSequence = false
                lastCycleStepMillis = System.currentTimeMillis()
            }
        }
    }

    private fun launchUltraFireball(applySpreadOffset: Boolean) {
        val target = resolveTargetPlayer() ?: return
        val origin = dragon.location.clone().add(0.0, 1.8, 0.0)
        val dir = target.location.clone().add(0.0, 0.8, 0.0).toVector().subtract(origin.toVector())
        if (dir.lengthSquared() < 1e-4) return
        dir.normalize()

        // True Ending offset shots rotate +-3..+-5 degrees in yaw/pitch
        if (applySpreadOffset) {
            val yawOffsetRad = Math.toRadians((if (Random.nextBoolean()) 1 else -1) * Random.nextDouble(3.0, 5.0))
            val pitchOffsetRad = Math.toRadians((if (Random.nextBoolean()) 1 else -1) * Random.nextDouble(3.0, 5.0))
            dir.rotateAroundY(yawOffsetRad)
            val right = Vector(-dir.z, 0.0, dir.x)
            if (right.lengthSquared() > 1e-4) {
                dir.rotateAroundAxis(right.normalize(), pitchOffsetRad)
            }
            dir.normalize()
        }

        world.playSound(origin, Sound.ENTITY_ENDER_DRAGON_SHOOT, SoundCategory.HOSTILE, 8f, 1.0f)
        world.spawnParticle(Particle.FLASH, origin, 1, 0.0, 0.0, 0.0, 0.0, Color.WHITE)

        val fireballPhase = currentPhase
        var step = 0
        val currentLoc = origin.clone()
        var speed = 0.25

        var task: BukkitTask? = null
        task = runTimer(1L, 1L) {
            step++
            if (hasDied) {
                cancelTask(task)
                return@runTimer
            }
            // Match True Ending acceleration: 0.25 -> 0.5 -> 0.9 -> 1.3
            speed = when {
                step <= 10 -> 0.25
                step <= 20 -> 0.50
                step <= 30 -> 0.90
                else -> 1.25
            }
            val stepX = dir.x * speed
            val stepY = dir.y * speed
            val stepZ = dir.z * speed

            val dust = dynamicDustTransition(2.0f)
            scratchLoc.world = world
            val subSteps = 3
            for (s in 1..subSteps) {
                val frac = s.toDouble() / subSteps
                scratchLoc.set(currentLoc.x + stepX * frac, currentLoc.y + stepY * frac, currentLoc.z + stepZ * frac)
                world.spawnParticle(Particle.DUST_COLOR_TRANSITION, scratchLoc, 2, 0.12, 0.12, 0.12, 0.0, dust)
                world.spawnParticle(Particle.DRAGON_BREATH, scratchLoc, 2, 0.08, 0.08, 0.08, 0.02, 1.0f)
                world.spawnParticle(Particle.ELECTRIC_SPARK, scratchLoc, 2, 0.2, 0.2, 0.2, 0.0)
                if (s == 2) {
                    world.spawnParticle(Particle.LARGE_SMOKE, scratchLoc, 1, 0.05, 0.05, 0.05, 0.02)
                }
            }

            currentLoc.add(stepX, stepY, stepZ)
            instaKillEndermenAt(currentLoc, 2.5)

            val hitBlock = world.isChunkLoaded(currentLoc.blockX shr 4, currentLoc.blockZ shr 4) &&
                    currentLoc.block.let { !it.isPassable && it.type != Material.IRON_BARS }
            val hitPlayer = step >= 10 && world.players.any {
                if (!isValidPlayer(it)) return@any false
                it.getLocation(scratchPlayerLoc)
                scratchPlayerLoc.distanceSquared(currentLoc) <= 3.24
            }

            if (hitBlock || hitPlayer || step > 200) {
                cancelTask(task)
                detonateUltraFireball(currentLoc, fireballPhase)
            }
        }
    }

    private fun detonateUltraFireball(impactLoc: Location, phase: DragonPhaseType) {
        val groundLoc = snapToSolidGroundBelow(impactLoc)
        val dust = dynamicDustTransition(2.0f)

        world.playSound(impactLoc, Sound.ENTITY_DRAGON_FIREBALL_EXPLODE, SoundCategory.HOSTILE, 4f, 1.0f)
        world.playSound(impactLoc, Sound.ENTITY_GENERIC_EXPLODE, SoundCategory.HOSTILE, 2.5f, 1.2f)

        world.spawnParticle(Particle.FLASH, impactLoc.clone().add(0.0, 0.5, 0.0), 2, 0.2, 0.2, 0.2, 0.0, currentDynamicPrimaryColor())
        world.spawnParticle(Particle.DUST_COLOR_TRANSITION, impactLoc, 70, 1.2, 0.6, 1.2, 0.2, dust)
        world.spawnParticle(Particle.LARGE_SMOKE, impactLoc, 10, 0.4, 0.3, 0.4, 0.15)
        world.spawnParticle(phase.accentParticle, impactLoc, 35, 1.0, 0.5, 1.0, 0.1)

        if (impactLoc.y > groundLoc.y + 1.2) {
            var y = impactLoc.y
            scratchLoc.world = world
            while (y >= groundLoc.y) {
                scratchLoc.set(groundLoc.x, y, groundLoc.z)
                world.spawnParticle(Particle.DRAGON_BREATH, scratchLoc, 4, 0.5, 0.2, 0.5, 0.02, 1.0f)
                y -= 1.0
            }
        }

        world.spawnParticle(Particle.DRAGON_BREATH, groundLoc, 60, 1.5, 0.3, 1.5, 0.25, 1.0f)
        instaKillEndermenAt(impactLoc, 4.5)
        instaKillEndermenAt(groundLoc, 4.5)

        world.spawn(groundLoc, AreaEffectCloud::class.java, CreatureSpawnEvent.SpawnReason.CUSTOM) { cloud ->
            cloud.ownerUniqueId = dragonId
            cloud.setParticle(Particle.DRAGON_BREATH, 1.0f)
            cloud.duration = 400
            cloud.radius = 4.0f
            cloud.radiusPerTick = -0.004f
            cloud.reapplicationDelay = 20
            cloud.addCustomEffect(PotionEffect(PotionEffectType.INSTANT_DAMAGE, 1, 0), true)
        }

        // Split damage (True Ending style): 8 blockable + 8 shield-piercing
        val blockableSource = DamageSource.builder(DamageType.DRAGON_BREATH)
            .withCausingEntity(dragon)
            .withDirectEntity(dragon)
            .build()
        val pierceSource = DamageSource.builder(DamageType.SONIC_BOOM)
            .withCausingEntity(dragon)
            .withDirectEntity(dragon)
            .build()

        for (p in world.players) {
            if (!isValidPlayer(p)) continue
            p.getLocation(scratchPlayerLoc)
            if (scratchPlayerLoc.distanceSquared(impactLoc) <= 12.25) { // 3.5^2
                p.damage(8.0, blockableSource)
                if (p.isValid && !p.isDead) {
                    p.noDamageTicks = 0
                    p.damage(8.0, pierceSource)
                }
                onDragonAttackHit(p, 12.0)
            }
        }

        shatterEnderPearls(impactLoc, 3.5)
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
            val bx = floor(rawX).toInt()
            val bz = floor(rawZ).toInt()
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
            val bx = floor(x).toInt()
            val bz = floor(z).toInt()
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
        scratchLoc.world = world
        val gx = groundTarget.x
        val gy = groundTarget.y + 0.2
        val gz = groundTarget.z
        for (i in 0 until 18) {
            val angle = 2.0 * PI * i / 18.0
            val cosA = cos(angle)
            val sinA = sin(angle)
            scratchLoc.set(gx + cosA * 5.0, gy, gz + sinA * 5.0)
            // Outward-drifting warning wave matching true_ending:boss/dive/circle_ring_warn
            world.spawnParticle(Particle.DRAGON_BREATH, scratchLoc, 0, cosA, 0.0, sinA, 0.08, 1.0f)
            if (i % 3 == 0) {
                world.spawnParticle(Particle.DUST, scratchLoc, 1, 0.02, 0.02, 0.02, 0.0, dust)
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
                val bx = floor(x).toInt()
                val bz = floor(z).toInt()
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
            val bx = floor(ix).toInt()
            val bz = floor(iz).toInt()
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
                scratchLoc.world = world
                scratchLoc.set(spawnLoc.x, spawnLoc.y + 2.5, spawnLoc.z)
                world.spawnParticle(Particle.DRAGON_BREATH, scratchLoc, 5, 1.2, 1.2, 1.2, 0.02, 1.0f)
                world.spawnParticle(Particle.DUST_COLOR_TRANSITION, scratchLoc, 3, 1.0, 1.0, 1.0, 0.0, dynamicDustTransition())
                return@runTimer
            }

            val diveTick = tick - windupTicks
            if (diveTick >= diveSteps) {
                impactDiveGround(impactSpot, isDecoy = true)
                decoy.remove()
                cancelTask(decoyTask)
                return@runTimer
            }

            val progress = diveTick.toDouble() / diveSteps
            val curX = startVec.x * (1.0 - progress) + endVec.x * progress
            val curY = startVec.y * (1.0 - progress) + endVec.y * progress
            val curZ = startVec.z * (1.0 - progress) + endVec.z * progress
            scratchLoc.world = world
            scratchLoc.set(curX, curY, curZ)
            scratchLoc.yaw = spawnLoc.yaw
            scratchLoc.pitch = spawnLoc.pitch
            decoy.teleport(scratchLoc)
            decoy.phase = EnderDragon.Phase.HOVER
            scratchLoc.y += 2.0
            world.spawnParticle(Particle.DRAGON_BREATH, scratchLoc, 4, 1.0, 1.0, 1.0, 0.01, 1.0f)
        }
    }

    private fun impactDiveGround(loc: Location, isDecoy: Boolean = false) {
        world.playSound(loc, Sound.ENTITY_GENERIC_EXPLODE, SoundCategory.HOSTILE, 6f, 0.8f)
        world.playSound(loc, Sound.ENTITY_WARDEN_SONIC_BOOM, SoundCategory.HOSTILE, 5f, 1.3f)
        world.spawnParticle(Particle.EXPLOSION_EMITTER, loc, if (isDecoy) 1 else 2)
        world.spawnParticle(Particle.EXPLOSION, loc, 15, 6.0, 3.0, 6.0, 0.0)
        world.spawnParticle(Particle.GUST_EMITTER_LARGE, loc.clone().add(0.0, 0.6, 0.0), 3, 1.5, 0.3, 1.5, 0.0)
        world.spawnParticle(Particle.FIREWORK, loc.clone().add(0.0, 0.8, 0.0), 30, 1.8, 0.6, 1.8, 0.2)
        world.spawnParticle(Particle.FLASH, loc.clone().add(0.0, 1.0, 0.0), 2, 0.2, 0.2, 0.2, 0.0, currentDynamicPrimaryColor())
        world.spawnParticle(Particle.DRAGON_BREATH, loc.clone().add(0.0, 0.5, 0.0), 120, 6.0, 0.2, 6.0, 0.2, 1.0f)

        instaKillEndermenAt(loc, 9.0)

        val slamSource = DamageSource.builder(DamageType.SONIC_BOOM)
            .withCausingEntity(dragon)
            .withDirectEntity(dragon)
            .build()

        val outerRadiusSq = if (isDecoy) 64.0 else 144.0 // 8b decoy / 12b main
        val innerRadiusSq = if (isDecoy) 20.25 else 36.0 // 4.5b decoy / 6b main
        for (p in world.players) {
            if (!isValidPlayer(p)) continue
            p.getLocation(scratchPlayerLoc)
            val distSq = scratchPlayerLoc.distanceSquared(loc)
            if (distSq <= outerRadiusSq) {
                val dmg = when {
                    isDecoy -> if (distSq <= innerRadiusSq) 14.0 else 10.0
                    distSq <= innerRadiusSq -> 20.0
                    else -> 16.0
                }
                p.setCooldown(Material.SHIELD, 100)
                p.clearActiveItem()
                p.noDamageTicks = 0
                p.damage(dmg, slamSource)
                onDragonAttackHit(p, dmg)

                val kb = scratchPlayerLoc.toVector().subtract(loc.toVector()).setY(0.0)
                if (kb.lengthSquared() > 1e-4) kb.normalize() else kb.setX(1.0)
                p.velocity = kb.multiply(1.25).setY(0.55)
            }
        }

        shatterEnderPearls(loc, 7.0)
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
            dragon.getLocation(scratchDragonLoc)
            var currentYaw = scratchDragonLoc.yaw

            var nearestPlayer: Player? = null
            var bestDistSq = 784.0
            for (p in world.players) {
                if (!isValidPlayer(p)) continue
                p.getLocation(scratchPlayerLoc)
                val dSq = scratchPlayerLoc.distanceSquared(perchLoc)
                if (dSq <= bestDistSq) {
                    bestDistSq = dSq
                    nearestPlayer = p
                }
            }

            val trackingActive = if (nearestPlayer != null) {
                nearestPlayer.getLocation(scratchPlayerLoc)
                val dx = scratchPlayerLoc.x - perchLoc.x
                val dz = scratchPlayerLoc.z - perchLoc.z
                (dx * dx + dz * dz) > 9.0
            } else {
                false
            }

            if (trackingActive && nearestPlayer != null) {
                val toPlayer = scratchPlayerLoc.toVector().subtract(perchLoc.toVector()).setY(0.0)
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

            scratchDragonLoc.world = world
            scratchDragonLoc.set(perchLoc.x, perchLoc.y, perchLoc.z)
            scratchDragonLoc.yaw = currentYaw
            scratchDragonLoc.pitch = 0f
            dragon.teleport(scratchDragonLoc)
        }
    }

    private fun emitPerchedDragonBreathStream(
        perchLoc: Location,
        dragonYaw: Float,
        targetPlayer: Player,
        spawnCloud: Boolean
    ) {
        val yawRad = Math.toRadians(dragonYaw.toDouble())
        val forwardX = sin(yawRad)
        val forwardZ = -cos(yawRad)
        val ax = perchLoc.x + forwardX * 4.2
        val ay = perchLoc.y + 2.0
        val az = perchLoc.z + forwardZ * 4.2

        targetPlayer.getLocation(scratchPlayerLoc)
        val sx = scratchPlayerLoc.x - ax
        val sy = (scratchPlayerLoc.y + 0.8) - ay
        val sz = scratchPlayerLoc.z - az
        val lenSq = sx * sx + sy * sy + sz * sz
        if (lenSq < 1e-4) return

        val rawLen = sqrt(lenSq)
        val invLen = 1.0 / rawLen
        val dirX = sx * invLen
        val dirY = sy * invLen
        val dirZ = sz * invLen
        val streamDist = rawLen.coerceIn(4.0, 14.0)
        val bx = ax + dirX * streamDist
        val by = ay + dirY * streamDist
        val bz = az + dirZ * streamDist

        scratchLoc.world = world
        scratchLoc.set(ax, ay, az)
        world.playSound(scratchLoc, Sound.ENTITY_ENDER_DRAGON_GROWL, SoundCategory.HOSTILE, 1.4f, 1.15f)
        val dust = dynamicDustTransition(1.5f)
        val isCrimson = currentPhase == DragonPhaseType.CRIMSON

        var d = 0.8
        while (d <= streamDist) {
            scratchLoc.set(ax + dirX * d, ay + dirY * d, az + dirZ * d)
            world.spawnParticle(Particle.DRAGON_BREATH, scratchLoc, 2, 0.25, 0.25, 0.25, 0.02, 1.0f)
            world.spawnParticle(Particle.DUST_COLOR_TRANSITION, scratchLoc, 1, 0.2, 0.2, 0.2, 0.0, dust)
            if (isCrimson) {
                world.spawnParticle(Particle.FLAME, scratchLoc, 1, 0.15, 0.15, 0.15, 0.01)
            }
            d += 1.2
        }

        val breathSource = DamageSource.builder(DamageType.DRAGON_BREATH)
            .withCausingEntity(dragon)
            .withDirectEntity(dragon)
            .build()
        for (p in world.players) {
            if (!isValidPlayer(p)) continue
            p.getLocation(scratchPlayerLoc)
            val dx = scratchPlayerLoc.x - perchLoc.x
            val dz = scratchPlayerLoc.z - perchLoc.z
            if ((dx * dx + dz * dz) <= 9.0) continue

            if (pointToSegmentDistanceSquared(scratchPlayerLoc.x, scratchPlayerLoc.y + 0.9, scratchPlayerLoc.z, ax, ay, az, bx, by, bz) <= 4.0) {
                p.damage(2.0, breathSource)
                onDragonAttackHit(p, 2.0)
            }
        }

        if (spawnCloud) {
            val cloudDist = streamDist.coerceAtMost(10.0)
            scratchLoc.set(ax + dirX * cloudDist, ay + dirY * cloudDist, az + dirZ * cloudDist)
            val groundSpot = snapToSolidGroundBelow(scratchLoc)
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

        val apexY = perchLoc.y + 18.0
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
                apexY - (18.0 * (t * t))
            }

            dragon.getLocation(scratchDragonLoc)
            scratchDragonLoc.set(perchLoc.x, curY, perchLoc.z)
            scratchDragonLoc.pitch = 0f
            dragon.teleport(scratchDragonLoc)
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
    // SKILL 4: TRUE-ENDING LASER BEAM (WINDUP SOUNDS, 24 PIERCE DMG, BURST FIREWORK + 10% CLOUD)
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
            Location(world, 0.5, 85.0, 0.5)
        }

        var prevLoc = startLoc.clone()
        val flyToCenterTicks = if (fromTotemHover) 0 else 30
        val sonicChargeTicks = 40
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
                    world.playSound(fixedHoverLoc, Sound.ENTITY_WARDEN_SONIC_CHARGE, SoundCategory.HOSTILE, 8f, 0.9f)
                }
                if (chargeStep == 2) {
                    world.playSound(fixedHoverLoc, Sound.BLOCK_BELL_RESONATE, SoundCategory.HOSTILE, 8f, 1.2f)
                }
                if (chargeStep % 10 == 1) {
                    world.playSound(fixedHoverLoc, Sound.ENTITY_ILLUSIONER_PREPARE_BLINDNESS, SoundCategory.HOSTILE, 8f, 1.6f)
                    world.playSound(fixedHoverLoc, Sound.ENTITY_ILLUSIONER_PREPARE_BLINDNESS, SoundCategory.HOSTILE, 8f, 1.1f)
                }

                fixedHoverLoc.yaw = (fixedHoverLoc.yaw + 5f) % 360f
                fixedHoverLoc.pitch = 0f
                dragon.teleport(fixedHoverLoc)
                dragon.phase = EnderDragon.Phase.HOVER

                scratchLoc.world = world
                scratchLoc.set(fixedHoverLoc.x, fixedHoverLoc.y + 2.0, fixedHoverLoc.z)
                world.spawnParticle(Particle.END_ROD, scratchLoc, 10, 2.0, 2.0, 2.0, 0.05)
                world.spawnParticle(Particle.FIREWORK, scratchLoc, 6, 1.5, 1.5, 1.5, 0.06)
                world.spawnParticle(Particle.DUST_COLOR_TRANSITION, scratchLoc, 12, 1.5, 1.5, 1.5, 0.0, dynamicDustTransition())
                if (chargeStep % 8 == 0) {
                    world.spawnParticle(Particle.FLASH, scratchLoc, 1, 0.2, 0.2, 0.2, 0.0, currentDynamicPrimaryColor())
                }
                return@runTimer
            }

            val laserStep = tick - (flyToCenterTicks + sonicChargeTicks)
            if (laserStep == 1) {
                world.playSound(fixedHoverLoc, Sound.ENTITY_EVOKER_PREPARE_SUMMON, SoundCategory.HOSTILE, 8f, 0.5f)
                world.playSound(fixedHoverLoc, Sound.ENTITY_ENDERMAN_STARE, SoundCategory.HOSTILE, 8f, 1.5f)
                world.playSound(fixedHoverLoc, Sound.ENTITY_ENDERMAN_STARE, SoundCategory.HOSTILE, 8f, 1.2f)
                world.playSound(fixedHoverLoc, Sound.AMBIENT_BASALT_DELTAS_MOOD, SoundCategory.HOSTILE, 8f, 0.8f)
                world.playSound(fixedHoverLoc, Sound.ENTITY_ENDER_DRAGON_GROWL, SoundCategory.HOSTILE, 8f, 0.5f)
                world.playSound(fixedHoverLoc, Sound.ENTITY_ENDER_DRAGON_GROWL, SoundCategory.HOSTILE, 8f, 1.0f)
                world.playSound(fixedHoverLoc, Sound.ENTITY_WARDEN_SONIC_BOOM, SoundCategory.HOSTILE, 10f, 0.85f)
                scratchLoc.world = world
                scratchLoc.set(fixedHoverLoc.x, fixedHoverLoc.y + 2.0, fixedHoverLoc.z)
                world.spawnParticle(Particle.FLASH, scratchLoc, 3, 0.3, 0.3, 0.3, 0.0, Color.WHITE)
            } else if (laserStep == 21) {
                world.playSound(fixedHoverLoc, Sound.ENTITY_ENDERMAN_STARE, SoundCategory.HOSTILE, 8f, 1.0f)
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
            val bx = floor(targetX).toInt()
            val bz = floor(targetZ).toInt()
            val targetY = if (world.isChunkLoaded(bx shr 4, bz shr 4)) {
                (world.getHighestBlockYAt(bx, bz) + 1).toDouble().coerceAtLeast(57.0)
            } else {
                64.0
            }

            val beamAx = fixedHoverLoc.x
            val beamAy = fixedHoverLoc.y + 1.5
            val beamAz = fixedHoverLoc.z
            val beamVec = Vector(targetX - beamAx, targetY - beamAy, targetZ - beamAz)

            val dragonLook = fixedHoverLoc.clone().setDirection(beamVec.clone().multiply(-1.0))
            fixedHoverLoc.yaw = dragonLook.yaw
            fixedHoverLoc.pitch = dragonLook.pitch
            dragon.teleport(fixedHoverLoc)
            dragon.phase = EnderDragon.Phase.HOVER
            if (fromTotemHover) {
                totemHoverLocation = fixedHoverLoc.clone()
            }

            fireSpiralingLaserBeam(beamAx, beamAy, beamAz, targetX, targetY, targetZ, laserStep)
        }
    }

    private fun fireSpiralingLaserBeam(
        ax: Double, ay: Double, az: Double,
        bx: Double, by: Double, bz: Double,
        stepTick: Int
    ) {
        val diffX = bx - ax
        val diffY = by - ay
        val diffZ = bz - az
        val totalDistSq = diffX * diffX + diffY * diffY + diffZ * diffZ
        if (totalDistSq < 1e-8) return
        val totalDist = sqrt(totalDistSq)
        val invDist = 1.0 / totalDist
        val dirX = diffX * invDist
        val dirY = diffY * invDist
        val dirZ = diffZ * invDist

        val dust = dynamicDustTransition(1.9f)
        val primaryColor = currentDynamicPrimaryColor()
        scratchLoc.world = world

        var d = 0.0
        var stepIdx = 0
        while (d <= totalDist) {
            scratchLoc.set(ax + dirX * d, ay + dirY * d, az + dirZ * d)
            world.spawnParticle(Particle.END_ROD, scratchLoc, 2, 0.04, 0.04, 0.04, 0.0)
            world.spawnParticle(Particle.ELECTRIC_SPARK, scratchLoc, 1, 0.25, 0.25, 0.25, 0.0)
            world.spawnParticle(Particle.DUST_COLOR_TRANSITION, scratchLoc, 2, 0.05, 0.05, 0.05, 0.0, dust)
            if (stepIdx % 4 == 0) {
                world.spawnParticle(Particle.DRAGON_BREATH, scratchLoc, 1, 0.12, 0.12, 0.12, 0.02, 1.0f)
            }
            d += 0.5
            stepIdx++
        }

        // True Ending damage model: 24 shield-piercing damage respecting vanilla invulnerability frames
        for (p in world.players) {
            if (!isValidPlayer(p)) continue
            p.getLocation(scratchPlayerLoc)
            val px = scratchPlayerLoc.x
            val py = scratchPlayerLoc.y
            val pz = scratchPlayerLoc.z
            val minSegDistSq = min(
                pointToSegmentDistanceSquared(px, py, pz, ax, ay, az, bx, by, bz),
                pointToSegmentDistanceSquared(px, py + p.eyeHeight, pz, ax, ay, az, bx, by, bz)
            )
            val hitImpactSq = (px - bx) * (px - bx) + (py - by) * (py - by) + (pz - bz) * (pz - bz)
            if (minSegDistSq <= 2.25 || hitImpactSq <= 20.25) { // 1.5b ray / 4.5b ground hit
                inflictTrueEndingLaserHit(p)
            }
        }

        dragon.getLocation(scratchDragonLoc)
        for (enderman in scratchDragonLoc.getNearbyEntitiesByType(Enderman::class.java, 64.0)) {
            if (!enderman.isValid || enderman.isDead) continue
            enderman.getLocation(scratchLoc)
            val ex = scratchLoc.x
            val ey = scratchLoc.y + 1.4
            val ez = scratchLoc.z
            val impactSq = (ex - bx) * (ex - bx) + (ey - by) * (ey - by) + (ez - bz) * (ez - bz)
            if (pointToSegmentDistanceSquared(ex, ey, ez, ax, ay, az, bx, by, bz) <= 6.25 || impactSq <= 20.25) {
                scratchLoc.y = ey + 0.1
                world.spawnParticle(Particle.PORTAL, scratchLoc, 25, 0.4, 0.8, 0.4, 0.2)
                world.playSound(scratchLoc, Sound.ENTITY_ENDERMAN_DEATH, SoundCategory.HOSTILE, 1.2f, 0.8f)
                enderman.health = 0.0
            }
        }

        // Ground impact FX, pearl shatter, 10% lingering breath cloud & silent burst firework pop
        scratchLoc.set(bx, by + 0.4, bz)
        world.spawnParticle(Particle.FLASH, scratchLoc, 1, 0.2, 0.2, 0.2, 0.0, primaryColor)
        world.spawnParticle(Particle.EXPLOSION, scratchLoc, 2, 0.5, 0.2, 0.5, 0.0)
        world.spawnParticle(Particle.BLOCK, scratchLoc, 20, 0.8, 0.3, 0.8, 0.15, endStoneData)
        world.spawnParticle(Particle.END_ROD, scratchLoc, 2, 0.0, 0.0, 0.0, 0.2)
        world.spawnParticle(Particle.END_ROD, scratchLoc, 2, 0.0, 0.0, 0.0, 0.4)

        scratchLoc.set(bx, by, bz)
        world.spawnParticle(Particle.DRAGON_BREATH, scratchLoc, 14, 0.8, 0.25, 0.8, 0.15, 1.0f)
        shatterEnderPearls(scratchLoc, 5.0)

        if (Random.nextDouble() < 0.10) {
            val cloudLoc = scratchLoc.clone().add(0.0, 0.2, 0.0)
            world.spawn(cloudLoc, AreaEffectCloud::class.java, CreatureSpawnEvent.SpawnReason.CUSTOM) { cloud ->
                cloud.ownerUniqueId = dragonId
                cloud.setParticle(Particle.DRAGON_BREATH, 1.0f)
                cloud.duration = 400
                cloud.radius = 4.0f
                cloud.radiusPerTick = -0.004f
                cloud.reapplicationDelay = 20
                cloud.addCustomEffect(PotionEffect(PotionEffectType.INSTANT_DAMAGE, 1, 0), true)
            }
        }

        if (stepTick % 3 == 0) {
            spawnSilentVisualFirework(scratchLoc.clone().add(0.0, 0.5, 0.0), laserBurstFireworkEffect)
            world.playSound(scratchLoc, Sound.ENTITY_DRAGON_FIREBALL_EXPLODE, SoundCategory.HOSTILE, 2.5f, 1.2f)
            world.playSound(scratchLoc, Sound.ENTITY_GENERIC_EXPLODE, SoundCategory.HOSTILE, 2.0f, 0.9f)
        }
    }

    private fun inflictTrueEndingLaserHit(player: Player) {
        if (player.noDamageTicks > 0) return

        val pierceSource = DamageSource.builder(DamageType.SONIC_BOOM)
            .withCausingEntity(dragon)
            .withDirectEntity(dragon)
            .build()

        player.getLocation(scratchPlayerLoc)
        world.playSound(scratchPlayerLoc, Sound.ENTITY_BLAZE_DEATH, SoundCategory.HOSTILE, 2.0f, 0.6f)
        world.playSound(scratchPlayerLoc, Sound.ITEM_TRIDENT_THUNDER, SoundCategory.HOSTILE, 2.0f, 2.0f)

        scratchPlayerLoc.y += 1.0
        world.spawnParticle(Particle.EXPLOSION, scratchPlayerLoc, 1, 0.0, 0.0, 0.0, 0.0)
        world.spawnParticle(Particle.END_ROD, scratchPlayerLoc, 25, 0.0, 0.0, 0.0, 1.0)
        world.spawnParticle(Particle.END_ROD, scratchPlayerLoc, 25, 0.0, 0.0, 0.0, 0.5)
        world.spawnParticle(Particle.END_ROD, scratchPlayerLoc, 25, 0.0, 0.0, 0.0, 0.25)
        world.spawnParticle(Particle.FLASH, scratchPlayerLoc, 4, 0.25, 0.25, 0.25, 0.0, currentDynamicPrimaryColor())
        world.spawnParticle(Particle.DRAGON_BREATH, scratchPlayerLoc, 10, 0.0, 0.0, 0.0, 0.3, 1.0f)

        player.damage(24.0, pierceSource)
        onDragonAttackHit(player, 24.0)
    }

    private fun spawnSilentVisualFirework(loc: Location, vararg effects: FireworkEffect) {
        val fw = world.spawn(loc, Firework::class.java, CreatureSpawnEvent.SpawnReason.CUSTOM) { rocket ->
            rocket.persistentDataContainer.set(MobKeys.WITHER_TEMP_ENTITY, PersistentDataType.BYTE, 1)
            rocket.isSilent = true
            rocket.shooter = dragon
            rocket.fireworkMeta = (rocket.fireworkMeta).apply {
                power = 0
                addEffects(*effects)
            }
        }
        fw.detonate()
    }

    // ========================================================================
    // PHASE 6 (TOTEM CLIMAX): PERIMETER RING, LEVITATION PAD, HEARTBEAT & CYCLE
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
        world.spawnParticle(Particle.FLASH, popLoc.clone().add(0.0, 2.5, 0.0), 5, 0.5, 0.5, 0.5, 0.0, Color.WHITE)
        spawnSilentVisualFirework(popLoc.clone().add(0.0, 1.0, 0.0), totemPopFireworkEffect1, totemPopFireworkEffect2)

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

            scratchLoc.world = world
            scratchLoc.set(curLoc.x, curLoc.y + 2.0, curLoc.z)
            world.spawnParticle(Particle.DRAGON_BREATH, scratchLoc, 10, 1.8, 1.8, 1.8, 0.05, 1.0f)
            world.spawnParticle(Particle.TOTEM_OF_UNDYING, scratchLoc, 16, 2.0, 1.8, 2.0, 0.12)
            if (step % 18 == 0) {
                world.spawnParticle(Particle.EXPLOSION_EMITTER, scratchLoc, 1)
                world.spawnParticle(Particle.FLASH, scratchLoc, 2, 0.3, 0.3, 0.3, 0.0, currentDynamicPrimaryColor())
                world.spawnParticle(Particle.FLASH, scratchLoc, 2, 0.4, 0.4, 0.4, 0.0, Color.WHITE)
                world.spawnParticle(Particle.FIREWORK, scratchLoc, 45, 2.0, 2.0, 2.0, 0.3)
                world.spawnParticle(Particle.TOTEM_OF_UNDYING, scratchLoc, 40, 2.2, 2.0, 2.2, 0.25)
                world.playSound(curLoc, Sound.ENTITY_WARDEN_HEARTBEAT, SoundCategory.HOSTILE, 8f, 1.0f)
            }

            if (step >= ascendTicks) {
                cancelTask(ascendTask)
                isTotemAscending = false
                inAttackSequence = false
                lastCycleStepMillis = System.currentTimeMillis()
                totemHoverLocation = curLoc.clone()

                // True Ending phase_totem_growl + 36-point swirling perimeter ring
                world.playSound(curLoc, Sound.ENTITY_ENDER_DRAGON_GROWL, SoundCategory.HOSTILE, 7f, 0.6f)
                world.playSound(curLoc, Sound.ENTITY_ENDER_DRAGON_GROWL, SoundCategory.HOSTILE, 7f, 0.5f)
                world.playSound(curLoc, Sound.ENTITY_ENDER_DRAGON_GROWL, SoundCategory.HOSTILE, 7f, 1.0f)
                for (pitch in floatArrayOf(0.6f, 0.8f, 1.0f, 1.1f, 1.2f, 1.3f)) {
                    world.playSound(curLoc, Sound.AMBIENT_BASALT_DELTAS_MOOD, SoundCategory.HOSTILE, 6f, pitch)
                }
                spawnTotemPerimeterRing(curLoc)
            }
        }

        // Portal Levitation Pad (True Ending EFFECT aura + smoother Levitation II-III) + 4-pitch Heartbeat
        var portalLoopTask: BukkitTask? = null
        portalLoopTask = runTimer(1L, 5L) {
            if (!ensureLiveDragon() || hasDied) {
                cancelTask(portalLoopTask)
                return@runTimer
            }
            val pCenter = getPortalPerchLocation()
            scratchLoc.world = world
            scratchLoc.set(pCenter.x, pCenter.y + 0.5, pCenter.z)
            world.spawnParticle(Particle.EFFECT, scratchLoc, 12, 2.0, 2.0, 2.0, 1.0)

            for (h in 1..30 step 3) {
                scratchLoc.set(pCenter.x, pCenter.y + h, pCenter.z)
                world.spawnParticle(Particle.BUBBLE_POP, scratchLoc, 6, 1.8, 1.2, 1.8, 0.05)
                world.spawnParticle(Particle.END_ROD, scratchLoc, 2, 1.4, 1.0, 1.4, 0.02)
            }

            for (p in world.players) {
                if (!isValidPlayer(p)) continue
                p.getLocation(scratchPlayerLoc)
                val dx = scratchPlayerLoc.x - pCenter.x
                val dz = scratchPlayerLoc.z - pCenter.z
                if ((dx * dx + dz * dz) <= 25.0 && scratchPlayerLoc.y in (pCenter.y - 2.0)..(pCenter.y + 36.0)) {
                    p.addPotionEffect(PotionEffect(PotionEffectType.LEVITATION, 45, 2, false, false, true))
                    p.addPotionEffect(PotionEffect(PotionEffectType.SLOW_FALLING, 160, 0, false, false, true))
                }
            }

            if (!isTotemAscending) {
                totemRepulseTimerTicks += 5
                dragon.getLocation(scratchDragonLoc)
                scratchDragonLoc.y += 2.0

                world.spawnParticle(Particle.TOTEM_OF_UNDYING, scratchDragonLoc, 10, 2.2, 1.8, 2.2, 0.14)

                if (totemRepulseTimerTicks % 20 == 0) {
                    // 4 layered heartbeat pitches from true_ending:boss/phase_totem
                    world.playSound(scratchDragonLoc, Sound.ENTITY_WARDEN_HEARTBEAT, SoundCategory.HOSTILE, 6f, 2.0f)
                    world.playSound(scratchDragonLoc, Sound.ENTITY_WARDEN_HEARTBEAT, SoundCategory.HOSTILE, 6f, 1.2f)
                    world.playSound(scratchDragonLoc, Sound.ENTITY_WARDEN_HEARTBEAT, SoundCategory.HOSTILE, 6f, 0.8f)
                    world.spawnParticle(Particle.EXPLOSION_EMITTER, scratchDragonLoc, 1)
                    world.spawnParticle(Particle.FLASH, scratchDragonLoc, 3, 0.3, 0.3, 0.3, 0.0, currentDynamicPrimaryColor())
                    world.spawnParticle(Particle.FLASH, scratchDragonLoc, 2, 0.4, 0.4, 0.4, 0.0, Color.WHITE)
                    world.spawnParticle(Particle.DRAGON_BREATH, scratchDragonLoc, 40, 2.5, 2.0, 2.5, 0.08, 1.0f)
                    world.spawnParticle(Particle.FIREWORK, scratchDragonLoc, 45, 2.2, 2.2, 2.2, 0.3)
                    world.spawnParticle(Particle.TOTEM_OF_UNDYING, scratchDragonLoc, 30, 2.2, 2.0, 2.2, 0.22)
                }

                if (totemRepulseTimerTicks >= 140) {
                    totemRepulseTimerTicks = 0
                    world.playSound(scratchDragonLoc, Sound.ENTITY_WARDEN_SONIC_BOOM, SoundCategory.HOSTILE, 10f, 0.8f)
                    world.playSound(scratchDragonLoc, Sound.ENTITY_GENERIC_EXPLODE, SoundCategory.HOSTILE, 8f, 0.7f)
                    world.spawnParticle(Particle.EXPLOSION_EMITTER, scratchDragonLoc, 3)
                    world.spawnParticle(Particle.FLASH, scratchDragonLoc, 3, 0.5, 0.5, 0.5, 0.0, Color.WHITE)
                    world.spawnParticle(Particle.FIREWORK, scratchDragonLoc, 65, 2.5, 2.5, 2.5, 0.35)

                    for (p in world.players) {
                        if (!isValidPlayer(p)) continue
                        p.getLocation(scratchPlayerLoc)
                        if (scratchPlayerLoc.distanceSquared(scratchDragonLoc) <= 324.0) {
                            p.removePotionEffect(PotionEffectType.LEVITATION)
                            val push = scratchPlayerLoc.toVector().subtract(scratchDragonLoc.toVector())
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

    /**
     * Zero-entity swirling 36-point DRAGON_BREATH perimeter ring matching true_ending:boss/shockwave/summon+root.
     */
    private fun spawnTotemPerimeterRing(origin: Location) {
        val count = 36
        val px = DoubleArray(count) { origin.x }
        val py = DoubleArray(count) { origin.y + 0.2 }
        val pz = DoubleArray(count) { origin.z }
        val angles = DoubleArray(count) { Math.toRadians(it * 10.0) }

        var tick = 0
        var ringTask: BukkitTask? = null
        ringTask = runTimer(1L, 1L) {
            tick++
            if (hasDied || !inTotemClimax || !ensureLiveDragon()) {
                cancelTask(ringTask)
                return@runTimer
            }

            scratchLoc.world = world
            for (i in 0 until count) {
                if (tick < 40) {
                    if (Random.nextBoolean()) {
                        px[i] += cos(angles[i]) * 0.7
                        pz[i] += sin(angles[i]) * 0.7
                    }
                    angles[i] += Math.toRadians(1.0)
                    if (Random.nextBoolean()) py[i] += 0.2 else py[i] -= 0.2
                } else {
                    val dx = 0.5 - px[i]
                    val dz = 0.5 - pz[i]
                    val dist = sqrt(dx * dx + dz * dz).coerceAtLeast(1.0)
                    // Tangential orbit around (0.5, 80, 0.5)
                    px[i] += (-dz / dist) * 0.6
                    pz[i] += (dx / dist) * 0.6
                }

                if (tick % 2 == 0) {
                    scratchLoc.set(px[i], py[i], pz[i])
                    world.spawnParticle(
                        Particle.DRAGON_BREATH,
                        scratchLoc,
                        0,
                        cos(angles[i]), 0.0, sin(angles[i]),
                        0.05,
                        1.0f
                    )
                }
            }
        }
    }

    // ========================================================================
    // 64-BLOCK CIRCULAR SLAM SHOCKWAVE (CHUNK-SAFE + PEARL SHATTER + ZERO-ALLOC RING)
    // ========================================================================

    private fun spawnConcentricShockwaves(center: Location) {
        val unblockableSource = DamageSource.builder(DamageType.SONIC_BOOM)
            .withCausingEntity(dragon)
            .withDirectEntity(dragon)
            .build()

        val cx = center.x
        val cz = center.z
        var step = 0
        val maxSteps = 80
        val hitPlayers = HashSet<UUID>()
        var cachedEndermen: Collection<Enderman> = emptyList()
        var cachedPearls: Collection<Item> = emptyList()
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
            val accent = currentPhase.accentParticle
            scratchLoc.world = world

            for (i in 0 until pointCount) {
                val angle = 2.0 * PI * i / pointCount
                val x = cx + cos(angle) * radius
                val z = cz + sin(angle) * radius
                val bx = floor(x).toInt()
                val bz = floor(z).toInt()
                if (!world.isChunkLoaded(bx shr 4, bz shr 4)) continue

                val y = (world.getHighestBlockYAt(bx, bz) + 1).toDouble()
                scratchLoc.set(x, y + 0.15, z)

                world.spawnParticle(Particle.DRAGON_BREATH, scratchLoc, 1, 0.15, 0.05, 0.15, 0.0, 1.0f)
                world.spawnParticle(Particle.DUST, scratchLoc, 1, 0.15, 0.05, 0.15, 0.0, dynDust)
                if (i % 2 == 0) {
                    world.spawnParticle(Particle.FIREWORK, scratchLoc, 1, 0.12, 0.08, 0.12, 0.03)
                }
                if (i % 4 == 0) {
                    world.spawnParticle(Particle.END_ROD, scratchLoc, 1, 0.1, 0.05, 0.1, 0.01)
                    world.spawnParticle(accent, scratchLoc, 1, 0.1, 0.05, 0.1, 0.0)
                }
                if (step == maxSteps && i % 4 == 0) {
                    world.spawnParticle(Particle.POOF, scratchLoc, 1, 0.0, 0.0, 0.0, 0.02)
                }
            }

            if (step % 5 == 1) {
                cachedEndermen = center.getNearbyEntitiesByType(Enderman::class.java, 66.0)
                if (config.antiPearlFarming) {
                    cachedPearls = center.getNearbyEntitiesByType(Item::class.java, 66.0)
                }
            }
            for (enderman in cachedEndermen) {
                if (!enderman.isValid || enderman.isDead) continue
                enderman.getLocation(scratchLoc)
                val dx = scratchLoc.x - cx
                val dz = scratchLoc.z - cz
                val dist = sqrt(dx * dx + dz * dz)
                if (abs(dist - radius) <= 1.2) {
                    scratchLoc.y += 1.5
                    world.spawnParticle(Particle.PORTAL, scratchLoc, 20, 0.4, 0.8, 0.4, 0.2)
                    enderman.health = 0.0
                }
            }

            if (config.antiPearlFarming && cachedPearls.isNotEmpty()) {
                for (item in cachedPearls) {
                    if (!item.isValid || item.itemStack.type != Material.ENDER_PEARL) continue
                    item.getLocation(scratchLoc)
                    val dx = scratchLoc.x - cx
                    val dz = scratchLoc.z - cz
                    val dist = sqrt(dx * dx + dz * dz)
                    if (abs(dist - radius) <= 1.4) {
                        world.playSound(scratchLoc, Sound.BLOCK_GLASS_BREAK, SoundCategory.BLOCKS, 0.7f, 1.6f)
                        world.playSound(scratchLoc, Sound.BLOCK_AMETHYST_CLUSTER_BREAK, SoundCategory.BLOCKS, 0.7f, 1.2f)
                        world.spawnParticle(Particle.BLOCK, scratchLoc, 6, 0.1, 0.1, 0.1, enderChestData)
                        item.remove()
                    }
                }
            }

            for (p in world.players) {
                if (!isValidPlayer(p) || p.uniqueId in hitPlayers) continue
                p.getLocation(scratchPlayerLoc)
                val dx = scratchPlayerLoc.x - cx
                val dz = scratchPlayerLoc.z - cz
                val dist = sqrt(dx * dx + dz * dz)
                if (abs(dist - radius) <= 1.1) {
                    val pbx = scratchPlayerLoc.blockX
                    val pbz = scratchPlayerLoc.blockZ
                    if (!world.isChunkLoaded(pbx shr 4, pbz shr 4)) continue
                    val groundY = (world.getHighestBlockYAt(pbx, pbz) + 1).toDouble()
                    if (scratchPlayerLoc.y <= groundY + 0.75) {
                        hitPlayers.add(p.uniqueId)
                        p.damage(14.0, unblockableSource)
                        onDragonAttackHit(p, 14.0)
                        p.velocity = p.velocity.add(Vector(0.0, 0.42, 0.0))
                    }
                }
            }
        }
    }

    // ========================================================================
    // CAGED TOWER GUARD PHANTOMS (BEDROCK-SCAN + RESISTANCE 255 + TANGENTIAL ORBIT)
    // ========================================================================

    private fun setupCagedTowerPhantoms() {
        if (!config.cagedTowerPhantoms) return

        spikePillars.forEach { pillarVec ->
            val bx = floor(pillarVec.x).toInt()
            val bz = floor(pillarVec.z).toInt()
            if (!world.isChunkLoaded(bx shr 4, bz shr 4)) return@forEach

            // Scan downward from Y=110 to Y=55 until hitting BEDROCK cap with IRON_BARS above (mirrors true_ending:boss/phantom/summon)
            var bedrockY = -1
            for (y in 110 downTo 55) {
                if (world.getBlockAt(bx, y, bz).type == Material.BEDROCK) {
                    bedrockY = y
                    break
                }
            }
            if (bedrockY == -1) return@forEach

            val hasBars = (1..3).any { dy -> world.getBlockAt(bx, bedrockY + dy, bz).type == Material.IRON_BARS }
            if (!hasBars) return@forEach

            val crystalBaseLoc = Location(world, bx + 0.5, (bedrockY + 1).toDouble(), bz + 0.5)
            listOf(
                2 to 2,
                -2 to 2,
                -2 to -2,
                2 to -2
            ).forEach { (ox, oz) ->
                world.getBlockAt(bx + ox, bedrockY - 1, bz + oz).type = Material.OBSIDIAN
            }

            spawnOrbitingGuardPhantom(crystalBaseLoc)
        }
    }

    private fun spawnOrbitingGuardPhantom(towerLoc: Location) {
        val phantom = world.spawn(towerLoc.clone().add(0.0, 6.0, 12.0), Phantom::class.java, CreatureSpawnEvent.SpawnReason.CUSTOM) { p ->
            p.persistentDataContainer.set(MobKeys.WITHER_TEMP_ENTITY, PersistentDataType.BYTE, 1)
            p.addScoreboardTag("te_guard_phantom")
            p.setAI(false)
            // Resistance 255 (NOT Invulnerable) so Survival players can shoot/hit it to trigger dive!
            p.setInvulnerable(false)
            p.addPotionEffect(PotionEffect(PotionEffectType.RESISTANCE, PotionEffect.INFINITE_DURATION, 255, false, false, false))
        }

        var orbitAngle = 0.0
        var enrageDive = false
        var diveTick = 0
        var pTask: BukkitTask? = null
        pTask = runTimer(1L, 1L) {
            if (!phantom.isValid || !ensureLiveDragon() || hasDied) {
                if (phantom.isValid) phantom.remove()
                cancelTask(pTask)
                return@runTimer
            }

            if (!enrageDive) {
                orbitAngle = (orbitAngle + 3.0) % 360.0
                val rad = Math.toRadians(orbitAngle)
                val targetLoc = towerLoc.clone().add(cos(rad) * 12.0, 6.0, sin(rad) * 12.0)
                val toCenter = towerLoc.toVector().subtract(targetLoc.toVector())
                targetLoc.setDirection(toCenter)
                targetLoc.yaw -= 90f // Tangential flight orientation
                phantom.teleport(targetLoc)
                world.spawnParticle(Particle.EFFECT, targetLoc, 1, 0.2, 0.2, 0.2, 0.0)

                if (phantom.noDamageTicks > 0 || "te_phantom_hit" in phantom.scoreboardTags) {
                    enrageDive = true
                    diveTick = 0
                    world.spawnParticle(Particle.DRAGON_BREATH, targetLoc, 10, 0.0, 0.0, 0.0, 0.15)
                    world.playSound(targetLoc, Sound.ENTITY_PHANTOM_HURT, SoundCategory.HOSTILE, 4f, 1.5f)
                    world.playSound(targetLoc, Sound.ENTITY_PHANTOM_HURT, SoundCategory.HOSTILE, 4f, 1.0f)
                    world.playSound(targetLoc, Sound.ENTITY_PHANTOM_HURT, SoundCategory.HOSTILE, 4f, 0.9f)
                }
            } else {
                diveTick++
                phantom.getLocation(scratchLoc)
                scratchLoc.yaw += 25f
                if (diveTick in 11..20) {
                    val diveDir = towerLoc.toVector().subtract(scratchLoc.toVector()).normalize().multiply(0.2)
                    scratchLoc.add(diveDir)
                } else if (diveTick >= 21) {
                    val diveDir = towerLoc.toVector().subtract(scratchLoc.toVector()).normalize().multiply(0.6)
                    scratchLoc.add(diveDir)
                }
                phantom.teleport(scratchLoc)
                world.spawnParticle(Particle.EFFECT, scratchLoc, 1, 0.0, 0.0, 0.0, 0.0)
                world.spawnParticle(Particle.LARGE_SMOKE, scratchLoc, 1, 0.0, 0.0, 0.0, 0.05)
                world.spawnParticle(Particle.DRAGON_BREATH, scratchLoc, 1, 0.0, 0.0, 0.0, 0.1)

                val cx = towerLoc.blockX
                val cy = towerLoc.blockY
                val cz = towerLoc.blockZ
                if (scratchLoc.distanceSquared(towerLoc) <= 4.0 || scratchLoc.block.type == Material.IRON_BARS || diveTick > 80) {
                    for (x in -2..2) {
                        for (y in -2..4) {
                            for (z in -2..2) {
                                val b = world.getBlockAt(cx + x, cy + y, cz + z)
                                if (b.type == Material.IRON_BARS) b.type = Material.AIR
                            }
                        }
                    }
                    world.spawnParticle(Particle.BLOCK, towerLoc, 150, 0.5, 1.0, 0.5, 0.0, ironBarsData)
                    world.playSound(towerLoc, Sound.BLOCK_CHAIN_BREAK, SoundCategory.BLOCKS, 4f, 0.6f)
                    world.playSound(towerLoc, Sound.BLOCK_CHAIN_BREAK, SoundCategory.BLOCKS, 4f, 2.0f)
                    world.playSound(towerLoc, Sound.ENTITY_GENERIC_EXPLODE, SoundCategory.BLOCKS, 4f, 1.2f)
                    world.spawnParticle(Particle.EXPLOSION, towerLoc, 5, 1.0, 1.0, 1.0, 0.0)
                    world.spawnParticle(Particle.DRAGON_BREATH, towerLoc, 50, 0.0, 0.0, 0.0, 0.2)
                    world.spawnParticle(Particle.LARGE_SMOKE, towerLoc, 10, 0.0, 0.0, 0.0, 0.2)
                    world.spawnParticle(Particle.FLASH, towerLoc, 5, 0.0, 0.0, 0.0, 0.2, Color.WHITE)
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
                item.getLocation(scratchLoc)
                world.playSound(scratchLoc, Sound.BLOCK_GLASS_BREAK, SoundCategory.BLOCKS, 0.7f, 1.6f)
                world.playSound(scratchLoc, Sound.BLOCK_AMETHYST_CLUSTER_BREAK, SoundCategory.BLOCKS, 0.7f, 1.2f)
                world.spawnParticle(Particle.BLOCK, scratchLoc, 6, 0.1, 0.1, 0.1, enderChestData)
                item.remove()
            }
        }
    }

    // ========================================================================
    // DEATH & CLEANUP (CLOUDS, PHANTOMS, TRUE-ENDING SOUND CHORD & EXIT WAVES)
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
            p.getLocation(scratchPlayerLoc)
            if (scratchPlayerLoc.distanceSquared(dLoc) <= 16384.0) {
                participants.add(p)
            }
        }
        participants.forEach { BossKillTracker.recordBossKill(it, "ender_dragon") }

        // Clear lingering breath clouds owned by this dragon and remaining guard phantoms
        for (ent in world.getEntitiesByClasses(AreaEffectCloud::class.java, Phantom::class.java, EnderDragon::class.java)) {
            if (ent is AreaEffectCloud && ent.ownerUniqueId == dragonId) {
                ent.remove()
            } else if (ent.persistentDataContainer.has(MobKeys.WITHER_TEMP_ENTITY, PersistentDataType.BYTE)) {
                ent.remove()
            }
        }

        // Layered True Ending death soundscape
        world.playSound(dLoc, Sound.ENTITY_WARDEN_SONIC_BOOM, SoundCategory.HOSTILE, 6f, 0.5f)
        world.playSound(dLoc, Sound.ENTITY_WARDEN_SONIC_BOOM, SoundCategory.HOSTILE, 6f, 0.9f)
        world.playSound(dLoc, Sound.ENTITY_WARDEN_SONIC_BOOM, SoundCategory.HOSTILE, 6f, 1.5f)
        world.playSound(dLoc, Sound.ENTITY_ENDER_DRAGON_HURT, SoundCategory.HOSTILE, 6f, 0.5f)
        world.playSound(dLoc, Sound.ENTITY_ENDER_DRAGON_HURT, SoundCategory.HOSTILE, 6f, 0.8f)
        world.playSound(dLoc, Sound.ENTITY_ENDER_DRAGON_DEATH, SoundCategory.HOSTILE, 6f, 0.8f)
        for (pitch in floatArrayOf(0.5f, 0.55f, 0.6f)) {
            world.playSound(dLoc, Sound.AMBIENT_NETHER_WASTES_MOOD, SoundCategory.HOSTILE, 6f, pitch)
        }
        world.playSound(dLoc, Sound.AMBIENT_WARPED_FOREST_ADDITIONS, SoundCategory.HOSTILE, 6f, 0.65f)
        world.playSound(dLoc, Sound.AMBIENT_WARPED_FOREST_ADDITIONS, SoundCategory.HOSTILE, 6f, 0.5f)

        val portalLoc = getPortalPerchLocation()
        ExperienceUtil.spawnLevelOrbs(portalLoc, config.expLevelsDropped, orbCount = 25)

        val dust = dynamicDustOptions()
        for (i in 0 until 72) {
            val angle = Math.toRadians(i * 5.0)
            val dx = cos(angle) * 1.5
            val dz = sin(angle) * 1.5
            world.spawnParticle(Particle.DUST, portalLoc, 8, dx, 0.1, dz, 0.0, dust)
            world.spawnParticle(Particle.END_ROD, portalLoc, 4, dx * 0.5, 0.1, dz * 0.5, 0.05)
            world.spawnParticle(Particle.FIREWORK, portalLoc, 2, dx * 0.6, 0.2, dz * 0.6, 0.05)
        }

        // Exit portal expanding DRAGON_BREATH waves (ticks 200..300 after death, matching true_ending:ambience/exitportal)
        val waveOrigin = portalLoc.clone().subtract(0.0, 2.5, 0.0)
        for (delay in 200L..300L step 10L) {
            Bukkit.getScheduler().runTaskLater(plugin, Runnable {
                val wScratch = waveOrigin.clone()
                for (i in 0 until 36) {
                    val rad = Math.toRadians(i * 10.0)
                    val cx = cos(rad)
                    val cz = sin(rad)
                    wScratch.set(waveOrigin.x + cx * 0.5, waveOrigin.y, waveOrigin.z + cz * 0.5)
                    world.spawnParticle(Particle.DRAGON_BREATH, wScratch, 0, cx, 0.0, cz, 0.12, 1.0f)
                }
            }, delay)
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
        for (ent in world.getEntitiesByClasses(EnderDragon::class.java, Phantom::class.java, Firework::class.java)) {
            if (ent.persistentDataContainer.has(MobKeys.WITHER_TEMP_ENTITY, PersistentDataType.BYTE)) {
                ent.remove()
            }
        }
    }

    // ========================================================================
    // GEOMETRY & TARGET HELPERS
    // ========================================================================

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
        val cbx = floor(clampedX).toInt()
        val cbz = floor(clampedZ).toInt()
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
        dragon.getLocation(scratchDragonLoc)
        val followSq = config.followRange * config.followRange
        val candidates = mutableListOf<Player>()
        var nearestFallback: Player? = null
        var nearestFallbackSq = 16384.0

        for (p in world.players) {
            if (!isValidPlayer(p)) continue
            p.getLocation(scratchPlayerLoc)
            val dSq = scratchPlayerLoc.distanceSquared(scratchDragonLoc)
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