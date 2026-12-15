package project.kompass.travellersTales.boss.traveller

import com.google.gson.JsonParser
import io.papermc.paper.datacomponent.item.ResolvableProfile
import net.skinsrestorer.api.SkinsRestorer
import net.skinsrestorer.api.SkinsRestorerProvider
import net.skinsrestorer.api.VersionProvider
import net.skinsrestorer.api.event.SkinApplyEvent
import net.skinsrestorer.api.exception.DataRequestException
import net.skinsrestorer.api.property.SkinProperty
import org.bukkit.Bukkit
import org.bukkit.entity.Mannequin
import org.bukkit.entity.Player
import project.kompass.travellersTales.TravellersTales
import project.kompass.travellersTales.boss.herobrine.HerobrineSkinUtil
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.LinkedHashMap
import java.util.Optional
import java.util.UUID

class TravellerSkinResolver(private val plugin: TravellersTales) {

    data class SkinData(
        val texture: String,
        val signature: String?,
        val source: String
    )

    private data class CachedEntry(val skin: SkinData?, val expiresAt: Long)

    companion object {
        private const val MAX_CACHE_ENTRIES = 128
        private const val MAX_MOJANG_ENTRIES = 256
        private val CACHE_TTL_MS = Duration.ofMinutes(15).toMillis()
    }

