package project.kompass.travellersTales.boss.herobrine

import io.papermc.paper.datacomponent.item.ResolvableProfile
import net.kyori.adventure.key.Key
import org.bukkit.*
import org.bukkit.attribute.Attribute
import org.bukkit.damage.DamageSource
import org.bukkit.damage.DamageType
import org.bukkit.enchantments.Enchantment
import org.bukkit.entity.AbstractArrow
import org.bukkit.entity.Arrow
import org.bukkit.entity.LivingEntity
import org.bukkit.entity.Mannequin
import org.bukkit.event.entity.CreatureSpawnEvent
import org.bukkit.inventory.ItemStack
import org.bukkit.persistence.PersistentDataType
import org.bukkit.profile.PlayerTextures
import org.bukkit.util.Vector
import project.kompass.travellersTales.registry.MobKeys
import java.util.UUID
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.floor
import kotlin.math.sqrt

class SteveMinionController(
    var mannequin: Mannequin,
    val isArcher: Boolean,
    val phaseTier: Int // 1 = Iron, 2 = Diamond, 3 = Netherite + Piercing Crossbow
) {
    val steveId: UUID = mannequin.uniqueId
    private var attackCooldownTicks: Int = if (isArcher) 32 else 16
    var stunnedUntilTick: Int = 0
        private set

    private var lastSentYaw: Float = Float.NaN
    private var lastSentPitch: Float = Float.NaN

    // Reusable scratch locations to avoid per-tick allocations across up to 20 Steves
    private val scratchMobLoc = Location(null, 0.0, 0.0, 0.0)
    private val scratchTargetLoc = Location(null, 0.0, 0.0, 0.0)
    private val scratchViewerLoc = Location(null, 0.0, 0.0, 0.0)

    fun isStunned(): Boolean = Bukkit.getCurrentTick() < stunnedUntilTick

    fun stun(ticks: Int) {
        stunnedUntilTick = Bukkit.getCurrentTick() + ticks
        if (mannequin.isValid) {
            mannequin.velocity = Vector(0.0, mannequin.velocity.y.coerceAtMost(0.0), 0.0)
        }
    }

    fun ensureLiveMannequin(): Boolean {
        if (mannequin.isValid) return true
        val live = Bukkit.getEntity(steveId) as? Mannequin
        if (live != null && live.isValid) {
            mannequin = live
            return true
        }
        return false
    }

    fun tick(target: LivingEntity) {
        if (!ensureLiveMannequin() || mannequin.isDead) return
        if (isStunned()) {
            if (Bukkit.getCurrentTick() % 3 == 0) {
                mannequin.getLocation(scratchMobLoc)
                scratchMobLoc.y += 1.9
                mannequin.world.spawnParticle(Particle.CRIT, scratchMobLoc, 2, 0.25, 0.1, 0.25, 0.02)
            }
            return
        }

        if (attackCooldownTicks > 0) attackCooldownTicks--

        val world = mannequin.world
        mannequin.getLocation(scratchMobLoc)
        target.getLocation(scratchTargetLoc)

        val dx = scratchTargetLoc.x - scratchMobLoc.x
        val dyEye = (scratchTargetLoc.y + target.eyeHeight) - (scratchMobLoc.y + 1.62)
        val dz = scratchTargetLoc.z - scratchMobLoc.z
        val distSq = dx * dx + dz * dz

        if (distSq + dyEye * dyEye > 1e-4) {
            val yaw = Math.toDegrees(atan2(-dx, dz)).toFloat()
            val pitch = Math.toDegrees(-atan2(dyEye, sqrt(distSq))).toFloat().coerceIn(-45f, 45f)
            mannequin.setRotation(yaw, pitch)

            if (lastSentYaw.isNaN() || abs(yaw - lastSentYaw) >= 1.0f || abs(pitch - lastSentPitch) >= 1.0f) {
                lastSentYaw = yaw
                lastSentPitch = pitch
                HerobrinePacketController.broadcastHeadRotationNearby(
                    mannequin.entityId,
                    world,
                    scratchMobLoc.x,
                    scratchMobLoc.y,
                    scratchMobLoc.z,
                    4096.0,
                    yaw,
                    pitch,
                    scratchViewerLoc
                )
            }
        }

        if (!isArcher) {
            // Melee Sword Steve
            if (distSq > 5.0) {
                val invDist = 1.0 / sqrt(distSq)
                val normX = dx * invDist
                val normZ = dz * invDist
                val aheadBx = floor(scratchMobLoc.x + normX).toInt()
                val aheadBy = scratchMobLoc.blockY
                val aheadBz = floor(scratchMobLoc.z + normZ).toInt()
                val jumpY = if (mannequin.isOnGround &&
                    world.isChunkLoaded(aheadBx shr 4, aheadBz shr 4) &&
                    world.getBlockAt(aheadBx, aheadBy, aheadBz).type.isSolid &&
                    world.getBlockAt(aheadBx, (aheadBy + 1).coerceAtMost(world.maxHeight - 1), aheadBz).isPassable
                ) {
                    0.42
                } else {
                    mannequin.velocity.y
                }
                mannequin.velocity = Vector(normX * 0.31, jumpY, normZ * 0.31)
            }
            if (distSq <= 8.5 && abs(scratchTargetLoc.y - scratchMobLoc.y) <= 2.5 && attackCooldownTicks <= 0) {
                attackCooldownTicks = 18
                mannequin.swingMainHand()
                val source = DamageSource.builder(DamageType.MOB_ATTACK)
                    .withCausingEntity(mannequin)
                    .withDirectEntity(mannequin)
                    .build()
                val meleeDmg = when (phaseTier) {
                    3 -> 12.0
                    2 -> 9.5
                    else -> 7.0
                }
                target.damage(meleeDmg, source)
            }
        } else {
            // Ranged Bow / Crossbow Steve
            if (distSq > 324.0) {
                val invDist = 1.0 / sqrt(distSq)
                mannequin.velocity = Vector(dx * invDist * 0.26, mannequin.velocity.y, dz * invDist * 0.26)
            } else if (distSq < 64.0 && distSq > 1e-4) {
                val invDist = -1.0 / sqrt(distSq)
                mannequin.velocity = Vector(dx * invDist * 0.24, mannequin.velocity.y, dz * invDist * 0.24)
            }

            if (distSq <= 900.0 && attackCooldownTicks <= 0) {
                attackCooldownTicks = if (phaseTier >= 3) 28 else 45
                mannequin.swingMainHand()
                val eye = scratchMobLoc.clone().add(0.0, 1.6, 0.0)
                val arrowDir = target.eyeLocation.toVector().subtract(eye.toVector()).normalize()
                val shootSound = if (phaseTier >= 3) Sound.ITEM_CROSSBOW_SHOOT else Sound.ENTITY_SKELETON_SHOOT
                world.playSound(eye, shootSound, SoundCategory.HOSTILE, 1.4f, 1.0f)

                world.spawn(eye.add(arrowDir), Arrow::class.java, CreatureSpawnEvent.SpawnReason.CUSTOM) { arrow ->
                    arrow.shooter = mannequin
                    arrow.velocity = arrowDir.multiply(1.75)
                    arrow.damage = when (phaseTier) {
                        3 -> 8.0
                        2 -> 6.5
                        else -> 5.0
                    }
                    if (phaseTier >= 3) {
                        arrow.pierceLevel = 4
                    }
                    arrow.pickupStatus = AbstractArrow.PickupStatus.DISALLOWED
                }
            }
        }
    }

    companion object {
        @Suppress("UnstableApiUsage")
        fun spawnSteve(location: Location, isArcher: Boolean, phaseTier: Int = 1): SteveMinionController {
            val world = location.world
            val steveProfile = ResolvableProfile.resolvableProfile()
                .skinPatch { patch ->
                    patch.body(Key.key("minecraft", "entity/player/wide/steve"))
                    patch.model(PlayerTextures.SkinModel.CLASSIC)
                }
                .build()

            val mannequin = world.spawn(location, Mannequin::class.java, CreatureSpawnEvent.SpawnReason.CUSTOM) { m ->
                m.persistentDataContainer.set(MobKeys.HEROBRINE_MINION, PersistentDataType.BYTE, 1)
                m.profile = steveProfile

                m.customName(null)
                m.isCustomNameVisible = false
                m.description = null
                m.isImmovable = false
                m.setGravity(true)

                m.getAttribute(Attribute.MAX_HEALTH)?.baseValue = 35.0
                m.health = 35.0

                m.getAttribute(Attribute.ARMOR)?.baseValue = if (phaseTier >= 2) 20.0 else 15.0
                m.getAttribute(Attribute.ARMOR_TOUGHNESS)?.baseValue = when (phaseTier) {
                    3 -> 12.0
                    2 -> 8.0
                    else -> 0.0
                }
                if (phaseTier >= 3) {
                    m.getAttribute(Attribute.KNOCKBACK_RESISTANCE)?.baseValue = 0.4
                }

                val eq = m.equipment
                val mainWeapon: ItemStack = if (isArcher) {
                    if (phaseTier >= 3) {
                        ItemStack(Material.CROSSBOW).apply {
                            editMeta { meta ->
                                meta.addEnchant(Enchantment.QUICK_CHARGE, 3, true)
                                meta.addEnchant(Enchantment.PIERCING, 4, true)
                            }
                        }
                    } else {
                        ItemStack(Material.BOW)
                    }
                } else {
                    when (phaseTier) {
                        3 -> ItemStack(Material.NETHERITE_SWORD)
                        2 -> ItemStack(Material.DIAMOND_SWORD)
                        else -> ItemStack(Material.IRON_SWORD)
                    }
                }

                eq.setItemInMainHand(mainWeapon)
                eq.setItemInOffHand(ItemStack(Material.SHIELD))
            }
            return SteveMinionController(mannequin, isArcher, phaseTier)
        }
    }
}