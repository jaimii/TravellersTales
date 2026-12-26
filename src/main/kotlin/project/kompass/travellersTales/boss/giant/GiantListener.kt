package project.kompass.travellersTales.boss.giant

import org.bukkit.entity.Giant
import org.bukkit.entity.Player
import org.bukkit.entity.Projectile
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.entity.EntityDamageByEntityEvent
import org.bukkit.event.entity.EntityDamageEvent
import org.bukkit.event.entity.EntityDeathEvent
import org.bukkit.event.entity.PlayerDeathEvent
import org.bukkit.event.world.EntitiesUnloadEvent
import project.kompass.travellersTales.util.BossKillTracker
import project.kompass.travellersTales.util.ExperienceUtil

class GiantListener(private val manager: GiantManager) : Listener {

    @EventHandler(priority = EventPriority.MONITOR)
    fun onEntitiesUnload(event: EntitiesUnloadEvent) {
        if (manager.activeFights.isEmpty()) return
        for (entity in event.entities) {
            if (entity is Giant) {
                val fight = manager.getFight(entity) ?: continue
                manager.handleGiantChunkUnloaded(fight)
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onGiantDamage(event: EntityDamageEvent) {
        if (manager.activeFights.isEmpty()) return
        val giant = event.entity as? Giant ?: return
        val fight = manager.getFight(giant) ?: return

        if (event.cause == EntityDamageEvent.DamageCause.FALL) {
            event.isCancelled = true
            return
        }

        if (fight.isCrawlingOut || fight.isDying) {
            event.isCancelled = true
            return
        }

        if (giant.health - event.finalDamage <= 0.0) {
            event.damage = 0.0

            val killer: Player? = when (val damager = (event as? EntityDamageByEntityEvent)?.damager) {
                is Player -> damager
                is Projectile -> damager.shooter as? Player
                else -> giant.killer
            }
            manager.recordGiantEncounterCooldowns(fight, killer)
            fight.triggerBloodyDeathAnimation(killer)
        }
    }

    @EventHandler(priority = EventPriority.NORMAL)
    fun onPlayerDeath(event: PlayerDeathEvent) {
        if (manager.activeFights.isEmpty()) return
        val player = event.player
        val lastDamage = player.lastDamageCause as? EntityDamageByEntityEvent

        val killerFight: ActiveGiantFight? = when (val damager = lastDamage?.damager) {
            is Giant -> manager.getFight(damager)
            else -> null
        } ?: manager.getFightHuntingPlayer(player.uniqueId)

        if (killerFight != null) {
            manager.handlePlayerKilledByGiant(killerFight, player)
        }
    }

    @EventHandler(priority = EventPriority.NORMAL)
    fun onGiantDeath(event: EntityDeathEvent) {
        if (manager.activeFights.isEmpty()) return
        val giant = event.entity as? Giant ?: return
        val fight = manager.getFight(giant) ?: return

        manager.handleGiantKilledByPlayer(fight, giant.killer)

        if (!fight.isDying) {
            val gLoc = giant.location
            val participants = HashSet<Player>()
            giant.killer?.let { participants.add(it) }
            for (p in giant.world.players) {
                if (p.location.distanceSquared(gLoc) <= 4096.0) {
                    participants.add(p)
                }
            }
            participants.forEach { BossKillTracker.recordBossKill(it, "giant") }

            event.drops.clear()
            event.drops.addAll(manager.generateDrops())
            event.droppedExp = 0
            ExperienceUtil.spawnLevelOrbs(gLoc.add(0.0, 2.0, 0.0), manager.config.expLevelsDropped, orbCount = 15)
        } else {
            event.drops.clear()
            event.droppedExp = 0
        }
    }
}