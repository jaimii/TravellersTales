package project.kompass.travellersTales.boss.traveller

import io.papermc.paper.datacomponent.DataComponentTypes
import io.papermc.paper.datacomponent.item.BannerPatternLayers
import net.kyori.adventure.text.format.NamedTextColor
import org.bukkit.*
import org.bukkit.attribute.Attribute
import org.bukkit.block.banner.Pattern
import org.bukkit.block.banner.PatternType
import org.bukkit.damage.DamageSource
import org.bukkit.damage.DamageType
import org.bukkit.entity.*
import org.bukkit.event.entity.CreatureSpawnEvent
import org.bukkit.inventory.ItemStack
import org.bukkit.inventory.meta.ArmorMeta
import org.bukkit.inventory.meta.trim.ArmorTrim
import org.bukkit.inventory.meta.trim.TrimMaterial
import org.bukkit.inventory.meta.trim.TrimPattern
import org.bukkit.persistence.PersistentDataType
import org.bukkit.potion.PotionEffect
import org.bukkit.potion.PotionEffectType
import org.bukkit.scheduler.BukkitTask
import org.bukkit.scoreboard.Team
import org.bukkit.util.Vector
import project.kompass.travellersTales.TravellersTales
import project.kompass.travellersTales.boss.herobrine.HerobrinePacketController
import project.kompass.travellersTales.registry.MobKeys
import project.kompass.travellersTales.util.mm
import java.util.UUID
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