    private val httpClient: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(5))
        .followRedirects(HttpClient.Redirect.NORMAL)
        .build()

    private val skinCache = createLruMap<UUID, CachedEntry>(MAX_CACHE_ENTRIES)
    private val mojangCache = createLruMap<String, CachedEntry>(MAX_MOJANG_ENTRIES)

    @Volatile
    private var skinsRestorerBridge: SkinsRestorerBridge? = null
    private var warnedUnavailable: Boolean = false

    private fun <K, V> createLruMap(maxEntries: Int): MutableMap<K, V> {
        return object : LinkedHashMap<K, V>(minOf(maxEntries, 64) + 1, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, V>?): Boolean =
                size > maxEntries
        }
    }

    fun init() {
        ensureSkinsRestorerBridge()
    }

    @Synchronized
    private fun ensureSkinsRestorerBridge(): SkinsRestorerBridge? {
        skinsRestorerBridge?.let { return it }
        if (!Bukkit.getPluginManager().isPluginEnabled("SkinsRestorer")) return null

        try {
            Class.forName("net.skinsrestorer.api.SkinsRestorerProvider")
        } catch (_: ClassNotFoundException) {
            if (!warnedUnavailable) {
                warnedUnavailable = true
                plugin.logger.warning(
                    "[TravellerSkinResolver] SkinsRestorer is installed, but its API could not be accessed! " +
                            "Ensure plugin.yml includes 'SkinsRestorer' in softdepend."
                )
            }
            return null
        }

        return try {
            val bridge = SkinsRestorerBridge(plugin) { playerUuid, playerName, skinData ->
                putCachedSkin(playerUuid, skinData)
                // Live-refresh an active Traveller doppelgänger if the player changes skin mid-hunt
                Bukkit.getScheduler().runTask(plugin, Runnable {
                    plugin.travellerManager.getFightHuntingPlayer(playerUuid)
                        ?.applyDoppelgangerSkin(playerName, skinData.texture, skinData.signature)
                })
            }
            if (bridge.initialize()) {
                skinsRestorerBridge = bridge
                bridge
            } else {
                null
            }
        } catch (t: Throwable) {
            if (!warnedUnavailable) {
                warnedUnavailable = true
                plugin.logger.warning(
                    "[TravellerSkinResolver] Failed to hook SkinsRestorer API: ${t.javaClass.simpleName}: ${t.message}"
                )
            }
            null
        }
    }

    /**
     * Synchronously creates the best immediately available ResolvableProfile for spawning the Mannequin
     * (from the SkinsRestorer cache or the player's live Paper PlayerProfile) without blocking the main thread.
     */
    @Suppress("UnstableApiUsage")
    fun createImmediateProfile(targetPlayer: Player?, profileUuid: UUID): ResolvableProfile {
        if (targetPlayer == null) {
            return HerobrineSkinUtil.createMannequinProfile(profileUuid, "Traveller")
        }

        val cached = getCachedSkin(targetPlayer.uniqueId)
        if (cached != null) {
            return HerobrineSkinUtil.createMannequinProfile(
                uuid = profileUuid,
                name = targetPlayer.name,
                texture = cached.texture,
                signature = cached.signature
            )
        }

        val liveProp = extractLiveProfileTexture(targetPlayer)
        if (liveProp != null) {
            return HerobrineSkinUtil.createMannequinProfile(
                uuid = profileUuid,
                name = targetPlayer.name,
                texture = liveProp.texture,
                signature = liveProp.signature
            )
        }

        return ResolvableProfile.resolvableProfile()
            .uuid(profileUuid)
            .name(targetPlayer.name.take(16))
            .build()
    }

    /**
     * Asynchronously resolves the player's current skin via:
     * 1. SkinsRestorer API (getSkinForPlayer -> getSkinOfPlayer)
     * 2. Player's live Paper PlayerProfile (proxy mode fallback)
     * 3. Mojang sessionserver (?unsigned=false, offline-mode fallback)
     * Then applies it to the Traveller Mannequin via HerobrineSkinUtil on the main thread.
     */
    fun resolveAndApplyAsync(
        mannequin: Mannequin,
        profileUuid: UUID,
        targetPlayer: Player
    ) {
        val playerUuid = targetPlayer.uniqueId
        val playerName = targetPlayer.name
        val liveFallback = extractLiveProfileTexture(targetPlayer)

        Bukkit.getScheduler().runTaskAsynchronously(plugin, Runnable {
            val resolved = resolveSkinAsync(playerUuid, playerName, liveFallback) ?: return@Runnable
            putCachedSkin(playerUuid, resolved)

            if (!plugin.isEnabled) return@Runnable
            Bukkit.getScheduler().runTask(plugin, Runnable {
                if (mannequin.isValid && mannequin.health > 0.0) {
                    mannequin.profile = HerobrineSkinUtil.createMannequinProfile(
                        uuid = profileUuid,
                        name = playerName,
                        texture = resolved.texture,
                        signature = resolved.signature
                    )
                }
            })
        })
    }

    private fun resolveSkinAsync(
        playerUuid: UUID,
        playerName: String,
        liveFallback: SkinData?
    ): SkinData? {
        // 1. SkinsRestorer API
        val bridge = ensureSkinsRestorerBridge()
        if (bridge != null) {
            val srSkin = bridge.lookupSkin(playerUuid, playerName)
            if (srSkin != null) return srSkin
        }

        // 2. Live Paper PlayerProfile (Velocity/BungeeCord proxy mode)
        if (liveFallback != null) {
            return liveFallback
        }

        // 3. Mojang sessionserver fallback (offline-mode servers)
        if (playerName.isNotBlank()) {
            val mojangSkin = getOrFetchMojangSkin(playerName)
            if (mojangSkin != null) return mojangSkin
        }

        return null
    }

    private fun extractLiveProfileTexture(player: Player): SkinData? {
        return runCatching {
            val prop = player.playerProfile.properties.firstOrNull { it.name == "textures" }
                ?: return null
            if (prop.value.isBlank()) return null
            SkinData(prop.value, prop.signature, "PlayerProfile")
        }.getOrNull()
    }

    private fun getCachedSkin(playerUuid: UUID): SkinData? {
        val now = System.currentTimeMillis()
        synchronized(skinCache) {
            val entry = skinCache[playerUuid] ?: return null
            if (now <= entry.expiresAt) return entry.skin
            skinCache.remove(playerUuid)
            return null
        }
    }

    private fun putCachedSkin(playerUuid: UUID, skin: SkinData) {
        val expiresAt = System.currentTimeMillis() + CACHE_TTL_MS
        synchronized(skinCache) {
            skinCache[playerUuid] = CachedEntry(skin, expiresAt)
        }
    }

    private fun getOrFetchMojangSkin(username: String): SkinData? {
        val key = username.lowercase()
        val now = System.currentTimeMillis()

        synchronized(mojangCache) {
            val cached = mojangCache[key]
            if (cached != null) {
                if (now <= cached.expiresAt) return cached.skin
                mojangCache.remove(key)
            }
        }

        val fetched = fetchMojangSkinByUsername(username)
        synchronized(mojangCache) {
            mojangCache[key] = CachedEntry(fetched, now + CACHE_TTL_MS)
        }
        return fetched
    }

    private fun fetchMojangSkinByUsername(username: String): SkinData? {
        return try {
            val encodedName = URLEncoder.encode(username, StandardCharsets.UTF_8)
            val profileBody = sendGetText("https://api.mojang.com/users/profiles/minecraft/$encodedName")
                ?: return null
            val profileJson = JsonParser.parseString(profileBody).asJsonObject
            if (!profileJson.has("id")) return null
            val mojangUuid = profileJson.get("id").asString

            val sessionBody = sendGetText("https://sessionserver.mojang.com/session/minecraft/profile/$mojangUuid?unsigned=false")
                ?: return null
            val sessionJson = JsonParser.parseString(sessionBody).asJsonObject
            val properties = sessionJson.getAsJsonArray("properties")
            if (properties == null || properties.isEmpty) return null

            val propObj = properties.get(0).asJsonObject
            val value = propObj.get("value")?.asString ?: return null
            val signature = propObj.get("signature")?.asString
            SkinData(value, signature, "Mojang")
        } catch (_: Exception) {
            null
        }
    }

    private fun sendGetText(url: String): String? {
        return try {
            val request = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(10))
                .header("User-Agent", "TravellersTales")
                .GET()
                .build()
            val response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
            if (response.statusCode() in 200..299) response.body() else null
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            null
        } catch (_: Exception) {
            null
        }
    }

    fun close() {
        synchronized(skinCache) { skinCache.clear() }
        synchronized(mojangCache) { mojangCache.clear() }
        runCatching { httpClient.shutdownNow() }
    }

    /**
     * Isolated SkinsRestorer 15 API bridge so servers without SkinsRestorer never load its classes.
     */
    private class SkinsRestorerBridge(
        private val plugin: TravellersTales,
        private val onSkinApplied: (UUID, String, SkinData) -> Unit
    ) {
        @Volatile
        private var api: SkinsRestorer? = null
        private var subscribed: Boolean = false

        fun initialize(): Boolean {
            return try {
                if (!VersionProvider.isCompatibleWith("15")) {
                    plugin.logger.warning(
                        "[TravellerSkinResolver] SkinsRestorer version may not be fully compatible: ${VersionProvider.getVersionInfo()}"
                    )
                }
                val sr = SkinsRestorerProvider.get()
                api = sr

                if (!subscribed) {
                    sr.eventBus.subscribe(plugin, SkinApplyEvent::class.java) { event ->
                        try {
                            val player = event.getPlayer(Player::class.java) ?: return@subscribe
                            val prop = event.property ?: return@subscribe
                            if (prop.value.isNotBlank()) {
                                onSkinApplied(
                                    player.uniqueId,
                                    player.name,
                                    SkinData(prop.value, prop.signature, "SkinsRestorer")
                                )
                            }
                        } catch (e: Exception) {
                            plugin.logger.warning("[TravellerSkinResolver] Error handling SkinApplyEvent: ${e.message}")
                        }
                    }
                    subscribed = true
                    plugin.logger.info("[TravellerSkinResolver] Hooked SkinsRestorer API & subscribed to SkinApplyEvent.")
                }
                true
            } catch (e: IllegalStateException) {
                plugin.logger.warning(
                    "[TravellerSkinResolver] SkinsRestorerProvider.get() unavailable (proxy mode or initializing): ${e.message}"
                )
                false
            }
        }

        fun lookupSkin(playerUuid: UUID, playerName: String): SkinData? {
            val sr = api ?: return null
            return try {
                val storage = sr.playerStorage
                var property: Optional<SkinProperty> = Optional.empty()

                if (playerName.isNotBlank()) {
                    try {
                        property = storage.getSkinForPlayer(playerUuid, playerName)
                    } catch (_: DataRequestException) {
                    }
                }
                if (property.isEmpty) {
                    property = storage.getSkinOfPlayer(playerUuid)
                }

                val prop = property.orElse(null) ?: return null
                if (prop.value.isBlank()) null else SkinData(prop.value, prop.signature, "SkinsRestorer")
            } catch (e: Exception) {
                plugin.logger.warning("[TravellerSkinResolver] SkinsRestorer lookup error for $playerName: ${e.message}")
                null
            }
        }
    }
}