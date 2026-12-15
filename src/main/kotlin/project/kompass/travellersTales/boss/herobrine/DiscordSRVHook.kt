package project.kompass.travellersTales.boss.herobrine

import github.scarsz.discordsrv.DiscordSRV
import github.scarsz.discordsrv.dependencies.jda.api.EmbedBuilder
import org.bukkit.Bukkit
import org.bukkit.entity.EntityType
import java.awt.Color
import java.util.UUID

object DiscordSrvHook {

    // Herobrine's head render from his skin texture hash in HerobrineSkinUtil
    private const val HEROBRINE_AVATAR_URL =
        "https://mc-heads.net/avatar/cccf6e4b21fd3875a08567d9bd556f3ee69621867394d24b96d7f0fa8d2aed18/128.png"

    private val JOIN_COLOR = Color(0, 255, 0)       // Bright DiscordSRV Join Green
    private val LEAVE_COLOR = Color(240, 71, 71)    // DiscordSRV Leave Red
    private val DEATH_COLOR = Color(180, 0, 0)      // Deep Crimson for Player Death
    private val VICTORY_COLOR = Color(255, 185, 0)  // Gold for Slaying Herobrine

    private fun isDiscordSrvEnabled(): Boolean =
        Bukkit.getPluginManager().isPluginEnabled("DiscordSRV")

    private fun resolvePlayerAvatarUrl(playerName: String, playerUuid: UUID?): String {
        val safeFallback = if (playerUuid != null) {
            "https://mc-heads.net/avatar/$playerUuid/128.png"
        } else {
            HEROBRINE_AVATAR_URL
        }
        return runCatching {
            val player = playerUuid?.let { Bukkit.getPlayer(it) } ?: Bukkit.getPlayerExact(playerName)
            if (player != null) {
                DiscordSRV.getAvatarUrl(player)
            } else {
                safeFallback
            }
        }.getOrDefault(safeFallback)
    }

    private fun resolveEntityAvatarUrl(entityType: EntityType?): String {
        return when (entityType) {
            EntityType.IRON_GOLEM -> "https://mc-heads.net/avatar/MHF_Golem/128.png"
            EntityType.WITHER, EntityType.WITHER_SKELETON -> "https://mc-heads.net/avatar/MHF_WSkeleton/128.png"
            EntityType.ENDER_DRAGON -> "https://mc-heads.net/avatar/MHF_EnderDragon/128.png"
            EntityType.ZOMBIE, EntityType.GIANT, EntityType.HUSK, EntityType.DROWNED ->
                "https://mc-heads.net/avatar/MHF_Zombie/128.png"
            EntityType.SKELETON, EntityType.STRAY -> "https://mc-heads.net/avatar/MHF_Skeleton/128.png"
            EntityType.SLIME -> "https://mc-heads.net/avatar/MHF_Slime/128.png"
            EntityType.MAGMA_CUBE -> "https://mc-heads.net/avatar/MHF_LavaSlime/128.png"
            EntityType.BLAZE -> "https://mc-heads.net/avatar/MHF_Blaze/128.png"
            EntityType.CREEPER -> "https://mc-heads.net/avatar/MHF_Creeper/128.png"
            EntityType.ENDERMAN -> "https://mc-heads.net/avatar/MHF_Enderman/128.png"
            else -> HEROBRINE_AVATAR_URL
        }
    }

    private fun sendEmbed(authorText: String, iconUrl: String?, color: Color, description: String? = null) {
        if (!isDiscordSrvEnabled()) return
        runCatching {
            val channel = DiscordSRV.getPlugin().mainTextChannel ?: return
            val safeIcon = iconUrl?.takeIf { it.isNotBlank() && !it.contains(' ') }
            val embed = EmbedBuilder()
                .setColor(color)
                .setAuthor(authorText, null, safeIcon)
                .apply {
                    if (!description.isNullOrBlank()) {
                        setDescription(description)
                    }
                }
                .build()

            channel.sendMessageEmbeds(embed).queue()
        }
    }

    fun sendJoinMessage() {
        sendEmbed(
            authorText = "Herobrine has joined the game.",
            iconUrl = HEROBRINE_AVATAR_URL,
            color = JOIN_COLOR
        )
    }

    fun sendLeaveMessage() {
        sendEmbed(
            authorText = "Herobrine has left the game.",
            iconUrl = HEROBRINE_AVATAR_URL,
            color = LEAVE_COLOR
        )
    }

    fun sendPlayerSlainByHerobrine(playerName: String, playerUuid: UUID? = null) {
        val avatarUrl = resolvePlayerAvatarUrl(playerName, playerUuid)
        sendEmbed(
            authorText = "Herobrine has slain $playerName",
            iconUrl = avatarUrl,
            color = DEATH_COLOR
        )
    }

    fun sendHerobrineSlainByPlayer(playerName: String, playerUuid: UUID? = null) {
        sendHerobrineSlainByEntity(playerName, playerUuid, EntityType.PLAYER)
    }

    fun sendHerobrineSlainByEntity(
        killerName: String,
        playerUuid: UUID? = null,
        entityType: EntityType? = null
    ) {
        val avatarUrl = if (playerUuid != null || entityType == EntityType.PLAYER) {
            resolvePlayerAvatarUrl(killerName, playerUuid)
        } else {
            resolveEntityAvatarUrl(entityType)
        }
        sendEmbed(
            authorText = "$killerName has slain Herobrine.",
            iconUrl = avatarUrl,
            color = VICTORY_COLOR
        )
    }
}