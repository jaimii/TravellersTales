package project.kompass.travellersTales.boss.traveller

import com.destroystokyo.paper.profile.ProfileProperty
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
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.Optional
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

class TravellerSkinUtil(private val plugin: TravellersTales) {

    data class SkinData(
        val texture: String,
        val signature: String?,
        val source: String
    )

    data class ImmediateProfileResult(
        val profile: ResolvableProfile,
        val appliedSkin: SkinData?
    )

    private data class CachedEntry(val skin: SkinData?, val expiresAt: Long)

    private interface SkinHook {
        fun lookupSkin(playerUuid: UUID, playerName: String): SkinData?
    }

    companion object {
        private const val MAX_CACHE_ENTRIES = 128
        private const val MAX_MOJANG_ENTRIES = 256
        private val CACHE_TTL_MS = Duration.ofMinutes(15).toMillis()

        @Suppress("UnstableApiUsage")
        fun createDoppelgangerProfile(
            profileUuid: UUID,
            playerName: String,
            texture: String,
            signature: String?
        ): ResolvableProfile {
            return ResolvableProfile.resolvableProfile()
                .uuid(profileUuid)
                .name(playerName.take(16))
                .addProperty(ProfileProperty("textures", texture, signature))
                .build()
        }

        @Suppress("UnstableApiUsage")
        fun createNamedFallbackProfile(profileUuid: UUID, name: String): ResolvableProfile {
            return ResolvableProfile.resolvableProfile()
                .uuid(profileUuid)
                .name(name.take(16))
                .build()
        }
    }

    private val skinCache = ConcurrentHashMap<UUID, CachedEntry>()
    private val mojangCache = ConcurrentHashMap<String, CachedEntry>()
    private val inFlightLookups = ConcurrentHashMap.newKeySet<UUID>()

    @Volatile
    private var httpClientInstance: HttpClient? = null

    @Volatile
    private var skinsRestorerHook: SkinHook? = null
    private var warnedUnavailable: Boolean = false

    fun init() {
        ensureSkinsRestorerHook()
    }

    private fun getOrCreateHttpClient(): HttpClient {
        httpClientInstance?.let { return it }
        return synchronized(this) {
            httpClientInstance ?: HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build()
                .also { httpClientInstance = it }
        }
    }

    @Synchronized
    private fun ensureSkinsRestorerHook(): SkinHook? {
        skinsRestorerHook?.let { return it }
        if (!Bukkit.getPluginManager().isPluginEnabled("SkinsRestorer")) return null

        try {
            Class.forName("net.skinsrestorer.api.SkinsRestorerProvider")
        } catch (_: ClassNotFoundException) {
            if (!warnedUnavailable) {
                warnedUnavailable = true
                plugin.logger.warning(
                    "[TravellerSkinUtil] SkinsRestorer is installed, but its API could not be accessed! " +
                            "Ensure plugin.yml includes 'SkinsRestorer' in softdepend."
                )
            }
            return null
        }

        return try {
            val bridge = SkinsRestorerBridge(plugin) { playerUuid, playerName, skinData ->
                putCachedSkin(playerUuid, skinData)
                // Live-refresh an active Traveller doppelgänger if the hunted player changes skin
                Bukkit.getScheduler().runTask(plugin, Runnable {
                    plugin.travellerManager.getFightHuntingPlayer(playerUuid)
                        ?.applyDoppelgangerSkin(playerName, skinData.texture, skinData.signature)
                })
            }
            if (bridge.initialize()) {
                skinsRestorerHook = bridge
                bridge
            } else {
                null
            }
        } catch (t: Throwable) {
            if (!warnedUnavailable) {
                warnedUnavailable = true
                plugin.logger.warning(
                    "[TravellerSkinUtil] Failed to hook SkinsRestorer API: ${t.javaClass.simpleName}: ${t.message}"
                )
            }
            null
        }
    }

    /**
     * Synchronously builds the best immediately available doppelgänger profile (from the
     * SkinsRestorer cache or the player's live Paper PlayerProfile) without blocking the main thread.
     */
    fun createImmediateProfile(targetPlayer: Player?, profileUuid: UUID): ImmediateProfileResult {
        if (targetPlayer == null) {
            return ImmediateProfileResult(createNamedFallbackProfile(profileUuid, "Traveller"), null)
        }

        val cached = getCachedSkin(targetPlayer.uniqueId)
        if (cached != null) {
            return ImmediateProfileResult(
                createDoppelgangerProfile(profileUuid, targetPlayer.name, cached.texture, cached.signature),
                cached
            )
        }

        val liveProp = extractLiveProfileTexture(targetPlayer)
        if (liveProp != null) {
            return ImmediateProfileResult(
                createDoppelgangerProfile(profileUuid, targetPlayer.name, liveProp.texture, liveProp.signature),
                liveProp
            )
        }

        return ImmediateProfileResult(createNamedFallbackProfile(profileUuid, targetPlayer.name), null)
    }

