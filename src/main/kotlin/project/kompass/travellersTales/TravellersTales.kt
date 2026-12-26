package project.kompass.travellersTales

import io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents
import org.bukkit.Bukkit
import org.bukkit.NamespacedKey
import org.bukkit.attribute.Attribute
import org.bukkit.entity.*
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.player.PlayerJoinEvent
import org.bukkit.persistence.PersistentDataType
import org.bukkit.plugin.java.JavaPlugin
import project.kompass.travellersTales.boss.bar.BossBarManager
import project.kompass.travellersTales.boss.cube.CubeBossListener
import project.kompass.travellersTales.boss.cube.CubeBossManager
import project.kompass.travellersTales.boss.dragon.DragonListener
import project.kompass.travellersTales.boss.dragon.DragonManager
import project.kompass.travellersTales.boss.giant.GiantListener
import project.kompass.travellersTales.boss.giant.GiantManager
import project.kompass.travellersTales.boss.golem.DreadnoughtListener
import project.kompass.travellersTales.boss.golem.DreadnoughtManager
import project.kompass.travellersTales.boss.herobrine.HerobrineListener
import project.kompass.travellersTales.boss.herobrine.HerobrineManager
import project.kompass.travellersTales.boss.traveller.TravellerListener
import project.kompass.travellersTales.boss.traveller.TravellerManager
import project.kompass.travellersTales.boss.warden.WardenListener
import project.kompass.travellersTales.boss.warden.WardenManager
import project.kompass.travellersTales.boss.wither.WitherListener
import project.kompass.travellersTales.boss.wither.WitherManager
import project.kompass.travellersTales.command.TravellersTalesCommand
import project.kompass.travellersTales.listener.BossWeaponResistanceListener
import project.kompass.travellersTales.listener.MobDropProtectionListener
import project.kompass.travellersTales.registry.MobKeys
import project.kompass.travellersTales.util.mm

class TravellersTales : JavaPlugin() {

    lateinit var bossBarManager: BossBarManager
        private set

    lateinit var weaponResistanceListener: BossWeaponResistanceListener
        private set

    lateinit var witherManager: WitherManager
        private set

    lateinit var dragonManager: DragonManager
        private set

    lateinit var wardenManager: WardenManager
        private set

    lateinit var travellerManager: TravellerManager
        private set

    lateinit var giantManager: GiantManager
        private set

    lateinit var dreadnoughtManager: DreadnoughtManager
        private set

    lateinit var cubeBossManager: CubeBossManager
        private set

    lateinit var herobrineManager: HerobrineManager
        private set

    override fun onEnable() {
        saveDefaultConfig()
        MobKeys.init(this)

        // 1. Shared Adventure BossBar Manager & Configurable Mace/Spear Weapon Resistance
        bossBarManager = BossBarManager()
        bossBarManager.init(this)

        weaponResistanceListener = BossWeaponResistanceListener(this)
        server.pluginManager.registerEvents(weaponResistanceListener, this)

        // 2. The Wither Boss module
        witherManager = WitherManager(this)
        server.pluginManager.registerEvents(WitherListener(this, witherManager), this)

        // 3. The Ender Dragon Boss module
        dragonManager = DragonManager(this)
        server.pluginManager.registerEvents(DragonListener(this, dragonManager), this)

        // 4. The Warden Boss module
        wardenManager = WardenManager(this)
        server.pluginManager.registerEvents(WardenListener(this, wardenManager), this)

        // 5. The Traveller Mini-Boss module (Mannequin Doppelgänger + SkinsRestorer hook)
        travellerManager = TravellerManager(this)
        travellerManager.init()
        server.pluginManager.registerEvents(TravellerListener(travellerManager), this)

        // 6. The Giant Mini-Boss module
        giantManager = GiantManager(this)
        giantManager.init()
        server.pluginManager.registerEvents(GiantListener(giantManager), this)

        // 7. The Dreadnought Golem Construct module
        dreadnoughtManager = DreadnoughtManager(this)
        server.pluginManager.registerEvents(DreadnoughtListener(this, dreadnoughtManager), this)

        // 8. The World Slime & Magma Core module (includes Spawn Egg ShapedRecipes)
        cubeBossManager = CubeBossManager(this)
        server.pluginManager.registerEvents(CubeBossListener(this, cubeBossManager), this)

        // 9. Herobrine Boss module
        herobrineManager = HerobrineManager(this)
        server.pluginManager.registerEvents(HerobrineListener(this, herobrineManager), this)

        // 10. Mob drop protection & disconnect debuff safety cleanup
        server.pluginManager.registerEvents(MobDropProtectionListener(), this)
        registerJoinDebuffCleanup()

        // 11. Register ONLY the central /travellerstales (/trt) command
        lifecycleManager.registerEventHandler(LifecycleEvents.COMMANDS) { event ->
            event.registrar().register(
                TravellersTalesCommand.create(this),
                "Central command to summon and manage TravellersTales bosses",
                listOf("trt")
            )
        }

        // 12. Clean up any stray Withers, orphaned Mannequins/temp entities, and stale teams from a crash/reload
        cleanupOrphansOnStartup()
    }

    fun reloadAllConfigs() {
        reloadConfig()
        weaponResistanceListener.reloadConfig()
        witherManager.reloadConfig()
        dragonManager.reloadConfig()
        wardenManager.reloadConfig()
        travellerManager.reloadConfig()
        giantManager.reloadConfig()
        dreadnoughtManager.reloadConfig()
        cubeBossManager.reloadConfig()
        herobrineManager.reloadConfig()
    }

