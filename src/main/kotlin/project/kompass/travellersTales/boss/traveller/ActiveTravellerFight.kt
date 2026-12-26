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
import java.util.ArrayDeque
import java.util.PriorityQueue
import java.util.UUID
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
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
    private val activeSkullIds = HashSet<UUID>()
    private var travellerTeam: Team? = null
    private val spawnOrigin: Location = entity.location.clone()
    private val spawnTimestampMillis: Long = System.currentTimeMillis()
    private var isCleanedUp: Boolean = false

    // Reusable scratch objects for zero-alloc 1-tick & 2-tick loops
    private val scratchEntityLoc = Location(null, 0.0, 0.0, 0.0)
    private val scratchTargetLoc = Location(null, 0.0, 0.0, 0.0)
    private val scratchPlayerLoc = Location(null, 0.0, 0.0, 0.0)
    private val scratchLoc = Location(null, 0.0, 0.0, 0.0)
    private val scratchViewers = ArrayList<Player>()

    // Neutral / Stalking & Combat state
    var isProvoked: Boolean = false
        private set
    private var currentCombatTarget: LivingEntity? = null
    private var cachedFallbackPlayer: Player? = null
    private var targetScanCooldownTicks: Int = 0
    private var meleeCooldownTicks: Int = 0
    private var jumpCooldownTicks: Int = 0
    private var lastSentHeadYaw: Float = Float.NaN
    private var lastSentHeadPitch: Float = Float.NaN

    // Custom 3D A* Pathfinder State (reusable collections to avoid GC churn)
    private val waypoints = ArrayDeque<Location>()
    private val openSet = PriorityQueue<PathNode>()
    private val closedSet = HashSet<Long>(256)
    private val gScore = HashMap<Long, Double>(256)
    private val cameFrom = HashMap<Long, Long>(256)
    private val pathTraceBuffer = ArrayList<Location>(64)

    private var pathRecalcCooldownTicks: Int = 0
    private var lastPathGoalX: Int = Int.MIN_VALUE
    private var lastPathGoalY: Int = Int.MIN_VALUE
    private var lastPathGoalZ: Int = Int.MIN_VALUE
    private var lastPosX: Double = Double.NaN
    private var lastPosZ: Double = Double.NaN
    private var stuckTicks: Int = 0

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
        entity.getAttribute(Attribute.STEP_HEIGHT)?.baseValue = 0.6
        entity.getAttribute(Attribute.SAFE_FALL_DISTANCE)?.baseValue = 100.0
        entity.getAttribute(Attribute.FALL_DAMAGE_MULTIPLIER)?.baseValue = 0.0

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
        // 1-Tick Loop: Fire suppression, Water buoyancy/swimming, Pathfinding, Jumping & Melee
        runTimer(1L, 1L) {
            if (isCleanedUp || !entity.isValid || entity.health <= 0.0) return@runTimer
            if (meleeCooldownTicks > 0) meleeCooldownTicks--
            if (targetScanCooldownTicks > 0) targetScanCooldownTicks--
            if (jumpCooldownTicks > 0) jumpCooldownTicks--
            if (pathRecalcCooldownTicks > 0) pathRecalcCooldownTicks--

            if (entity.fireTicks > 0) {
                entity.fireTicks = 0
            }

            if (isTeleporting || isSpinning) return@runTimer

            entity.getLocation(scratchEntityLoc)
            val swimVelocityY = computeWaterSwimY(scratchEntityLoc)

            if (!isProvoked) {
                val player = resolveHuntedPlayer() ?: resolveNearestSurvivalPlayerCached()
                if (player != null) {
                    player.getLocation(scratchTargetLoc)
                    faceTarget(scratchEntityLoc, scratchTargetLoc.x, scratchTargetLoc.y + player.eyeHeight, scratchTargetLoc.z)
                    tickStalkingMovement(player, scratchEntityLoc, scratchTargetLoc, swimVelocityY)
                } else if (swimVelocityY != null) {
                    entity.velocity = Vector(0.0, swimVelocityY, 0.0)
                }
            } else {
                val target = resolveCombatTarget()
                if (target != null) {
                    tickCombatPursuitAndMelee(target, scratchEntityLoc, swimVelocityY)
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
            entity.getLocation(scratchEntityLoc)
            if (huntedPlayerId == null && scratchEntityLoc.distanceSquared(spawnOrigin) > config.maxCombatDistanceSquared) {
                entity.teleport(spawnOrigin)
            }

            if (!isProvoked) return@runTimer

            val target = resolveCombatTarget() ?: return@runTimer
            currentCombatTarget = target

            if (isTeleporting || isSpinning) return@runTimer

            val now = System.currentTimeMillis()
            target.getLocation(scratchTargetLoc)
            val distSq = scratchEntityLoc.distanceSquared(scratchTargetLoc)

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
                entity.getLocation(scratchEntityLoc)
                world.playSound(scratchEntityLoc, Sound.ENTITY_ENDERMAN_STARE, SoundCategory.HOSTILE, 2.0f, 0.6f)
            }
        }
    }

    // ========================================================================
    // WATER SWIMMING, 3D A* PATHFINDING & JUMP-CAPABLE MOVEMENT
    // ========================================================================

    private fun isWaterBlock(x: Int, y: Int, z: Int): Boolean {
        if (!world.isChunkLoaded(x shr 4, z shr 4)) return false
        val clampedY = y.coerceIn(world.minHeight, world.maxHeight - 1)
        val type = world.getBlockAt(x, clampedY, z).type
        return type == Material.WATER || type == Material.BUBBLE_COLUMN
    }

    private fun computeWaterSwimY(mLoc: Location): Double? {
        val bx = mLoc.blockX
        val by = mLoc.blockY
        val bz = mLoc.blockZ

        val feetInWater = entity.isInWater || isWaterBlock(bx, by, bz)
        if (!feetInWater) return null

        if (entity.remainingAir < entity.maximumAir) {
            entity.remainingAir = entity.maximumAir
        }

        val chestInWater = isWaterBlock(bx, floor(mLoc.y + 0.9).toInt(), bz)
        val eyeInWater = isWaterBlock(bx, floor(mLoc.y + 1.5).toInt(), bz)

        return when {
            eyeInWater -> 0.24
            chestInWater -> 0.14
            else -> 0.05
        }
    }

    private fun isGroundedAt(loc: Location): Boolean {
        if (entity.isOnGround) return true
        val bx = floor(loc.x).toInt()
        val by = floor(loc.y - 0.15).toInt()
        val bz = floor(loc.z).toInt()
        if (!world.isChunkLoaded(bx shr 4, bz shr 4)) return false
        if (by < world.minHeight || by >= world.maxHeight) return false
        return !world.getBlockAt(bx, by, bz).isPassable
    }

    private fun tickStalkingMovement(player: Player, mLoc: Location, pLoc: Location, swimVelocityY: Double?) {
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
                waypoints.clear()
                val invDist = -1.0 / sqrt(distSq)
                stepWithJumpCheck(mLoc, dx * invDist, dz * invDist, 0.22, forceJump = false, swimVelocityY = swimVelocityY)
            }
            distSq > 324.0 -> { // Further than 18 blocks -> pathfind closer
                navigateToward(mLoc, pLoc, 0.26, swimVelocityY, allowTeleportRescue = false, targetEntity = player)
            }
            else -> {
                waypoints.clear()
                stuckTicks = 0
                val curY = swimVelocityY ?: entity.velocity.y.coerceAtMost(0.0)
                entity.velocity = Vector(0.0, curY, 0.0)
            }
        }
    }

    private fun tickCombatPursuitAndMelee(target: LivingEntity, mLoc: Location, swimVelocityY: Double?) {
        currentCombatTarget = target
        target.getLocation(scratchTargetLoc)
        faceTarget(mLoc, scratchTargetLoc.x, scratchTargetLoc.y + target.eyeHeight, scratchTargetLoc.z)

        val dx = scratchTargetLoc.x - mLoc.x
        val dz = scratchTargetLoc.z - mLoc.z
        val distSq = dx * dx + dz * dz

        if (distSq > 5.5) {
            navigateToward(
                mLoc,
                scratchTargetLoc,
                config.movementSpeed.coerceAtLeast(0.28),
                swimVelocityY,
                allowTeleportRescue = true,
                targetEntity = target
            )
        } else {
            waypoints.clear()
            stuckTicks = 0
            if (swimVelocityY != null) {
                entity.velocity = Vector(0.0, swimVelocityY, 0.0)
            }
        }

        if (distSq <= 9.0 && abs(scratchTargetLoc.y - mLoc.y) <= 2.5 && meleeCooldownTicks <= 0) {
            meleeCooldownTicks = 18
            entity.swingMainHand()
            target.damage(12.0, meleeDamageSource)
            onMeleeAttack(target)
        }
    }

    /**
     * Hybrid direct-steering + bounded 3D A* pathfinder for Mannequin:
     * - Walks/jumps directly when unobstructed.
     * - Switches to 3D A* waypoints around walls, trees, cliffs, and doorways whenever blocked.
     * - Falls back to Gilded Rift Teleport if completely walled off during combat.
     */
    private fun navigateToward(
        mLoc: Location,
        goalLoc: Location,
        speed: Double,
        swimVelocityY: Double?,
        allowTeleportRescue: Boolean,
        targetEntity: LivingEntity
    ) {
        if (!lastPosX.isNaN()) {
            val movedSq = (mLoc.x - lastPosX) * (mLoc.x - lastPosX) + (mLoc.z - lastPosZ) * (mLoc.z - lastPosZ)
            if (movedSq < 0.0025) {
                stuckTicks++
            } else {
                stuckTicks = 0
            }
        }
        lastPosX = mLoc.x
        lastPosZ = mLoc.z

        if (allowTeleportRescue && stuckTicks >= 100 && !isTeleporting) {
            val now = System.currentTimeMillis()
            if ((now - lastTeleportMillis) >= config.teleportCooldownMillis) {
                stuckTicks = 0
                waypoints.clear()
                lastTeleportMillis = now
                triggerTravellerTeleport(targetEntity)
                return
            }
        }

        val goalBx = goalLoc.blockX
        val goalBy = goalLoc.blockY
        val goalBz = goalLoc.blockZ
        val goalMoved = abs(goalBx - lastPathGoalX) + abs(goalBy - lastPathGoalY) + abs(goalBz - lastPathGoalZ) >= 3

        val directDx = goalLoc.x - mLoc.x
        val directDz = goalLoc.z - mLoc.z
        val directDistSq = directDx * directDx + directDz * directDz
        if (directDistSq < 1e-4) return

        val invDirect = 1.0 / sqrt(directDistSq)
        val unitDirectX = directDx * invDirect
        val unitDirectZ = directDz * invDirect

        val directBlocked = isTallObstacleAhead(mLoc, unitDirectX, unitDirectZ)
        val needsPath = directBlocked || stuckTicks >= 6 || waypoints.isNotEmpty()

        if (needsPath && (waypoints.isEmpty() || (pathRecalcCooldownTicks <= 0 && (goalMoved || stuckTicks >= 8)))) {
            pathRecalcCooldownTicks = 15
            lastPathGoalX = goalBx
            lastPathGoalY = goalBy
            lastPathGoalZ = goalBz
            recomputeBlockPath(mLoc, goalLoc)
        }

        while (waypoints.isNotEmpty()) {
            val wp = waypoints.peekFirst()
            val wdx = wp.x - mLoc.x
            val wdz = wp.z - mLoc.z
            if ((wdx * wdx + wdz * wdz) <= 0.72 && abs(wp.y - mLoc.y) <= 1.5) {
                waypoints.pollFirst()
            } else {
                break
            }
        }

        val nextWaypoint = waypoints.peekFirst()
        if (nextWaypoint != null) {
            val wdx = nextWaypoint.x - mLoc.x
            val wdz = nextWaypoint.z - mLoc.z
            val wDistSq = wdx * wdx + wdz * wdz
            if (wDistSq > 1e-4) {
                val invW = 1.0 / sqrt(wDistSq)
                val shouldJump = nextWaypoint.y > mLoc.y + 0.35
                stepWithJumpCheck(mLoc, wdx * invW, wdz * invW, speed, forceJump = shouldJump, swimVelocityY = swimVelocityY)
                return
            }
        }

        val shouldJumpDirect = goalLoc.y > mLoc.y + 0.5 && directDistSq <= 16.0
        stepWithJumpCheck(mLoc, unitDirectX, unitDirectZ, speed, forceJump = shouldJumpDirect, swimVelocityY = swimVelocityY)
    }

    private fun stepWithJumpCheck(
        currentLoc: Location,
        dirX: Double,
        dirZ: Double,
        speed: Double,
        forceJump: Boolean,
        swimVelocityY: Double?
    ) {
        val yVel = if (swimVelocityY != null) {
            swimVelocityY
        } else {
            val grounded = isGroundedAt(currentLoc)
            val obstacleJump = grounded && canJumpOverBlockAhead(currentLoc, dirX, dirZ)
            if (grounded && jumpCooldownTicks <= 0 && (forceJump || obstacleJump)) {
                jumpCooldownTicks = 8
                0.50
            } else {
                entity.velocity.y
            }
        }

        val effectiveSpeed = if (swimVelocityY != null) speed * 0.85 else speed
        entity.velocity = Vector(dirX * effectiveSpeed, yVel, dirZ * effectiveSpeed)
    }

    private fun canJumpOverBlockAhead(loc: Location, dirX: Double, dirZ: Double): Boolean {
        val baseY = floor(loc.y).toInt()
        val maxY = world.maxHeight - 2
        if (baseY < world.minHeight || baseY >= maxY) return false

        for (probeDist in doubleArrayOf(0.55, 1.05)) {
            val bx = floor(loc.x + dirX * probeDist).toInt()
            val bz = floor(loc.z + dirZ * probeDist).toInt()
            if (bx == loc.blockX && bz == loc.blockZ) continue
            if (!world.isChunkLoaded(bx shr 4, bz shr 4)) continue

            val feetBlock = world.getBlockAt(bx, baseY, bz)
            if (!feetBlock.isPassable && !feetBlock.isLiquid) {
                val above1 = world.getBlockAt(bx, baseY + 1, bz)
                val above2 = world.getBlockAt(bx, baseY + 2, bz)
                if (above1.isPassable && above2.isPassable) {
                    return true
                }
            }
        }
        return false
    }

    private fun isTallObstacleAhead(loc: Location, dirX: Double, dirZ: Double): Boolean {
        val baseY = floor(loc.y).toInt()
        val maxY = world.maxHeight - 2
        if (baseY < world.minHeight || baseY >= maxY) return false

        for (probeDist in doubleArrayOf(0.7, 1.35)) {
            val bx = floor(loc.x + dirX * probeDist).toInt()
            val bz = floor(loc.z + dirZ * probeDist).toInt()
            if (bx == loc.blockX && bz == loc.blockZ) continue
            if (!world.isChunkLoaded(bx shr 4, bz shr 4)) return true

            val b0 = world.getBlockAt(bx, baseY, bz)
            val b1 = world.getBlockAt(bx, baseY + 1, bz)
            val b2 = world.getBlockAt(bx, baseY + 2, bz)
            if (!b1.isPassable && !b1.isLiquid) return true
            if (!b0.isPassable && !b0.isLiquid && !b2.isPassable) return true
        }
        return false
    }

    private fun packPos(x: Int, y: Int, z: Int): Long =
        ((x.toLong() and 0x3FFFFFFL) shl 38) or ((z.toLong() and 0x3FFFFFFL) shl 12) or (y.toLong() and 0xFFFL)

    private fun unpackX(packed: Long): Int = (packed shr 38).toInt()
    private fun unpackZ(packed: Long): Int = ((packed shl 26) shr 38).toInt()
    private fun unpackY(packed: Long): Int = ((packed shl 52) shr 52).toInt()

    private class PathNode(val key: Long, val fScore: Double) : Comparable<PathNode> {
        override fun compareTo(other: PathNode): Int = fScore.compareTo(other.fScore)
    }

    private fun pathHeuristic(x: Int, y: Int, z: Int, gx: Int, gy: Int, gz: Int): Double {
        val dx = abs(gx - x)
        val dz = abs(gz - z)
        val dy = abs(gy - y)
        return max(dx, dz) + 0.414 * min(dx, dz) + dy * 0.6
    }

    private val neighbors = arrayOf(
        intArrayOf(1, 0), intArrayOf(-1, 0), intArrayOf(0, 1), intArrayOf(0, -1),
        intArrayOf(1, 1), intArrayOf(1, -1), intArrayOf(-1, 1), intArrayOf(-1, -1)
    )

    /**
     * Lightweight bit-packed 3D terrain A* pathfinder reusing pre-allocated collections.
     */
    private fun recomputeBlockPath(startLoc: Location, goalLoc: Location) {
        waypoints.clear()
        openSet.clear()
        closedSet.clear()
        gScore.clear()
        cameFrom.clear()
        pathTraceBuffer.clear()

        val sx = floor(startLoc.x).toInt()
        val sy = floor(startLoc.y).toInt()
        val sz = floor(startLoc.z).toInt()
        val gx = floor(goalLoc.x).toInt()
        val gy = floor(goalLoc.y).toInt()
        val gz = floor(goalLoc.z).toInt()

        val startKey = packPos(sx, sy, sz)
        val startH = pathHeuristic(sx, sy, sz, gx, gy, gz)
        gScore[startKey] = 0.0
        openSet.add(PathNode(startKey, startH))

        var bestKey = startKey
        var bestH = startH
        var expansions = 0
        val maxExpansions = 220

        while (openSet.isNotEmpty() && expansions < maxExpansions) {
            val current = openSet.poll()
            val curKey = current.key
            if (!closedSet.add(curKey)) continue
            expansions++

            val cx = unpackX(curKey)
            val cy = unpackY(curKey)
            val cz = unpackZ(curKey)

            val curH = pathHeuristic(cx, cy, cz, gx, gy, gz)
            if (curH < bestH) {
                bestH = curH
                bestKey = curKey
            }
            if (abs(cx - gx) <= 1 && abs(cz - gz) <= 1 && abs(cy - gy) <= 2) {
                bestKey = curKey
                break
            }

            val curG = gScore[curKey] ?: continue

            for (offset in neighbors) {
                val dx = offset[0]
                val dz = offset[1]
                val nx = cx + dx
                val nz = cz + dz

                if (dx != 0 && dz != 0) {
                    if (!isColumnPassableAt(cx + dx, cy, cz) || !isColumnPassableAt(cx, cy, cz + dz)) {
                        continue
                    }
                }

                val ny = findStepY(nx, cy, nz) ?: continue
                if (ny > cy) {
                    if (!world.isChunkLoaded(cx shr 4, cz shr 4)) continue
                    val headRoomY = (cy + 2).coerceAtMost(world.maxHeight - 1)
                    if (!world.getBlockAt(cx, headRoomY, cz).isPassable) continue
                }

                val nextKey = packPos(nx, ny, nz)
                if (nextKey in closedSet) continue

                val stepCost = (if (dx != 0 && dz != 0) 1.414 else 1.0) +
                        (if (ny > cy) 0.45 else 0.0) +
                        (if (isWaterBlock(nx, ny, nz)) 0.8 else 0.0)
                val tentativeG = curG + stepCost

                if (tentativeG < (gScore[nextKey] ?: Double.MAX_VALUE)) {
                    cameFrom[nextKey] = curKey
                    gScore[nextKey] = tentativeG
                    openSet.add(PathNode(nextKey, tentativeG + pathHeuristic(nx, ny, nz, gx, gy, gz)))
                }
            }
        }

        if (bestKey == startKey) return

        var trace = bestKey
        while (trace != startKey) {
            pathTraceBuffer.add(Location(world, unpackX(trace) + 0.5, unpackY(trace).toDouble(), unpackZ(trace) + 0.5))
            trace = cameFrom[trace] ?: break
        }
        for (i in pathTraceBuffer.size - 1 downTo 0) {
            waypoints.addLast(pathTraceBuffer[i])
        }
        pathTraceBuffer.clear()
    }

    private fun isColumnPassableAt(x: Int, y: Int, z: Int): Boolean {
        if (!world.isChunkLoaded(x shr 4, z shr 4)) return false
        if (y < world.minHeight || y + 1 >= world.maxHeight) return false
        return world.getBlockAt(x, y, z).isPassable && world.getBlockAt(x, y + 1, z).isPassable
    }

    private fun findStepY(x: Int, fromY: Int, z: Int): Int? {
        if (!world.isChunkLoaded(x shr 4, z shr 4)) return null
        val minY = world.minHeight + 1
        val maxY = world.maxHeight - 2

        for (dy in intArrayOf(0, 1, -1, -2, -3)) {
            val y = fromY + dy
            if (y < minY || y > maxY) continue

            val feet = world.getBlockAt(x, y, z)
            val head = world.getBlockAt(x, y + 1, z)
            if (!feet.isPassable || !head.isPassable) continue
            if (feet.type == Material.CACTUS || feet.type == Material.SWEET_BERRY_BUSH) continue

            val ground = world.getBlockAt(x, y - 1, z)
            val solidGround = !ground.isPassable && !ground.isLiquid
            val swimmableSurface = (feet.type == Material.WATER || feet.type == Material.BUBBLE_COLUMN) && head.type.isAir
            if (solidGround || swimmableSurface) {
                return y
            }
        }
        return null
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
            entity.getLocation(scratchEntityLoc)
            target.getLocation(scratchTargetLoc)
            faceTarget(scratchEntityLoc, scratchTargetLoc.x, scratchTargetLoc.y + target.eyeHeight, scratchTargetLoc.z)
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

        hunted.getLocation(scratchPlayerLoc)
        entity.getLocation(scratchEntityLoc)
        if (!isTeleporting && scratchPlayerLoc.distanceSquared(scratchEntityLoc) > config.maxCombatDistanceSquared) {
            return true
        }

        // Only vanish at daytime if unprovoked; once in combat with the player, fight to the end!
        val aliveMillis = System.currentTimeMillis() - spawnTimestampMillis
        if (!isProvoked && aliveMillis > 60_000L && plugin.travellerManager.isDaytime()) {
            return true
        }

        return false
    }

    private fun tickCircularAmbientParticles() {
        orbitAngle = (orbitAngle + 0.14) % (2.0 * PI)
        entity.getLocation(scratchEntityLoc)
        val bx = scratchEntityLoc.x
        val by = scratchEntityLoc.y
        val bz = scratchEntityLoc.z
        scratchLoc.world = world

        val groundRadius = 1.65
        val groundY = by + 0.15
        for (i in 0 until 12) {
            val theta = orbitAngle + (i * PI / 6.0)
            scratchLoc.set(bx + cos(theta) * groundRadius, groundY, bz + sin(theta) * groundRadius)
            val transition = if (i % 2 == 0) gildedTransition else crimsonTransition
            world.spawnParticle(Particle.DUST_COLOR_TRANSITION, scratchLoc, 1, 0.0, 0.0, 0.0, 0.0, transition)
        }
        for (node in 0..1) {
            val nodeAngle = orbitAngle + (node * PI)
            scratchLoc.set(bx + cos(nodeAngle) * groundRadius, groundY + 0.05, bz + sin(nodeAngle) * groundRadius)
            world.spawnParticle(Particle.SOUL_FIRE_FLAME, scratchLoc, 1, 0.02, 0.02, 0.02, 0.0)
        }

        val midRadius = 1.1
        val midY = by + 1.15 + sin(orbitAngle * 2.0) * 0.35
        for (i in 0 until 8) {
            val theta = -orbitAngle * 1.5 + (i * PI / 4.0)
            scratchLoc.set(bx + cos(theta) * midRadius, midY, bz + sin(theta) * midRadius)
            world.spawnParticle(Particle.DUST_COLOR_TRANSITION, scratchLoc, 1, 0.0, 0.0, 0.0, 0.0, gildedTransition)
        }

        val haloRadius = 0.55
        val haloY = by + 2.35
        for (i in 0 until 6) {
            val theta = (orbitAngle * 2.0) + (i * PI / 3.0)
            scratchLoc.set(bx + cos(theta) * haloRadius, haloY, bz + sin(theta) * haloRadius)
            world.spawnParticle(Particle.DUST_COLOR_TRANSITION, scratchLoc, 1, 0.0, 0.0, 0.0, 0.0, crimsonTransition)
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
        waypoints.clear()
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
                stuckTicks = 0
                waypoints.clear()
                world.playSound(dest, Sound.ENTITY_ENDERMAN_TELEPORT, SoundCategory.HOSTILE, 2.0f, 0.7f)
                world.playSound(dest, Sound.ENTITY_SHULKER_TELEPORT, SoundCategory.HOSTILE, 1.8f, 0.6f)
                world.playSound(dest, Sound.ITEM_TRIDENT_RIPTIDE_3, SoundCategory.HOSTILE, 1.5f, 1.6f)

                if (currentTarget != null) {
                    currentCombatTarget = currentTarget
                    entity.getLocation(scratchEntityLoc)
                    currentTarget.getLocation(scratchTargetLoc)
                    faceTarget(scratchEntityLoc, scratchTargetLoc.x, scratchTargetLoc.y + currentTarget.eyeHeight, scratchTargetLoc.z)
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

                entity.getLocation(scratchEntityLoc)
                val newYaw = scratchEntityLoc.yaw + 60f
                entity.setRotation(newYaw, scratchEntityLoc.pitch)
                broadcastHeadRotationNearby(scratchEntityLoc, newYaw, scratchEntityLoc.pitch)
                if (spinTick % 2 == 0) {
                    entity.swingMainHand()
                }
                if (spinTick == 1 || spinTick == 6) {
                    scratchEntityLoc.y += 1.0
                    world.spawnParticle(Particle.CLOUD, scratchEntityLoc, 7, 0.9, 0.9, 0.9, 0.0)
                    world.spawnParticle(Particle.DUST_COLOR_TRANSITION, scratchEntityLoc, 15, 0.9, 0.5, 0.9, 0.0, gildedTransition)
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

                scratchLoc.world = world
                for (i in 0 until 8) {
                    val angle = 2.0 * PI * i / 8.0
                    scratchLoc.set(center.x + cos(angle) * 2.2, center.y, center.z + sin(angle) * 2.2)
                    world.spawnParticle(Particle.SWEEP_ATTACK, scratchLoc, 3, 0.3, 0.1, 0.3, 0.0)
                    world.spawnParticle(Particle.DUST_COLOR_TRANSITION, scratchLoc, 10, 0.3, 0.2, 0.3, 0.0, riftTransition)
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
        val skullId = skull.uniqueId
        activeSkullIds.add(skullId)

        var ticks = 0
        var homingTask: BukkitTask? = null
        homingTask = runTimer(1L, 1L) {
            ticks++
            skull.getLocation(scratchLoc)
            if (isCleanedUp || !skull.isValid || skull.isDead || !target.isValid || target.isDead ||
                ticks > 80 || scratchLoc.distanceSquared(spawnLoc) > 1600.0
            ) {
                if (skull.isValid) {
                    detonateHomingSkull(scratchLoc)
                    skull.remove()
                }
                activeSkullIds.remove(skullId)
                cancelTask(homingTask)
                return@runTimer
            }

            target.getLocation(scratchTargetLoc)
            val dx = scratchTargetLoc.x - scratchLoc.x
            val dy = (scratchTargetLoc.y + 1.1) - scratchLoc.y
            val dz = scratchTargetLoc.z - scratchLoc.z
            val desiredLenSq = dx * dx + dy * dy + dz * dz
            if (desiredLenSq > 1e-4) {
                val invLen = 1.0 / sqrt(desiredLenSq)
                val desiredDir = Vector(dx * invLen, dy * invLen, dz * invLen)
                val currentVel = skull.velocity
                val currentDir = if (currentVel.lengthSquared() > 1e-4) currentVel.normalize() else desiredDir
                val steered = currentDir.multiply(0.65).add(desiredDir.multiply(0.35)).normalize()
                skull.velocity = steered.multiply(0.9)
            }

            world.spawnParticle(Particle.DUST_COLOR_TRANSITION, scratchLoc, 4, 0.15, 0.15, 0.15, 0.0, riftTransition)
            world.spawnParticle(Particle.SOUL_FIRE_FLAME, scratchLoc, 3, 0.15, 0.15, 0.15, 0.02)
            world.spawnParticle(Particle.SMOKE, scratchLoc, 2, 0.1, 0.1, 0.1, 0.01)

            val chunkLoaded = world.isChunkLoaded(scratchLoc.blockX shr 4, scratchLoc.blockZ shr 4)
            val hitBlock = !chunkLoaded || !scratchLoc.block.isPassable
            val hitPlayer = world.players.any {
                if (it.isDead) return@any false
                it.getLocation(scratchPlayerLoc)
                scratchPlayerLoc.distanceSquared(scratchLoc) <= 2.25
            }
            val hitEntity = hitPlayer ||
                    (target !is Player && desiredLenSq <= 2.25) ||
                    (ticks % 2 == 0 && scratchLoc.getNearbyLivingEntities(1.5).any { it != entity })

            if (hitEntity || hitBlock) {
                detonateHomingSkull(scratchLoc)
                skull.remove()
                activeSkullIds.remove(skullId)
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
        waypoints.clear()
        openSet.clear()
        closedSet.clear()
        gScore.clear()
        cameFrom.clear()
        pathTraceBuffer.clear()
        cancelAllTasks()
        plugin.bossBarManager.unregisterById(travellerId)
        travellerTeam?.unregister()
        travellerTeam = null

        for (skullId in activeSkullIds) {
            Bukkit.getEntity(skullId)?.remove()
        }
        activeSkullIds.clear()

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
        entity.getLocation(scratchEntityLoc)
        val followSq = config.followRange * config.followRange
        var nearest: Player? = null
        var bestDistSq = followSq

        for (p in world.players) {
            if (p.isDead || (p.gameMode != GameMode.SURVIVAL && p.gameMode != GameMode.ADVENTURE)) continue
            p.getLocation(scratchPlayerLoc)
            val dSq = scratchPlayerLoc.distanceSquared(scratchEntityLoc)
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

    private fun faceTarget(eLoc: Location, tx: Double, ty: Double, tz: Double) {
        val dx = tx - eLoc.x
        val dy = ty - (eLoc.y + 1.62)
        val dz = tz - eLoc.z
        val horizSq = dx * dx + dz * dz
        if (horizSq + dy * dy < 1e-4) return

        val yaw = Math.toDegrees(atan2(-dx, dz)).toFloat()
        val pitch = Math.toDegrees(-atan2(dy, sqrt(horizSq))).toFloat().coerceIn(-45f, 45f)
        entity.setRotation(yaw, pitch)

        if (lastSentHeadYaw.isNaN() || abs(yaw - lastSentHeadYaw) >= 0.5f || abs(pitch - lastSentHeadPitch) >= 0.5f) {
            lastSentHeadYaw = yaw
            lastSentHeadPitch = pitch
            broadcastHeadRotationNearby(eLoc, yaw, pitch)
        }
    }

    private fun broadcastHeadRotationNearby(eLoc: Location, yaw: Float, pitch: Float) {
        scratchViewers.clear()
        for (p in world.players) {
            p.getLocation(scratchPlayerLoc)
            if (scratchPlayerLoc.distanceSquared(eLoc) <= 4096.0) {
                scratchViewers.add(p)
            }
        }
        if (scratchViewers.isNotEmpty()) {
            HerobrinePacketController.broadcastHeadRotation(entity.entityId, scratchViewers, yaw, pitch)
        }
    }

    private fun spawnParticleSphere(center: Location, radius: Double, points: Int) {
        val goldenAngle = PI * (3.0 - sqrt(5.0))
        scratchLoc.world = world
        val cx = center.x
        val cy = center.y
        val cz = center.z
        for (i in 0 until points) {
            val y = 1.0 - (i / (points - 1).toDouble()) * 2.0
            val r = sqrt(1.0 - y * y)
            val theta = goldenAngle * i
            scratchLoc.set(cx + cos(theta) * r * radius, cy + y * radius, cz + sin(theta) * r * radius)
            world.spawnParticle(Particle.DUST_COLOR_TRANSITION, scratchLoc, 1, 0.0, 0.0, 0.0, 0.0, riftTransition)
        }
    }

    private fun findTeleportSpotAround(targetLoc: Location, spreadRadius: Double): Location {
        val minY = world.minHeight + 1
        val maxY = world.maxHeight - 2

        repeat(12) {
            val angle = Random.nextDouble(0.0, 2.0 * PI)
            val r = Random.nextDouble(2.0, spreadRadius)
            val bx = floor(targetLoc.x + cos(angle) * r).toInt()
            val bz = floor(targetLoc.z + sin(angle) * r).toInt()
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