    /**
     * Asynchronously resolves the player's current skin via:
     * 1. SkinsRestorer API (getSkinForPlayer -> getSkinOfPlayer)
     * 2. Live Paper PlayerProfile (Velocity/BungeeCord proxy mode)
     * 3. Mojang sessionserver (?unsigned=false, offline-mode fallback)
     * Only pushes a profile update to the main thread if the resolved texture differs from [alreadyApplied].
     */
    fun resolveAndApplyAsync(
        mannequin: Mannequin,
        profileUuid: UUID,
        targetPlayer: Player,
        alreadyApplied: SkinData?
    ) {
        val playerUuid = targetPlayer.uniqueId
        val playerName = targetPlayer.name

        // If we already applied a fresh SkinsRestorer cached skin synchronously, skip extra I/O
        if (alreadyApplied != null && alreadyApplied.source == "SkinsRestorer") {
            return
        }
        if (!inFlightLookups.add(playerUuid)) {
            return
        }

        val liveFallback = alreadyApplied ?: extractLiveProfileTexture(targetPlayer)

        Bukkit.getScheduler().runTaskAsynchronously(plugin, Runnable {
            try {
                val resolved = resolveSkinAsync(playerUuid, playerName, liveFallback) ?: return@Runnable
                putCachedSkin(playerUuid, resolved)

                // Avoid redundant main-thread profile re-application & packet resends if identical
                if (alreadyApplied != null &&
                    alreadyApplied.texture == resolved.texture &&
                    alreadyApplied.signature == resolved.signature
                ) {
                    return@Runnable
                }

                if (!plugin.isEnabled) return@Runnable
                Bukkit.getScheduler().runTask(plugin, Runnable {
                    if (mannequin.isValid && mannequin.health > 0.0) {
                        mannequin.profile = createDoppelgangerProfile(
                            profileUuid = profileUuid,
                            playerName = playerName,
                            texture = resolved.texture,
                            signature = resolved.signature
                        )
                    }
                })
            } finally {
                inFlightLookups.remove(playerUuid)
            }
        })
    }

    private fun resolveSkinAsync(
        playerUuid: UUID,
        playerName: String,
        liveFallback: SkinData?
    ): SkinData? {
        // 1. SkinsRestorer API
        val hook = ensureSkinsRestorerHook()
        if (hook != null) {
            val srSkin = hook.lookupSkin(playerUuid, playerName)
            if (srSkin != null) return srSkin
        }

        // 2. Live Paper PlayerProfile (proxy mode)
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
        val entry = skinCache[playerUuid] ?: return null
        if (System.currentTimeMillis() <= entry.expiresAt) return entry.skin
        skinCache.remove(playerUuid, entry)
        return null
    }

    private fun putCachedSkin(playerUuid: UUID, skin: SkinData) {
        val now = System.currentTimeMillis()
        if (skinCache.size >= MAX_CACHE_ENTRIES) {
            skinCache.entries.removeIf { now > it.value.expiresAt }
            if (skinCache.size >= MAX_CACHE_ENTRIES) {
                skinCache.keys.firstOrNull()?.let { skinCache.remove(it) }
            }
        }
        skinCache[playerUuid] = CachedEntry(skin, now + CACHE_TTL_MS)
    }

    private fun getOrFetchMojangSkin(username: String): SkinData? {
        val key = username.lowercase()
        val now = System.currentTimeMillis()

        val cached = mojangCache[key]
        if (cached != null) {
            if (now <= cached.expiresAt) return cached.skin
            mojangCache.remove(key, cached)
        }

        val fetched = fetchMojangSkinByUsername(username)
        if (mojangCache.size >= MAX_MOJANG_ENTRIES) {
            mojangCache.entries.removeIf { now > it.value.expiresAt }
            if (mojangCache.size >= MAX_MOJANG_ENTRIES) {
                mojangCache.keys.firstOrNull()?.let { mojangCache.remove(it) }
            }
        }
        mojangCache[key] = CachedEntry(fetched, now + CACHE_TTL_MS)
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
            val response = getOrCreateHttpClient().send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
            if (response.statusCode() in 200..299) response.body() else null
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            null
        } catch (_: Exception) {
            null
        }
    }

    fun close() {
        skinCache.clear()
        mojangCache.clear()
        inFlightLookups.clear()
        httpClientInstance?.let { runCatching { it.shutdownNow() } }
        httpClientInstance = null
    }

    /**
     * Isolated SkinsRestorer 15 API bridge — only class-loaded when SkinsRestorer is enabled.
     */
    private class SkinsRestorerBridge(
        private val plugin: TravellersTales,
        private val onSkinApplied: (UUID, String, SkinData) -> Unit
    ) : SkinHook {

        @Volatile
        private var api: SkinsRestorer? = null
        private var subscribed: Boolean = false

        fun initialize(): Boolean {
            return try {
                if (!VersionProvider.isCompatibleWith("15")) {
                    plugin.logger.warning(
                        "[TravellerSkinUtil] SkinsRestorer version may not be fully compatible: ${VersionProvider.getVersionInfo()}"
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
                            plugin.logger.warning("[TravellerSkinUtil] Error handling SkinApplyEvent: ${e.message}")
                        }
                    }
                    subscribed = true
                    plugin.logger.info("[TravellerSkinUtil] Hooked SkinsRestorer API & subscribed to SkinApplyEvent.")
                }
                true
            } catch (e: IllegalStateException) {
                plugin.logger.warning(
                    "[TravellerSkinUtil] SkinsRestorerProvider.get() unavailable (proxy mode or initializing): ${e.message}"
                )
                false
            }
        }

        override fun lookupSkin(playerUuid: UUID, playerName: String): SkinData? {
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
                plugin.logger.warning("[TravellerSkinUtil] SkinsRestorer lookup error for $playerName: ${e.message}")
                null
            }
        }
    }
}