class ActiveTravellerFight(
    private val plugin: TravellersTales,
    var entity: Mannequin,
    var config: TravellerConfig,
    val huntedPlayerId: UUID? = null,
    val profileUuid: UUID = UUID.randomUUID()
) {
    val travellerId: UUID = entity.uniqueId
    val world: World = entity.world
    private val tasks = HashSet<BukkitTask>()
    private var travellerTeam: Team? = null
    private val spawnOrigin: Location = entity.location.clone()
    private val spawnTimestampMillis: Long = System.currentTimeMillis()
    private var isCleanedUp: Boolean = false

    // Neutral / Stalking & Combat state
    var isProvoked: Boolean = false
        private set
    private var currentCombatTarget: LivingEntity? = null
    private var cachedFallbackPlayer: Player? = null
    private var targetScanCooldownTicks: Int = 0
    private var meleeCooldownTicks: Int = 0
    private var lastSentHeadYaw: Float = Float.NaN
    private var lastSentHeadPitch: Float = Float.NaN

    // Cached DamageSources (rebuilt only on entity rebind)
    private var meleeDamageSource: DamageSource = buildDamageSource(DamageType.MOB_ATTACK)
    private var swirlDamageSource: DamageSource = buildDamageSource(DamageType.MAGIC)
    private var skullDamageSource: DamageSource = buildDamageSource(DamageType.WITHER_SKULL)

    // Gilded Abyss & Crimson Banner Particle Palette
    private val goldColor = Color.fromRGB(229, 193, 88)
    private val crimsonColor = Color.fromRGB(185, 15, 25)
    private val voidBlackColor = Color.fromRGB(15, 10, 22)
    private val gildedTransition = Particle.DustTransition(goldColor, voidBlackColor, 1.4f)
    private val crimsonTransition = Particle.DustTransition(crimsonColor, voidBlackColor, 1.5f)
    private val riftTransition = Particle.DustTransition(crimsonColor, goldColor, 1.8f)

    private var orbitAngle: Double = 0.0

    // Shield State Tracking
    var shieldDisabledUntilTick: Int = 0
        private set
    private var lastShieldBashMillis: Long = 0L

    // Cooldown timestamps
    private var lastTeleportMillis: Long = 0L
    private var lastSwirlMillis: Long = 0L
    private var lastSkullBarrageMillis: Long = 0L
    private var isTeleporting: Boolean = false
    private var isSpinning: Boolean = false

    private fun buildDamageSource(type: DamageType): DamageSource =
        DamageSource.builder(type)
            .withCausingEntity(entity)
            .withDirectEntity(entity)
            .build()

    fun isShieldActive(): Boolean = Bukkit.getCurrentTick() >= shieldDisabledUntilTick

    fun disableShield(ticks: Int) {
        shieldDisabledUntilTick = Bukkit.getCurrentTick() + ticks
    }

    fun rebindEntity(loaded: Mannequin) {
        this.entity = loaded
        meleeDamageSource = buildDamageSource(DamageType.MOB_ATTACK)
        swirlDamageSource = buildDamageSource(DamageType.MAGIC)
        skullDamageSource = buildDamageSource(DamageType.WITHER_SKULL)
        travellerTeam?.addEntity(loaded)
        plugin.bossBarManager.rebindEntity(loaded)
    }

    fun applyDoppelgangerSkin(playerName: String, texture: String, signature: String?) {
        if (isCleanedUp || !entity.isValid || entity.health <= 0.0) return
        entity.profile = TravellerSkinUtil.createDoppelgangerProfile(
            profileUuid = profileUuid,
            playerName = playerName,
            texture = texture,
            signature = signature
        )
    }

    fun start() {
        setupTeam()
        configureEntity()
        equipWayfinderNetheriteAndShield()
        plugin.bossBarManager.createBossBar(entity, config.bossBar)
        playSpawnIntro()
        scheduleCoreLoops()
    }

    private fun setupTeam() {
        val scoreboard = Bukkit.getScoreboardManager().mainScoreboard
        val teamName = "Trav_${travellerId.toString().take(8)}"
        scoreboard.getTeam(teamName)?.unregister()
        travellerTeam = scoreboard.registerNewTeam(teamName).apply {
            setAllowFriendlyFire(false)
            color(NamedTextColor.GOLD)
            addEntity(entity)
        }
    }

    private fun configureEntity() {
        entity.persistentDataContainer.set(MobKeys.MOB_ID, PersistentDataType.STRING, "the_traveller")
        entity.customName(config.displayName.mm())
        entity.isCustomNameVisible = true
        entity.description = null
        entity.isImmovable = false
        entity.setGravity(true)

        entity.isPersistent = false
        entity.isGlowing = true
        entity.fireTicks = 0

        entity.getAttribute(Attribute.MAX_HEALTH)?.baseValue = config.maxHealth
        entity.health = config.maxHealth
        entity.getAttribute(Attribute.MOVEMENT_SPEED)?.baseValue = config.movementSpeed
        entity.getAttribute(Attribute.ATTACK_DAMAGE)?.baseValue = 12.0
        entity.getAttribute(Attribute.FOLLOW_RANGE)?.baseValue = config.followRange // 64.0
        entity.getAttribute(Attribute.KNOCKBACK_RESISTANCE)?.baseValue = 0.6
        entity.getAttribute(Attribute.SAFE_FALL_DISTANCE)?.baseValue = 100.0
        entity.getAttribute(Attribute.FALL_DAMAGE_MULTIPLIER)?.baseValue = 0.0

        // Permanent fire immunity
        entity.addPotionEffect(
            PotionEffect(PotionEffectType.FIRE_RESISTANCE, PotionEffect.INFINITE_DURATION, 0, true, false, false)
        )
    }

    private fun equipWayfinderNetheriteAndShield() {
        fun wayfinderPiece(mat: Material): ItemStack = ItemStack(mat).apply {
            editMeta(ArmorMeta::class.java) { meta ->
                meta.isUnbreakable = true
                meta.trim = ArmorTrim(TrimMaterial.GOLD, TrimPattern.WAYFINDER)
            }
        }

        val eq = entity.equipment
        eq.setHelmet(wayfinderPiece(Material.NETHERITE_HELMET))
        eq.setChestplate(wayfinderPiece(Material.NETHERITE_CHESTPLATE))
        eq.setLeggings(wayfinderPiece(Material.NETHERITE_LEGGINGS))
        eq.setBoots(wayfinderPiece(Material.NETHERITE_BOOTS))
        eq.setItemInMainHand(ItemStack(Material.MACE))
        eq.setItemInOffHand(createTravellerBannerShield())
    }

    private fun createTravellerBannerShield(): ItemStack {
        val shield = ItemStack(Material.SHIELD)
        shield.editMeta { meta ->
            meta.isUnbreakable = true
        }

        val patterns = BannerPatternLayers.bannerPatternLayers()
            .add(Pattern(DyeColor.BLACK, PatternType.STRIPE_BOTTOM))
            .add(Pattern(DyeColor.BLACK, PatternType.MOJANG))
            .add(Pattern(DyeColor.RED, PatternType.RHOMBUS))
            .add(Pattern(DyeColor.RED, PatternType.STRIPE_BOTTOM))
            .add(Pattern(DyeColor.BLACK, PatternType.CIRCLE))
            .add(Pattern(DyeColor.BLACK, PatternType.CURLY_BORDER))
            .add(Pattern(DyeColor.BLACK, PatternType.GRADIENT))
            .build()

        shield.setData(DataComponentTypes.BASE_COLOR, DyeColor.BLACK)
        shield.setData(DataComponentTypes.BANNER_PATTERNS, patterns)
        return shield
    }

    private fun playSpawnIntro() {
        val loc = entity.location.add(0.0, 1.0, 0.0)
        world.playSound(loc, Sound.BLOCK_END_GATEWAY_SPAWN, SoundCategory.HOSTILE, 2f, 0.7f)
        world.playSound(loc, Sound.BLOCK_BELL_RESONATE, SoundCategory.HOSTILE, 2f, 0.6f)
        world.spawnParticle(Particle.DUST_COLOR_TRANSITION, loc, 120, 1.2, 1.5, 1.2, 0.05, gildedTransition)
        world.spawnParticle(Particle.REVERSE_PORTAL, loc, 80, 0.8, 1.2, 0.8, 0.1)
    }

    private fun scheduleCoreLoops() {
        // 1-Tick Loop: Fire suppression, Water buoyancy/swimming, Stalking, or Combat Pursuit & Melee
        runTimer(1L, 1L) {
            if (isCleanedUp || !entity.isValid || entity.health <= 0.0) return@runTimer
            if (meleeCooldownTicks > 0) meleeCooldownTicks--
            if (targetScanCooldownTicks > 0) targetScanCooldownTicks--

            // Extinguish fire immediately so he never visually burns
            if (entity.fireTicks > 0) {
                entity.fireTicks = 0
            }

            if (isTeleporting || isSpinning) return@runTimer

            val mLoc = entity.location
            val swimVelocityY = computeWaterSwimY(mLoc)

            if (!isProvoked) {
                val player = resolveHuntedPlayer() ?: resolveNearestSurvivalPlayerCached()
                if (player != null) {
                    faceTarget(player.eyeLocation)
                    tickStalkingMovement(player, swimVelocityY)
                } else if (swimVelocityY != null) {
                    entity.velocity = Vector(0.0, swimVelocityY, 0.0)
                }
            } else {
                val target = resolveCombatTarget()
                if (target != null) {
                    tickCombatPursuitAndMelee(target, swimVelocityY)
                } else if (swimVelocityY != null) {
                    entity.velocity = Vector(0.0, swimVelocityY, 0.0)
                }
            }
        }

        // 2-Tick Loop: Circular Ambient Wayfinder & Crimson Aura Particles
        runTimer(2L, 2L) {
            if (isCleanedUp || !entity.isValid || entity.health <= 0.0) return@runTimer
            tickCircularAmbientParticles()
        }

        // 10-Tick (0.5s) Combat Skill & Chunk-Unload / Escape Detection Loop
        runTimer(10L, 10L) {
            if (isCleanedUp) return@runTimer
            if (entity.isValid && entity.health <= 0.0) return@runTimer

            if (!entity.isValid || checkHuntedPlayerEscaped()) {
                plugin.travellerManager.handlePlayerEscaped(this)
                return@runTimer
            }
            if (huntedPlayerId == null && entity.location.distanceSquared(spawnOrigin) > config.maxCombatDistanceSquared) {
                entity.teleport(spawnOrigin)
            }

            if (!isProvoked) return@runTimer

            val target = resolveCombatTarget() ?: return@runTimer
            currentCombatTarget = target

            if (isTeleporting || isSpinning) return@runTimer

            val now = System.currentTimeMillis()
            val distSq = entity.location.distanceSquared(target.location)

            if (!isShieldActive() && distSq <= 36.0 && (now - lastShieldBashMillis) >= config.shieldBashCooldownMillis) {
                performShieldBash(target)
                return@runTimer
            }

            if (distSq <= 49.0 && (now - lastSwirlMillis) >= config.swirlAttackCooldownMillis) {
                lastSwirlMillis = now
                triggerSwirlMaceAttack(target)
                return@runTimer
            }

            if (distSq >= 9.0 && distSq <= 1225.0 && (now - lastSkullBarrageMillis) >= config.skullBarrageCooldownMillis) {
                lastSkullBarrageMillis = now
                triggerHomingWitherSkullShower(target)
            }
        }

        // 160-Tick (8s) Audible Enderman Stare Loop
        runTimer(160L, 160L) {
            if (isCleanedUp || !entity.isValid || entity.health <= 0.0) return@runTimer
            if (Random.nextDouble() <= 0.65) {
                world.playSound(entity.location, Sound.ENTITY_ENDERMAN_STARE, SoundCategory.HOSTILE, 2.0f, 0.6f)
            }
        }
    }

    // ========================================================================
    // WATER SWIMMING, STALKING & ACTIVE COMBAT PURSUIT (ZERO-ALLOCATION MATH)
    // ========================================================================

    private fun isWaterBlock(x: Int, y: Int, z: Int): Boolean {
        if (!world.isChunkLoaded(x shr 4, z shr 4)) return false
        val clampedY = y.coerceIn(world.minHeight, world.maxHeight - 1)
        val type = world.getBlockAt(x, clampedY, z).type
        return type == Material.WATER || type == Material.BUBBLE_COLUMN
    }

    /**
     * Returns an upward swim velocity when The Traveller is in water so he always rises
     * to and stays afloat on the surface; returns null when on dry land.
     */
    private fun computeWaterSwimY(mLoc: Location): Double? {
        val bx = mLoc.blockX
        val by = mLoc.blockY
        val bz = mLoc.blockZ

        val feetInWater = entity.isInWater || isWaterBlock(bx, by, bz)
        if (!feetInWater) return null

        if (entity.remainingAir < entity.maximumAir) {
            entity.remainingAir = entity.maximumAir
        }

        val chestInWater = isWaterBlock(bx, (mLoc.y + 0.9).toInt(), bz)
        val eyeInWater = isWaterBlock(bx, (mLoc.y + 1.5).toInt(), bz)

        return when {
            eyeInWater -> 0.24   // Submerged: actively swim strongly upward
            chestInWater -> 0.14 // Neck/chest in water: rise smoothly to surface
            else -> 0.05         // Floating right at the surface
        }
    }

    private fun tickStalkingMovement(player: Player, swimVelocityY: Double?) {
        val mLoc = entity.location
        val pLoc = player.location
        val dx = pLoc.x - mLoc.x
        val dz = pLoc.z - mLoc.z
        val distSq = dx * dx + dz * dz
        if (distSq < 1e-4) {
            if (swimVelocityY != null) {
                entity.velocity = Vector(0.0, swimVelocityY, 0.0)
            }
            return
        }

        when {
            distSq < 121.0 -> { // Closer than 11 blocks -> back away eerily
                val invDist = -1.0 / sqrt(distSq)
                applyHorizontalStep(mLoc, dx * invDist, dz * invDist, 0.22, swimVelocityY)
            }
            distSq > 324.0 -> { // Further than 18 blocks -> creep closer
                val invDist = 1.0 / sqrt(distSq)
                applyHorizontalStep(mLoc, dx * invDist, dz * invDist, 0.26, swimVelocityY)
            }
            else -> {
                val curY = swimVelocityY ?: entity.velocity.y.coerceAtMost(0.0)
                entity.velocity = Vector(0.0, curY, 0.0)
            }
        }
    }

    private fun tickCombatPursuitAndMelee(target: LivingEntity, swimVelocityY: Double?) {
        currentCombatTarget = target
        faceTarget(target.eyeLocation)

        val mLoc = entity.location
        val tLoc = target.location
        val dx = tLoc.x - mLoc.x
        val dz = tLoc.z - mLoc.z
        val distSq = dx * dx + dz * dz

        if (distSq > 5.5) {
            val invDist = 1.0 / sqrt(distSq)
            applyHorizontalStep(mLoc, dx * invDist, dz * invDist, config.movementSpeed.coerceAtLeast(0.28), swimVelocityY)
        } else if (swimVelocityY != null) {
            entity.velocity = Vector(0.0, swimVelocityY, 0.0)
        }

        if (distSq <= 9.0 && abs(tLoc.y - mLoc.y) <= 2.5 && meleeCooldownTicks <= 0) {
            meleeCooldownTicks = 18
            entity.swingMainHand()
            target.damage(12.0, meleeDamageSource)
            onMeleeAttack(target)
        }
    }

    private fun applyHorizontalStep(
        currentLoc: Location,
        dirX: Double,
        dirZ: Double,
        speed: Double,
        swimVelocityY: Double?
    ) {
        val yVel = if (swimVelocityY != null) {
            swimVelocityY
        } else {
            val aheadX = (currentLoc.x + dirX).toInt()
            val aheadY = currentLoc.blockY
            val aheadZ = (currentLoc.z + dirZ).toInt()
            if (entity.isOnGround && world.isChunkLoaded(aheadX shr 4, aheadZ shr 4)) {
                val aheadBlock = world.getBlockAt(aheadX, aheadY, aheadZ)
                val aboveBlock = world.getBlockAt(aheadX, (aheadY + 1).coerceAtMost(world.maxHeight - 1), aheadZ)
                if (aheadBlock.type.isSolid && aboveBlock.isPassable) 0.42 else entity.velocity.y
            } else {
                entity.velocity.y
            }
        }
        val effectiveSpeed = if (swimVelocityY != null) speed * 0.85 else speed
        entity.velocity = Vector(dirX * effectiveSpeed, yVel, dirZ * effectiveSpeed)
    }

    fun provoke(attacker: LivingEntity?) {
        if (isProvoked) return
        isProvoked = true

        world.playSound(entity.location, Sound.ENTITY_ENDERMAN_SCREAM, SoundCategory.HOSTILE, 2.5f, 0.65f)
        world.playSound(entity.location, Sound.BLOCK_BELL_RESONATE, SoundCategory.HOSTILE, 2.0f, 0.6f)
        world.spawnParticle(
            Particle.DUST_COLOR_TRANSITION,
            entity.location.add(0.0, 1.2, 0.0),
            50, 0.8, 1.0, 0.8, 0.1,
            riftTransition
        )

        val target = attacker ?: resolveHuntedPlayer() ?: resolveNearestSurvivalPlayerCached()
        if (target != null) {
            currentCombatTarget = target
            faceTarget(target.eyeLocation)
            if (target is Player) {
                target.sendActionBar("<bold><red>The Traveller has been provoked!</red></bold>".mm())
            }
        }
    }

    private fun checkHuntedPlayerEscaped(): Boolean {
        val targetId = huntedPlayerId ?: return false
        val hunted = Bukkit.getPlayer(targetId)

        if (hunted == null || !hunted.isOnline || hunted.world != world) {
            return true
        }

        if (!isTeleporting && hunted.location.distanceSquared(entity.location) > config.maxCombatDistanceSquared) {
            return true
        }

        val aliveMillis = System.currentTimeMillis() - spawnTimestampMillis
        if (aliveMillis > 60_000L && plugin.travellerManager.isDaytime()) {
            return true
        }

        return false
    }

    private fun tickCircularAmbientParticles() {
        orbitAngle = (orbitAngle + 0.14) % (2.0 * PI)
        val baseLoc = entity.location
        val bx = baseLoc.x
        val by = baseLoc.y
        val bz = baseLoc.z
        val scratch = baseLoc.clone()

        val groundRadius = 1.65
        val groundY = by + 0.15
        for (i in 0 until 12) {
            val theta = orbitAngle + (i * PI / 6.0)
            scratch.set(bx + cos(theta) * groundRadius, groundY, bz + sin(theta) * groundRadius)
            val transition = if (i % 2 == 0) gildedTransition else crimsonTransition
            world.spawnParticle(Particle.DUST_COLOR_TRANSITION, scratch, 1, 0.0, 0.0, 0.0, 0.0, transition)
        }
        for (node in 0..1) {
            val nodeAngle = orbitAngle + (node * PI)
            scratch.set(bx + cos(nodeAngle) * groundRadius, groundY + 0.05, bz + sin(nodeAngle) * groundRadius)
            world.spawnParticle(Particle.SOUL_FIRE_FLAME, scratch, 1, 0.02, 0.02, 0.02, 0.0)
        }

        val midRadius = 1.1
        val midY = by + 1.15 + sin(orbitAngle * 2.0) * 0.35
        for (i in 0 until 8) {
            val theta = -orbitAngle * 1.5 + (i * PI / 4.0)
            scratch.set(bx + cos(theta) * midRadius, midY, bz + sin(theta) * midRadius)
            world.spawnParticle(Particle.DUST_COLOR_TRANSITION, scratch, 1, 0.0, 0.0, 0.0, 0.0, gildedTransition)
        }

        val haloRadius = 0.55
        val haloY = by + 2.35
        for (i in 0 until 6) {
            val theta = (orbitAngle * 2.0) + (i * PI / 3.0)
            scratch.set(bx + cos(theta) * haloRadius, haloY, bz + sin(theta) * haloRadius)
            world.spawnParticle(Particle.DUST_COLOR_TRANSITION, scratch, 1, 0.0, 0.0, 0.0, 0.0, crimsonTransition)
        }
    }

    // ========================================================================
    // SHIELD BASH SKILL
    // ========================================================================

    fun performShieldBash(target: LivingEntity) {
        val now = System.currentTimeMillis()
        if ((now - lastShieldBashMillis) < config.shieldBashCooldownMillis) return
        lastShieldBashMillis = now

        entity.swingOffHand()

        val origin = entity.location.clone().add(0.0, 1.0, 0.0)
        world.playSound(origin, Sound.ITEM_SHIELD_BLOCK, SoundCategory.HOSTILE, 1.8f, 0.8f)
        world.playSound(origin, Sound.ENTITY_PLAYER_ATTACK_KNOCKBACK, SoundCategory.HOSTILE, 1.6f, 0.9f)
        world.playSound(origin, Sound.ITEM_MACE_SMASH_GROUND, SoundCategory.HOSTILE, 1.2f, 1.4f)

        val lookDir = entity.location.direction.setY(0.0)
        if (lookDir.lengthSquared() > 1e-4) lookDir.normalize() else lookDir.setX(1.0)
        val impactLoc = origin.clone().add(lookDir.clone().multiply(1.2))

        world.spawnParticle(Particle.SWEEP_ATTACK, impactLoc, 3, 0.3, 0.1, 0.3, 0.0)
        world.spawnParticle(Particle.GUST, impactLoc, 6, 0.4, 0.4, 0.4, 0.0)
        world.spawnParticle(Particle.DUST_COLOR_TRANSITION, impactLoc, 30, 0.5, 0.5, 0.5, 0.05, crimsonTransition)

        val pushDir = target.location.toVector().subtract(entity.location.toVector()).setY(0.0)
        if (pushDir.lengthSquared() > 1e-4) pushDir.normalize() else pushDir.setX(1.0)

        Bukkit.getScheduler().runTask(plugin, Runnable {
            if (target.isValid) {
                target.velocity = pushDir.multiply(config.shieldBashKnockback).setY(0.35)
                if (target is Player) {
                    target.sendActionBar("<bold><red>The Traveller bashes you back with his shield!</red></bold>".mm())
                }
            }
        })
    }

    // ========================================================================
    // COMBAT EVENTS & SKILLS
    // ========================================================================

    fun onDamaged(attacker: LivingEntity?) {
        if (entity.fireTicks > 0) {
            entity.fireTicks = 0
        }
        provoke(attacker)
        world.playSound(entity.location, Sound.ENTITY_ENDERMAN_HURT, SoundCategory.HOSTILE, 1.8f, 0.65f)

        val target = attacker ?: resolveCombatTarget() ?: return
        currentCombatTarget = target

        if (!isShieldActive() && entity.location.distanceSquared(target.location) <= 25.0) {
            val now = System.currentTimeMillis()
            if ((now - lastShieldBashMillis) >= config.shieldBashCooldownMillis) {
                performShieldBash(target)
            }
        }

        val now = System.currentTimeMillis()
        if (!isTeleporting &&
            (now - lastTeleportMillis) >= config.teleportCooldownMillis &&
            Random.nextDouble() <= config.teleportProcChance
        ) {
            lastTeleportMillis = now
            triggerTravellerTeleport(target)
        }
    }

    fun onMeleeAttack(target: LivingEntity) {
        world.playSound(target.location, Sound.ITEM_MACE_SMASH_GROUND, SoundCategory.HOSTILE, 1.5f, 0.75f)
        world.spawnParticle(
            Particle.DUST_COLOR_TRANSITION,
            target.location.add(0.0, 1.0, 0.0),
            25, 0.4, 0.4, 0.4, 0.05,
            riftTransition
        )
    }

    private fun triggerTravellerTeleport(target: LivingEntity) {
        isTeleporting = true
        world.playSound(entity.location, Sound.ENTITY_EVOKER_PREPARE_ATTACK, SoundCategory.HOSTILE, 1.8f, 1.6f)
        world.playSound(entity.location, Sound.BLOCK_BELL_USE, SoundCategory.HOSTILE, 1.8f, 1.5f)

        runLater(10L) {
            if (!entity.isValid) {
                isTeleporting = false
                return@runLater
            }
            spawnParticleSphere(entity.location.add(0.0, 1.2, 0.0), radius = 3.5, points = 180)
        }

        listOf(25L, 30L, 35L).forEach { delay ->
            runLater(delay) {
                if (!entity.isValid) return@runLater
                val cLoc = entity.location.add(0.0, 1.2, 0.0)
                world.spawnParticle(Particle.DUST_COLOR_TRANSITION, cLoc, 80, 1.1, 1.1, 1.1, 0.0, crimsonTransition)
                world.spawnParticle(Particle.REVERSE_PORTAL, cLoc, 60, 1.0, 1.0, 1.0, 0.05)
                world.spawnParticle(Particle.SCULK_SOUL, cLoc, 25, 0.8, 0.8, 0.8, 0.02)
            }
        }

        runLater(38L) {
            if (!entity.isValid) return@runLater
            world.playSound(entity.location, Sound.BLOCK_END_GATEWAY_SPAWN, SoundCategory.HOSTILE, 1.8f, 0.6f)
            world.playSound(entity.location, Sound.ITEM_TRIDENT_RETURN, SoundCategory.HOSTILE, 1.8f, 0.6f)
        }

        runLater(40L) {
            try {
                if (!entity.isValid) return@runLater
                val origin = entity.location.add(0.0, 1.2, 0.0)
                world.spawnParticle(Particle.DUST_COLOR_TRANSITION, origin, 150, 1.4, 1.4, 1.4, 0.02, riftTransition)
                world.spawnParticle(Particle.FLASH, origin, 1, 0.0, 0.0, 0.0, 0.0, goldColor)

                val currentTarget = if (target.isValid && target.world == world) {
                    target
                } else {
                    resolveCombatTarget()
                }

                val dest = if (currentTarget != null && currentTarget.world == world) {
                    findTeleportSpotAround(currentTarget.location, spreadRadius = 4.0)
                } else {
                    entity.location
                }

                entity.teleport(dest)
                world.playSound(dest, Sound.ENTITY_ENDERMAN_TELEPORT, SoundCategory.HOSTILE, 2.0f, 0.7f)
                world.playSound(dest, Sound.ENTITY_SHULKER_TELEPORT, SoundCategory.HOSTILE, 1.8f, 0.6f)
                world.playSound(dest, Sound.ITEM_TRIDENT_RIPTIDE_3, SoundCategory.HOSTILE, 1.5f, 1.6f)

                if (currentTarget != null) {
                    currentCombatTarget = currentTarget
                    faceTarget(currentTarget.eyeLocation)
                }

                listOf(2L, 5L).forEach { postDelay ->
                    runLater(postDelay) {
                        if (!entity.isValid) return@runLater
                        val aLoc = entity.location.add(0.0, 1.2, 0.0)
                        world.spawnParticle(Particle.DUST_COLOR_TRANSITION, aLoc, 100, 1.2, 1.2, 1.2, 0.0, gildedTransition)
                        world.spawnParticle(Particle.PORTAL, aLoc, 80, 1.0, 1.0, 1.0, 0.2)
                    }
                }
            } finally {
                runLater(6L) { isTeleporting = false }
            }
        }
    }

    private fun triggerSwirlMaceAttack(target: LivingEntity) {
        isSpinning = true
        world.playSound(entity.location, Sound.ENTITY_PLAYER_ATTACK_SWEEP, SoundCategory.HOSTILE, 1.8f, 0.8f)
        world.playSound(entity.location, Sound.ENTITY_BREEZE_INHALE, SoundCategory.HOSTILE, 1.8f, 0.9f)

        val lungeDir = target.location.toVector().subtract(entity.location.toVector()).setY(0.0)
        if (lungeDir.lengthSquared() > 1e-4) {
            lungeDir.normalize().multiply(0.55).setY(0.25)
            entity.velocity = lungeDir
        }

        runLater(10L) {
            if (!entity.isValid) {
                isSpinning = false
                return@runLater
            }

            var spinTick = 0
            var spinTask: BukkitTask? = null
            spinTask = runTimer(1L, 1L) {
                spinTick++
                if (!entity.isValid || spinTick > 10) {
                    cancelTask(spinTask)
                    return@runTimer
                }

                val newYaw = entity.yaw + 60f
                entity.setRotation(newYaw, entity.pitch)
                broadcastHeadRotationNearby(newYaw, entity.pitch)
                if (spinTick % 2 == 0) {
                    entity.swingMainHand()
                }
                if (spinTick == 1 || spinTick == 6) {
                    val pLoc = entity.location.add(0.0, 1.0, 0.0)
                    world.spawnParticle(Particle.CLOUD, pLoc, 7, 0.9, 0.9, 0.9, 0.0)
                    world.spawnParticle(Particle.DUST_COLOR_TRANSITION, pLoc, 15, 0.9, 0.5, 0.9, 0.0, gildedTransition)
                }
            }

            runLater(10L) {
                isSpinning = false
                if (!entity.isValid) return@runLater

                val center = entity.location.add(0.0, 1.0, 0.0)
                entity.swingMainHand()
                world.spawnParticle(Particle.CLOUD, center, 15, 1.2, 0.9, 1.2, 0.02)
                world.playSound(center, Sound.ITEM_MACE_SMASH_GROUND, SoundCategory.HOSTILE, 2.2f, 0.8f)
                world.playSound(center, Sound.ENTITY_PLAYER_ATTACK_SWEEP, SoundCategory.HOSTILE, 2.0f, 0.7f)

                for (i in 0 until 8) {
                    val angle = 2.0 * PI * i / 8.0
                    val ringPt = center.clone().add(cos(angle) * 2.2, 0.0, sin(angle) * 2.2)
                    world.spawnParticle(Particle.SWEEP_ATTACK, ringPt, 3, 0.3, 0.1, 0.3, 0.0)
                    world.spawnParticle(Particle.DUST_COLOR_TRANSITION, ringPt, 10, 0.3, 0.2, 0.3, 0.0, riftTransition)
                }

                entity.location.getNearbyLivingEntities(4.0).forEach { victim ->
                    if (victim == entity) return@forEach
                    victim.damage(8.0, swirlDamageSource)
                    val pushDir = victim.location.toVector().subtract(entity.location.toVector()).setY(0.0)
                    if (pushDir.lengthSquared() > 1e-4) pushDir.normalize() else pushDir.setX(1.0)
                    victim.velocity = pushDir.multiply(1.4).setY(0.65)
                }
            }
        }
    }

    private fun triggerHomingWitherSkullShower(primaryTarget: LivingEntity) {
        world.playSound(entity.location, Sound.ENTITY_ENDERMAN_SCREAM, SoundCategory.HOSTILE, 1.6f, 0.75f)
        for (i in 0 until 3) {
            runLater(i * 10L) {
                if (!entity.isValid || entity.health <= 0.0) return@runLater
                val currentTarget = if (primaryTarget.isValid && !primaryTarget.isDead) {
                    primaryTarget
                } else {
                    resolveCombatTarget() ?: return@runLater
                }
                entity.swingMainHand()
                spawnHomingWitherSkull(currentTarget)
            }
        }
    }

    private fun spawnHomingWitherSkull(target: LivingEntity) {
        val eye = entity.location.add(0.0, 1.62, 0.0)
        val initialDir = target.location.clone().add(0.0, 1.1, 0.0)
            .toVector().subtract(eye.toVector()).normalize()
        val spawnLoc = eye.clone().add(initialDir.clone().multiply(0.8))

        world.playSound(spawnLoc, Sound.ENTITY_WITHER_SHOOT, SoundCategory.HOSTILE, 1.8f, 0.75f)
        world.playSound(spawnLoc, Sound.ENTITY_BLAZE_SHOOT, SoundCategory.HOSTILE, 1.8f, 1.0f)

        val skull = world.spawn(spawnLoc, WitherSkull::class.java, CreatureSpawnEvent.SpawnReason.CUSTOM) { ws ->
            ws.shooter = entity
            ws.persistentDataContainer.set(MobKeys.TRAVELLER_PROJECTILE, PersistentDataType.BYTE, 1)
            ws.velocity = initialDir.clone().multiply(0.9)
        }

        var ticks = 0
        var homingTask: BukkitTask? = null
        homingTask = runTimer(1L, 1L) {
            ticks++
            if (isCleanedUp || !skull.isValid || skull.isDead || !target.isValid || target.isDead ||
                ticks > 80 || skull.location.distanceSquared(spawnLoc) > 1600.0
            ) {
                if (skull.isValid) {
                    detonateHomingSkull(skull.location)
                    skull.remove()
                }
                cancelTask(homingTask)
                return@runTimer
            }

            val sLoc = skull.location
            val tLoc = target.location
            val dx = tLoc.x - sLoc.x
            val dy = (tLoc.y + 1.1) - sLoc.y
            val dz = tLoc.z - sLoc.z
            val desiredLenSq = dx * dx + dy * dy + dz * dz
            if (desiredLenSq > 1e-4) {
                val invLen = 1.0 / sqrt(desiredLenSq)
                val desiredDir = Vector(dx * invLen, dy * invLen, dz * invLen)
                val currentVel = skull.velocity
                val currentDir = if (currentVel.lengthSquared() > 1e-4) currentVel.normalize() else desiredDir
                val steered = currentDir.multiply(0.65).add(desiredDir.multiply(0.35)).normalize()
                skull.velocity = steered.multiply(0.9)
            }

            world.spawnParticle(Particle.DUST_COLOR_TRANSITION, sLoc, 4, 0.15, 0.15, 0.15, 0.0, riftTransition)
            world.spawnParticle(Particle.SOUL_FIRE_FLAME, sLoc, 3, 0.15, 0.15, 0.15, 0.02)
            world.spawnParticle(Particle.SMOKE, sLoc, 2, 0.1, 0.1, 0.1, 0.01)

            val chunkLoaded = world.isChunkLoaded(sLoc.blockX shr 4, sLoc.blockZ shr 4)
            val hitBlock = !chunkLoaded || !sLoc.block.isPassable
            val hitPlayer = world.players.any { !it.isDead && it.location.distanceSquared(sLoc) <= 2.25 }
            val hitEntity = hitPlayer ||
                    (target !is Player && desiredLenSq <= 2.25) ||
                    (ticks % 2 == 0 && sLoc.getNearbyLivingEntities(1.5).any { it != entity })

            if (hitEntity || hitBlock) {
                detonateHomingSkull(sLoc)
                skull.remove()
                cancelTask(homingTask)
            }
        }
    }

    fun detonateHomingSkull(loc: Location) {
        world.playSound(loc, Sound.ENTITY_DRAGON_FIREBALL_EXPLODE, SoundCategory.HOSTILE, 1.5f, 1.0f)
        world.spawnParticle(Particle.LAVA, loc, 15, 0.5, 0.5, 0.5, 0.0)
        world.spawnParticle(Particle.SOUL_FIRE_FLAME, loc, 25, 0.3, 0.3, 0.3, 0.12)
        world.spawnParticle(Particle.DUST_COLOR_TRANSITION, loc, 35, 0.6, 0.6, 0.6, 0.05, riftTransition)

        loc.getNearbyLivingEntities(2.5).forEach { victim ->
            if (victim == entity) return@forEach
            victim.damage(8.0, skullDamageSource)
            victim.fireTicks = 60
            victim.addPotionEffect(PotionEffect(PotionEffectType.WITHER, 80, 0, false, true, true))
        }
    }

    fun playRiftVanishAndCleanup() {
        if (entity.isValid) {
            val loc = entity.location.add(0.0, 1.2, 0.0)
            world.playSound(loc, Sound.ENTITY_ENDERMAN_TELEPORT, SoundCategory.HOSTILE, 2.0f, 0.6f)
            world.spawnParticle(Particle.REVERSE_PORTAL, loc, 100, 0.8, 1.2, 0.8, 0.1)
            world.spawnParticle(Particle.DUST_COLOR_TRANSITION, loc, 80, 1.0, 1.2, 1.0, 0.05, crimsonTransition)
        }
        forceCleanup(killEntity = true)
    }

    fun onDeath() {
        world.playSound(entity.location, Sound.ENTITY_ENDERMAN_SCREAM, SoundCategory.HOSTILE, 2.0f, 0.6f)
        world.spawnParticle(
            Particle.DUST_COLOR_TRANSITION,
            entity.location.add(0.0, 1.0, 0.0),
            120, 1.0, 1.2, 1.0, 0.1,
            riftTransition
        )
        forceCleanup(killEntity = false)
    }

    fun forceCleanup(killEntity: Boolean) {
        isCleanedUp = true
        cancelAllTasks()
        plugin.bossBarManager.unregisterById(travellerId)
        travellerTeam?.unregister()
        travellerTeam = null

        for (skull in world.getEntitiesByClass(WitherSkull::class.java)) {
            if (skull.persistentDataContainer.has(MobKeys.TRAVELLER_PROJECTILE, PersistentDataType.BYTE)) {
                skull.remove()
            }
        }

        if (killEntity) {
            if (entity.isValid) {
                entity.remove()
            } else {
                (Bukkit.getEntity(travellerId) as? Mannequin)?.remove()
            }
        }
    }

    private fun resolveHuntedPlayer(): Player? {
        val id = huntedPlayerId ?: return null
        val p = Bukkit.getPlayer(id)
        return if (p != null && p.isOnline && !p.isDead && p.world == world &&
            (p.gameMode == GameMode.SURVIVAL || p.gameMode == GameMode.ADVENTURE)
        ) p else null
    }

    private fun resolveNearestSurvivalPlayerCached(): Player? {
        val cached = cachedFallbackPlayer
        if (cached != null && cached.isOnline && !cached.isDead && cached.world == world &&
            (cached.gameMode == GameMode.SURVIVAL || cached.gameMode == GameMode.ADVENTURE) &&
            targetScanCooldownTicks > 0
        ) {
            return cached
        }
        if (targetScanCooldownTicks > 0) return null

        targetScanCooldownTicks = 10
        val eLoc = entity.location
        val followSq = config.followRange * config.followRange
        var nearest: Player? = null
        var bestDistSq = followSq

        for (p in world.players) {
            if (p.isDead || (p.gameMode != GameMode.SURVIVAL && p.gameMode != GameMode.ADVENTURE)) continue
            val dSq = p.location.distanceSquared(eLoc)
            if (dSq <= bestDistSq) {
                bestDistSq = dSq
                nearest = p
            }
        }
        cachedFallbackPlayer = nearest
        return nearest
    }

    private fun resolveCombatTarget(): LivingEntity? {
        val current = currentCombatTarget
        if (current != null && current.isValid && !current.isDead && current.world == world) {
            if (current !is Player || (current.gameMode == GameMode.SURVIVAL || current.gameMode == GameMode.ADVENTURE)) {
                return current
            }
        }
        val hunted = resolveHuntedPlayer()
        if (hunted != null) return hunted
        return resolveNearestSurvivalPlayerCached()
    }

    private fun faceTarget(targetEyeLocation: Location) {
        val eLoc = entity.location
        val dx = targetEyeLocation.x - eLoc.x
        val dy = targetEyeLocation.y - (eLoc.y + 1.62)
        val dz = targetEyeLocation.z - eLoc.z
        val horizSq = dx * dx + dz * dz
        if (horizSq + dy * dy < 1e-4) return

        val yaw = Math.toDegrees(atan2(-dx, dz)).toFloat()
        val pitch = Math.toDegrees(-atan2(dy, sqrt(horizSq))).toFloat().coerceIn(-45f, 45f)
        entity.setRotation(yaw, pitch)

        if (lastSentHeadYaw.isNaN() || abs(yaw - lastSentHeadYaw) >= 0.5f || abs(pitch - lastSentHeadPitch) >= 0.5f) {
            lastSentHeadYaw = yaw
            lastSentHeadPitch = pitch
            broadcastHeadRotationNearby(yaw, pitch)
        }
    }

    private fun broadcastHeadRotationNearby(yaw: Float, pitch: Float) {
        val eLoc = entity.location
        val viewers = world.players.filter { it.location.distanceSquared(eLoc) <= 4096.0 }
        if (viewers.isNotEmpty()) {
            HerobrinePacketController.broadcastHeadRotation(entity.entityId, viewers, yaw, pitch)
        }
    }

    private fun spawnParticleSphere(center: Location, radius: Double, points: Int) {
        val goldenAngle = PI * (3.0 - sqrt(5.0))
        val scratch = center.clone()
        val cx = center.x
        val cy = center.y
        val cz = center.z
        for (i in 0 until points) {
            val y = 1.0 - (i / (points - 1).toDouble()) * 2.0
            val r = sqrt(1.0 - y * y)
            val theta = goldenAngle * i
            scratch.set(cx + cos(theta) * r * radius, cy + y * radius, cz + sin(theta) * r * radius)
            world.spawnParticle(Particle.DUST_COLOR_TRANSITION, scratch, 1, 0.0, 0.0, 0.0, 0.0, riftTransition)
        }
    }

    private fun findTeleportSpotAround(targetLoc: Location, spreadRadius: Double): Location {
        val minY = world.minHeight + 1
        val maxY = world.maxHeight - 2

        repeat(12) {
            val angle = Random.nextDouble(0.0, 2.0 * PI)
            val r = Random.nextDouble(2.0, spreadRadius)
            val bx = (targetLoc.x + cos(angle) * r).toInt()
            val bz = (targetLoc.z + sin(angle) * r).toInt()
            if (!world.isChunkLoaded(bx shr 4, bz shr 4)) return@repeat

            val baseY = targetLoc.blockY
            for (dy in 2 downTo -3) {
                val y = (baseY + dy).coerceIn(minY, maxY)
                val ground = world.getBlockAt(bx, y - 1, bz)
                val feet = world.getBlockAt(bx, y, bz)
                val head = world.getBlockAt(bx, y + 1, bz)
                if (ground.type.isSolid && !ground.isLiquid && feet.isPassable && head.isPassable) {
                    val check = Location(world, bx + 0.5, y.toDouble(), bz + 0.5)
                    val dir = targetLoc.toVector().subtract(check.toVector())
                    if (dir.lengthSquared() > 1e-4) check.setDirection(dir)
                    return check
                }
            }
        }
        return targetLoc.clone()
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