    /**
     * Strips temporary boss attribute modifiers (jump locks / gravity pull) if a player
     * disconnected mid-debuff before the scheduled removal task ran.
     */
    private fun registerJoinDebuffCleanup() {
        val wardenJumpKey = NamespacedKey(this, "warden_snare_jump_lock")
        val herobrineJumpKey = NamespacedKey(this, "herobrine_stun_jump_lock")

        server.pluginManager.registerEvents(object : Listener {
            @EventHandler(priority = EventPriority.MONITOR)
            fun onPlayerJoin(event: PlayerJoinEvent) {
                val player = event.player
                player.getAttribute(Attribute.GRAVITY)?.let { grav ->
                    grav.getModifier(MobKeys.GRAVITY_MODIFIER)?.let { grav.removeModifier(it) }
                }
                player.getAttribute(Attribute.JUMP_STRENGTH)?.let { jump ->
                    jump.getModifier(wardenJumpKey)?.let { jump.removeModifier(it) }
                    jump.getModifier(herobrineJumpKey)?.let { jump.removeModifier(it) }
                }
            }
        }, this)
    }

    private fun cleanupOrphansOnStartup() {
        Bukkit.getWorlds().forEach { world ->
            val strayWithers = world.getEntitiesByClass(Wither::class.java)
            if (strayWithers.isNotEmpty()) {
                Bukkit.broadcast(
                    "<bold><#322A32>[ᴛʜᴇ ᴡɪᴛʜᴇʀ] </#322A32><dark_red>ᴛʜᴇ ᴘʟᴜɢɪɴ ᴡᴀꜱ (ʀᴇ)ʟᴏᴀᴅᴇᴅ ᴡʜɪʟᴇ ᴀ ᴡɪᴛʜᴇʀ ᴡᴀꜱ ᴀʟɪᴠᴇ... ᴋɪʟʟɪɴɢ ɪᴛ!!!</dark_red></bold>".mm()
                )
                strayWithers.forEach { it.remove() }
                witherManager.runFixRoutine()
            }

            // Purge any orphaned non-restorable Herobrine, Steve, or Traveller mannequins left behind by a crash/restart
            for (mannequin in world.getEntitiesByClass(Mannequin::class.java)) {
                val pdc = mannequin.persistentDataContainer
                val mobId = pdc.get(MobKeys.MOB_ID, PersistentDataType.STRING)
                if (mobId == "herobrine" ||
                    mobId == "the_traveller" ||
                    pdc.has(MobKeys.HEROBRINE_MINION, PersistentDataType.BYTE)
                ) {
                    if (herobrineManager.getFight(mannequin) == null &&
                        herobrineManager.getFightBySteve(mannequin) == null &&
                        travellerManager.getFight(mannequin) == null
                    ) {
                        mannequin.remove()
                    }
                }
            }

            // Purge any orphaned temp/projectile/decoy boss entities (including Guardian & decoy EnderDragon)
            for (ent in world.getEntitiesByClasses(
                ArmorStand::class.java,
                BlockDisplay::class.java,
                Silverfish::class.java,
                Trident::class.java,
                WitherSkull::class.java,
                WindCharge::class.java,
                ItemDisplay::class.java,
                Phantom::class.java,
                Guardian::class.java,
                EnderDragon::class.java
            )) {
                val pdc = ent.persistentDataContainer
                if (pdc.has(MobKeys.WITHER_TEMP_ENTITY, PersistentDataType.BYTE) ||
                    pdc.has(MobKeys.WARDEN_TEMP_ENTITY, PersistentDataType.BYTE) ||
                    pdc.has(MobKeys.TRAVELLER_PROJECTILE, PersistentDataType.BYTE) ||
                    pdc.has(MobKeys.HEROBRINE_TRIDENT, PersistentDataType.BYTE) ||
                    pdc.has(MobKeys.HEROBRINE_MINION, PersistentDataType.BYTE)
                ) {
                    ent.remove()
                }
            }
        }

        // Remove stale dynamic scoreboard teams from previous sessions
        val sb = Bukkit.getScoreboardManager().mainScoreboard
        sb.teams.toList().forEach { team ->
            val n = team.name
            if (n == "Wither" ||
                n.startsWith("Trav_") ||
                n.startsWith("Warden_") ||
                n.startsWith("HB_") ||
                n.startsWith("HBS_")
            ) {
                team.unregister()
            }
        }
    }

    override fun onDisable() {
        if (::witherManager.isInitialized) witherManager.runFixRoutine()
        if (::dragonManager.isInitialized) dragonManager.runFixRoutine()
        if (::wardenManager.isInitialized) wardenManager.runFixRoutine()
        if (::travellerManager.isInitialized) travellerManager.shutdown()
        if (::giantManager.isInitialized) giantManager.runFixRoutine()
        if (::dreadnoughtManager.isInitialized) dreadnoughtManager.runFixRoutine()
        if (::cubeBossManager.isInitialized) cubeBossManager.runFixRoutine()
        if (::herobrineManager.isInitialized) herobrineManager.runFixRoutine()
        if (::bossBarManager.isInitialized) bossBarManager.clearAllBars()
    }
}