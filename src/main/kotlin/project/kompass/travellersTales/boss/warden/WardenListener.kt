package project.kompass.travellersTales.boss.warden

import io.papermc.paper.event.entity.WardenAngerChangeEvent
import org.bukkit.*
import org.bukkit.damage.DamageType
import org.bukkit.entity.*
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.entity.CreatureSpawnEvent
import org.bukkit.event.entity.EntityDamageByEntityEvent
import org.bukkit.event.entity.EntityDamageEvent
import org.bukkit.event.entity.EntityDeathEvent
import org.bukkit.event.player.PlayerJoinEvent
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.event.world.EntitiesUnloadEvent
import org.bukkit.event.world.GenericGameEvent
import org.bukkit.inventory.ItemStack
import project.kompass.travellersTales.TravellersTales
import project.kompass.travellersTales.util.BossKillTracker
import project.kompass.travellersTales.util.ExperienceUtil
import project.kompass.travellersTales.util.mm
import java.util.UUID

class WardenListener(
    private val plugin: TravellersTales,
    private val manager: WardenManager
) : Listener {

    companion object {
        private val SCULK_MATERIALS = setOf(
            Material.SCULK,
            Material.SCULK_VEIN,
            Material.SCULK_CATALYST,
            Material.SCULK_SHRIEKER,
            Material.SCULK_SENSOR,
            Material.CALIBRATED_SCULK_SENSOR
        )
    }

    private val parasiteSpawnCooldowns = HashMap<UUID, Long>()

    @EventHandler(priority = EventPriority.MONITOR)
    fun onPlayerJoin(event: PlayerJoinEvent) {
        manager.syncOfflinePendingRespawn(event.player)
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onPlayerQuit(event: PlayerQuitEvent) {
        val playerId = event.player.uniqueId
        parasiteSpawnCooldowns.remove(playerId)
        manager.handlePlayerQuit(playerId)
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onEntitiesUnload(event: EntitiesUnloadEvent) {
        if (manager.activeFights.isEmpty()) return
        for (entity in event.entities) {
            if (entity is Warden) {
                val fight = manager.getFight(entity) ?: continue
                manager.handleWardenChunkUnloaded(fight)
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onWardenSpawn(event: CreatureSpawnEvent) {
        val entity = event.entity
        if (entity !is Warden || !manager.config.enabled) return

        // Enforce 1-Warden-per-area lock (default 128-block radius)
        if (manager.hasActiveWardenInArea(event.location)) {
            event.isCancelled = true
            return
        }

        if (event.spawnReason != CreatureSpawnEvent.SpawnReason.CUSTOM &&
            event.spawnReason != CreatureSpawnEvent.SpawnReason.SPAWNER_EGG &&
            event.spawnReason != CreatureSpawnEvent.SpawnReason.COMMAND
        ) {
            val gracedPlayer = manager.findGracePeriodPlayerInArea(event.location)
            if (gracedPlayer != null) {
                event.isCancelled = true
                val remainingSec = manager.getRemainingGraceSeconds(gracedPlayer)
                val mins = remainingSec / 60
                val secs = remainingSec % 60
                gracedPlayer.sendActionBar(
                    "<bold><#0047AB>[The Warden]</#0047AB></bold> <aqua>Sculk is dormant (${mins}m ${secs}s grace remaining)</aqua>".mm()
                )
                return
            }
        }

        Bukkit.getScheduler().runTask(plugin, Runnable {
            if (entity.isValid && !entity.isDead) {
                manager.registerWarden(entity, autoAggro = false)
            }
        })
    }

    /**
     * Prevents newly spawned Wardens from jumping straight to ANGRY (>= 80) on a single sound
     * or while still emerging; forces an AGITATED investigation step (65 anger) first.
     */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onWardenAngerChange(event: WardenAngerChangeEvent) {
        if (manager.activeFights.isEmpty()) return
        val warden = event.entity
        val fight = manager.getFight(warden) ?: return
        if (fight.hasEngagedTarget) return

        val pose = warden.pose
        if (pose == Pose.EMERGING || pose == Pose.DIGGING) {
            if (event.newAnger > event.oldAnger) {
                event.isCancelled = true
            }
            return
        }

        if (event.target is Player && event.oldAnger < 40 && event.newAnger >= 80) {
            event.setNewAnger(65)
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onGameEvent(event: GenericGameEvent) {
        val gameEvent = event.event

        if (gameEvent == GameEvent.SHRIEK) {
            if (!manager.hasAnyOnlinePendingRespawn()) return

            val shriekerLoc = event.location
            val world = shriekerLoc.world ?: return
            val triggeringPlayer = (event.entity as? Player) ?: run {
                var nearest: Player? = null
                var bestDistSq = 256.0 // 16^2
                for (p in world.players) {
                    if (p.isDead || (p.gameMode != GameMode.SURVIVAL && p.gameMode != GameMode.ADVENTURE)) continue
                    val dSq = p.location.distanceSquared(shriekerLoc)
                    if (dSq <= bestDistSq) {
                        bestDistSq = dSq
                        nearest = p
                    }
                }
                nearest
            } ?: return

            if (manager.hasPendingWardenRespawn(triggeringPlayer)) {
                Bukkit.getScheduler().runTask(plugin, Runnable {
                    manager.spawnPendingWardenFromShrieker(shriekerLoc, triggeringPlayer)
                })
            }
            return
        }

        if (gameEvent != GameEvent.STEP && gameEvent != GameEvent.HIT_GROUND) return
        if (manager.activeFights.isEmpty()) return

        val player = event.entity as? Player ?: return
        if (player.gameMode != GameMode.SURVIVAL && player.gameMode != GameMode.ADVENTURE) return
        if (player.isSneaking) return

        val isSprintingStep = (gameEvent == GameEvent.STEP && player.isSprinting)
        val isJumpingLand = (gameEvent == GameEvent.HIT_GROUND)
        if (!isSprintingStep && !isJumpingLand) return

        val now = System.currentTimeMillis()
        val lastSpawn = parasiteSpawnCooldowns[player.uniqueId]
        if (lastSpawn != null && now - lastSpawn < 1500L) return

        val fight = manager.findNearestPhase2Fight(player.location, 64.0) ?: return
        if (!isTouchingSculk(player.location)) return

        parasiteSpawnCooldowns[player.uniqueId] = now
        fight.spawnSculkParasites(player.location)
    }

    private fun isTouchingSculk(loc: Location): Boolean {
        val world = loc.world ?: return false
        val bx = loc.blockX
        val by = loc.blockY
        val bz = loc.blockZ
        if (!world.isChunkLoaded(bx shr 4, bz shr 4)) return false

        val minY = world.minHeight
        val maxY = world.maxHeight - 1
        val clampedY = by.coerceIn(minY, maxY)

        if (world.getBlockAt(bx, clampedY, bz).type in SCULK_MATERIALS) return true
        val belowY = (loc.y - 0.25).toInt().coerceIn(minY, maxY)
        if (world.getBlockAt(bx, belowY, bz).type in SCULK_MATERIALS) return true

        for (dx in -1..1) {
            val cx = bx + dx
            for (dz in -1..1) {
                val cz = bz + dz
                if (!world.isChunkLoaded(cx shr 4, cz shr 4)) continue
                if (world.getBlockAt(cx, belowY, cz).type in SCULK_MATERIALS ||
                    world.getBlockAt(cx, clampedY, cz).type in SCULK_MATERIALS
                ) {
                    return true
                }
            }
        }
        return false
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onWardenCombat(event: EntityDamageByEntityEvent) {
        if (manager.activeFights.isEmpty()) return

        val damagedWarden = event.entity as? Warden
        if (damagedWarden != null) {
            val fight = manager.getFight(damagedWarden) ?: return
            fight.warden = damagedWarden

            if (fight.isTransitionInvulnerable || fight.isDying) {
                event.isCancelled = true
                return
            }

            val damager = event.damager
            val attackingPlayer = (damager as? Player) ?: ((damager as? Projectile)?.shooter as? Player)
            if (attackingPlayer != null) {
                fight.markTargetEngaged()
            }
            fight.lastCombatTimestamp = System.currentTimeMillis()

            if (fight.parryWindow) {
                val isCritArrow = damager is AbstractArrow && damager.isCritical
                val isCritMelee = damager is Player && event.isCritical

                if (isCritArrow || isCritMelee) {
                    event.damage = 0.0
                    fight.triggerParryCounter(attackingPlayer)
                    if (damager is AbstractArrow) damager.remove()
                    return
                }
            }

            if (damager is AbstractArrow) {
                event.isCancelled = true
                damagedWarden.world.playSound(
                    damagedWarden.location,
                    Sound.ITEM_SHIELD_BLOCK,
                    SoundCategory.HOSTILE,
                    1.5f,
                    0.6f
                )
                return
            }
        }

        val attackingWarden = event.damager as? Warden
        if (attackingWarden != null) {
            val fight = manager.getFight(attackingWarden) ?: return
            fight.warden = attackingWarden
            if (fight.isDying) {
                event.isCancelled = true
                return
            }
            if (event.entity is Player) {
                fight.markTargetEngaged()
            }
            fight.lastCombatTimestamp = System.currentTimeMillis()

            if (event.damageSource.damageType == DamageType.SONIC_BOOM && !fight.isFiringExtendedBoom) {
                val targetLoc = (event.entity as? LivingEntity)?.eyeLocation ?: event.entity.location
                fight.fireExtendedSonicBoomRay(targetLoc, includePrimaryTargetDamage = false)
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onWardenGeneralDamage(event: EntityDamageEvent) {
        if (manager.activeFights.isEmpty()) return
        val warden = event.entity as? Warden ?: return
        val fight = manager.getFight(warden) ?: return
        fight.warden = warden

        if (fight.isTransitionInvulnerable || fight.isDying) {
            event.isCancelled = true
            return
        }

        val byEntity = event as? EntityDamageByEntityEvent
        val damager = byEntity?.damager
        val attackingPlayer = (damager as? Player) ?: ((damager as? Projectile)?.shooter as? Player)
        if (attackingPlayer != null) {
            fight.markTargetEngaged()
        }

        if (warden.health - event.finalDamage <= 0.0) {
            event.damage = 0.0
            fight.triggerFinalBreathDeath(attackingPlayer ?: warden.killer)
            return
        }

        if (fight.currentPhase < 3) {
            Bukkit.getScheduler().runTask(plugin, Runnable {
                if (warden.isValid && !warden.isDead && !fight.isDying) {
                    fight.checkPhaseTransitions()
                }
            })
        }
    }

    @EventHandler(priority = EventPriority.NORMAL)
    fun onWardenDeath(event: EntityDeathEvent) {
        if (manager.activeFights.isEmpty()) return
        val warden = event.entity as? Warden ?: return
        val fight = manager.getFight(warden) ?: return

        manager.unregisterWarden(warden.uniqueId)

        if (!fight.isDying) {
            val participants = HashSet<Player>()
            warden.killer?.let { participants.add(it) }
            fight.summonerId?.let { id -> Bukkit.getPlayer(id)?.let { participants.add(it) } }
            val wLoc = warden.location
            for (p in warden.world.players) {
                if (p.location.distanceSquared(wLoc) <= 4096.0) {
                    participants.add(p)
                }
            }
            participants.forEach {
                manager.applyGracePeriod(it)
                BossKillTracker.recordBossKill(it, "the_warden")
                plugin.travellerManager.deferNaturalBossesForThreeDays(it)
            }

            event.drops.clear()
            event.drops.add(ItemStack(Material.SCULK_CATALYST, 1))
            event.drops.add(ItemStack(Material.RECOVERY_COMPASS, 1))
            event.drops.add(ItemStack(Material.ECHO_SHARD, 2))

            event.droppedExp = 0
            ExperienceUtil.spawnLevelOrbs(wLoc.clone().add(0.0, 0.5, 0.0), manager.config.expLevelsDropped, orbCount = 20)
        } else {
            event.drops.clear()
            event.droppedExp = 0
        }
    }
}