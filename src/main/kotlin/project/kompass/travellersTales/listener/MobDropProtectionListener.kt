package project.kompass.travellersTales.listener

import org.bukkit.Bukkit
import org.bukkit.Location
import org.bukkit.damage.DamageType
import org.bukkit.entity.Item
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.entity.EntityCombustEvent
import org.bukkit.event.entity.EntityDamageEvent
import org.bukkit.event.entity.EntityDeathEvent
import org.bukkit.event.entity.ItemMergeEvent
import org.bukkit.event.entity.ItemSpawnEvent
import org.bukkit.persistence.PersistentDataType
import project.kompass.travellersTales.registry.MobKeys
import java.util.UUID

class MobDropProtectionListener : Listener {

    private class DeathDropWindow(
        var worldUid: UUID? = null,
        var x: Double = 0.0,
        var y: Double = 0.0,
        var z: Double = 0.0
    )

    companion object {
        private val PROTECTED_DAMAGE_TYPES = setOf(
            DamageType.IN_FIRE,
            DamageType.ON_FIRE,
            DamageType.LAVA,
            DamageType.HOT_FLOOR,
            DamageType.CAMPFIRE,
            DamageType.LIGHTNING_BOLT
        )

        fun protectDrop(item: Item) {
            item.persistentDataContainer.set(MobKeys.PROTECTED_MOB_DROP, PersistentDataType.BYTE, 1)
            if (item.fireTicks > 0) {
                item.fireTicks = 0
            }
        }

        fun isProtectedDrop(item: Item): Boolean {
            return item.persistentDataContainer.has(MobKeys.PROTECTED_MOB_DROP, PersistentDataType.BYTE)
        }
    }

    private val recentDeaths = ArrayList<DeathDropWindow>(8)
    private var activeDeathCount: Int = 0
    private var lastDeathTick: Int = -1
    private val scratchDeathLoc = Location(null, 0.0, 0.0, 0.0)
    private val scratchItemLoc = Location(null, 0.0, 0.0, 0.0)

    /**
     * Records non-player mob/boss deaths that have drops so the Item entities spawned
     * immediately afterward on the same tick are automatically protected.
     */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onMobDeath(event: EntityDeathEvent) {
        val entity = event.entity
        if (entity is Player || event.drops.isEmpty()) return

        val tick = Bukkit.getCurrentTick()
        if (tick != lastDeathTick) {
            activeDeathCount = 0
            lastDeathTick = tick
        }

        entity.getLocation(scratchDeathLoc)
        val slot = if (activeDeathCount < recentDeaths.size) {
            recentDeaths[activeDeathCount]
        } else {
            DeathDropWindow().also { recentDeaths.add(it) }
        }
        slot.worldUid = entity.world.uid
        slot.x = scratchDeathLoc.x
        slot.y = scratchDeathLoc.y
        slot.z = scratchDeathLoc.z
        activeDeathCount++
    }

    /**
     * Tags Item entities spawned from mob/boss death loot on the same tick.
     */
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onItemSpawn(event: ItemSpawnEvent) {
        if (activeDeathCount == 0) return

        val tick = Bukkit.getCurrentTick()
        if (tick != lastDeathTick) {
            activeDeathCount = 0
            return
        }

        val item = event.entity
        // Never tag items thrown by a player
        if (item.thrower != null) return

        val worldUid = item.world.uid
        var locLoaded = false
        for (i in 0 until activeDeathCount) {
            val d = recentDeaths[i]
            if (d.worldUid != worldUid) continue
            if (!locLoaded) {
                item.getLocation(scratchItemLoc)
                locLoaded = true
            }
            val dx = scratchItemLoc.x - d.x
            val dy = scratchItemLoc.y - d.y
            val dz = scratchItemLoc.z - d.z
            if ((dx * dx + dy * dy + dz * dz) <= 6.25) { // Within 2.5 blocks of death position
                protectDrop(item)
                return
            }
        }
    }

    /**
     * Prevents fire, lava, magma, campfire, and lightning damage from destroying protected mob drops.
     */
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onProtectedDropDamage(event: EntityDamageEvent) {
        val item = event.entity as? Item ?: return
        val dmgType = event.damageSource.damageType
        if (dmgType !in PROTECTED_DAMAGE_TYPES && event.cause != EntityDamageEvent.DamageCause.LIGHTNING) {
            return
        }
        if (!isProtectedDrop(item)) return

        event.isCancelled = true
        if (item.fireTicks > 0) {
            item.fireTicks = 0
        }
    }

    /**
     * Prevents protected mob drops from catching fire at all.
     */
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onProtectedDropCombust(event: EntityCombustEvent) {
        val item = event.entity as? Item ?: return
        if (!isProtectedDrop(item)) return

        event.isCancelled = true
        if (item.fireTicks > 0) {
            item.fireTicks = 0
        }
    }

    /**
     * Keeps protected mob drops from merging with unprotected player-dropped items.
     */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onItemMerge(event: ItemMergeEvent) {
        if (isProtectedDrop(event.entity) != isProtectedDrop(event.target)) {
            event.isCancelled = true
        }
    }
}