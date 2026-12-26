package project.kompass.travellersTales.util

import org.bukkit.Bukkit
import org.bukkit.NamespacedKey
import org.bukkit.advancement.Advancement
import org.bukkit.entity.EntityType
import org.bukkit.entity.Player
import org.bukkit.Statistic
import org.bukkit.persistence.PersistentDataType
import project.kompass.travellersTales.registry.MobKeys

object BossKillTracker {

    val REQUIRED_BOSS_IDS = setOf(
        "the_wither",
        "ender_dragon",
        "the_warden",
        "the_traveller",
        "giant",
        "world_slime",
        "magma_core"
    )

    private val dragonAdvKey = NamespacedKey.minecraft("end/kill_dragon")
    private var cachedDragonAdv: Advancement? = null

    fun recordBossKill(player: Player, bossId: String) {
        val pdc = player.persistentDataContainer
        val raw = pdc.get(MobKeys.SLAIN_BOSSES, PersistentDataType.STRING)

        if (raw.isNullOrBlank()) {
            pdc.set(MobKeys.SLAIN_BOSSES, PersistentDataType.STRING, bossId)
            return
        }

        // Fast short-circuit if already recorded in PDC (avoids vanilla statistic/advancement lookups & PDC writes)
        if (containsToken(raw, bossId)) return

        pdc.set(MobKeys.SLAIN_BOSSES, PersistentDataType.STRING, "$raw,$bossId")
    }

    fun getSlainBosses(player: Player): Set<String> {
        val raw = player.persistentDataContainer.get(MobKeys.SLAIN_BOSSES, PersistentDataType.STRING) ?: ""
        val set = HashSet<String>(8)
        if (raw.isNotEmpty()) {
            for (token in raw.split(',')) {
                if (token.isNotBlank()) set.add(token)
            }
        }

        // Also check vanilla stats for Wither, Ender Dragon, Warden, and Giant
        if ("the_wither" !in set && player.getStatistic(Statistic.KILL_ENTITY, EntityType.WITHER) > 0) {
            set.add("the_wither")
        }
        if ("the_warden" !in set && player.getStatistic(Statistic.KILL_ENTITY, EntityType.WARDEN) > 0) {
            set.add("the_warden")
        }
        if ("giant" !in set && player.getStatistic(Statistic.KILL_ENTITY, EntityType.GIANT) > 0) {
            set.add("giant")
        }
        if ("ender_dragon" !in set) {
            if (player.getStatistic(Statistic.KILL_ENTITY, EntityType.ENDER_DRAGON) > 0) {
                set.add("ender_dragon")
            } else {
                val adv = cachedDragonAdv ?: Bukkit.getAdvancement(dragonAdvKey).also { cachedDragonAdv = it }
                if (adv != null && player.getAdvancementProgress(adv).isDone) {
                    set.add("ender_dragon")
                }
            }
        }

        return set
    }

    fun hasKilledAllBosses(player: Player): Boolean {
        val raw = player.persistentDataContainer.get(MobKeys.SLAIN_BOSSES, PersistentDataType.STRING) ?: ""
        if (raw.isNotEmpty() && REQUIRED_BOSS_IDS.all { containsToken(raw, it) }) {
            return true
        }
        val slain = getSlainBosses(player)
        return REQUIRED_BOSS_IDS.all { it in slain }
    }

    fun unlockAllForPlayer(player: Player) {
        player.persistentDataContainer.set(
            MobKeys.SLAIN_BOSSES,
            PersistentDataType.STRING,
            REQUIRED_BOSS_IDS.joinToString(",")
        )
    }

    private fun containsToken(csv: String, target: String): Boolean {
        var start = 0
        val len = csv.length
        while (start <= len) {
            val comma = csv.indexOf(',', start)
            val end = if (comma == -1) len else comma
            if (end - start == target.length && csv.regionMatches(start, target, 0, target.length)) {
                return true
            }
            if (comma == -1) break
            start = comma + 1
        }
        return false
    }
}