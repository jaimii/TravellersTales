package project.kompass.travellersTales.boss.herobrine

import com.github.retrooper.packetevents.PacketEvents
import com.github.retrooper.packetevents.protocol.player.GameMode
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntityHeadLook
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntityRotation
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerPlayerInfoRemove
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerPlayerInfoUpdate
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerPlayerInfoUpdate.Action
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import org.bukkit.Bukkit
import org.bukkit.Location
import org.bukkit.World
import org.bukkit.entity.Player
import java.util.EnumSet
import java.util.UUID

object HerobrinePacketController {

    private fun isPacketEventsAvailable(): Boolean =
        Bukkit.getPluginManager().isPluginEnabled("packetevents")

    /**
     * Adds Herobrine to [viewer]'s Tablist (PlayerList) with his skin and name.
     */
    fun sendTablistAdd(viewer: Player, herobrineUuid: UUID, name: String = "Herobrine") {
        if (!isPacketEventsAvailable()) return

        val profile = HerobrineSkinUtil.createPacketEventsProfile(herobrineUuid, name)
        val displayName = Component.text(name, NamedTextColor.WHITE)

        val playerInfo = WrapperPlayServerPlayerInfoUpdate.PlayerInfo(
            profile,
            true,
            0,
            GameMode.SURVIVAL,
            displayName,
            null
        )

        val actions = EnumSet.of(
            Action.ADD_PLAYER,
            Action.UPDATE_LISTED,
            Action.UPDATE_GAME_MODE,
            Action.UPDATE_DISPLAY_NAME,
            Action.UPDATE_LATENCY
        )

        val infoPacket = WrapperPlayServerPlayerInfoUpdate(actions, playerInfo)
        PacketEvents.getAPI().playerManager.sendPacket(viewer, infoPacket)
    }

    fun broadcastTablistAdd(herobrineUuid: UUID, name: String = "Herobrine") {
        for (player in Bukkit.getOnlinePlayers()) {
            sendTablistAdd(player, herobrineUuid, name)
        }
    }

    /**
     * Removes Herobrine from all online players' Tablists when he leaves/dies.
     */
    fun broadcastTablistRemove(herobrineUuid: UUID) {
        if (!isPacketEventsAvailable()) return
        val removePacket = WrapperPlayServerPlayerInfoRemove(herobrineUuid)
        for (player in Bukkit.getOnlinePlayers()) {
            PacketEvents.getAPI().playerManager.sendPacket(player, removePacket)
        }
    }

    /**
     * Sends smooth head-look and body rotation packets for the Mannequin entity ID.
     */
    fun broadcastHeadRotation(entityId: Int, viewers: Collection<Player>, yaw: Float, pitch: Float) {
        if (!isPacketEventsAvailable() || viewers.isEmpty()) return
        val rotationPacket = WrapperPlayServerEntityRotation(entityId, yaw, pitch, true)
        val headPacket = WrapperPlayServerEntityHeadLook(entityId, yaw)
        val pm = PacketEvents.getAPI().playerManager

        for (viewer in viewers) {
            if (viewer.isOnline) {
                pm.sendPacket(viewer, rotationPacket)
                pm.sendPacket(viewer, headPacket)
            }
        }
    }

    /**
     * Zero-allocation nearby head-look and body rotation broadcast within [radiusSq].
     */
    fun broadcastHeadRotationNearby(
        entityId: Int,
        world: World,
        cx: Double,
        cy: Double,
        cz: Double,
        radiusSq: Double,
        yaw: Float,
        pitch: Float,
        scratchLoc: Location
    ) {
        if (!isPacketEventsAvailable()) return
        var rotationPacket: WrapperPlayServerEntityRotation? = null
        var headPacket: WrapperPlayServerEntityHeadLook? = null
        val pm = PacketEvents.getAPI().playerManager

        for (viewer in world.players) {
            if (!viewer.isOnline) continue
            viewer.getLocation(scratchLoc)
            val dx = scratchLoc.x - cx
            val dy = scratchLoc.y - cy
            val dz = scratchLoc.z - cz
            if ((dx * dx + dy * dy + dz * dz) <= radiusSq) {
                if (rotationPacket == null) {
                    rotationPacket = WrapperPlayServerEntityRotation(entityId, yaw, pitch, true)
                    headPacket = WrapperPlayServerEntityHeadLook(entityId, yaw)
                }
                pm.sendPacket(viewer, rotationPacket)
                pm.sendPacket(viewer, headPacket!!)
            }
        }
    }
}