package com.federatedskyblock.watchdog

import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.player.PlayerCommandPreprocessEvent
import org.bukkit.event.player.PlayerJoinEvent
import org.bukkit.event.player.PlayerMoveEvent
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.plugin.java.JavaPlugin
import java.util.UUID

class Watchdog : JavaPlugin(), Listener {

    /** Players currently held in the "island is initializing" lock (frozen, no commands). */
    private val frozen = HashSet<UUID>()

    private val initMessage =
        Component.text("Your island is being initialized. Please wait", NamedTextColor.YELLOW)

    override fun onEnable() {
        server.pluginManager.registerEvents(this, this)
        // Anyone already online when the plugin (re)loads gets locked too.
        server.onlinePlayers.forEach(::freeze)
    }

    override fun onDisable() {
        server.onlinePlayers.forEach(::unfreeze)
        frozen.clear()
    }

    // --- Lock players on connect -----------------------------------------------------------------

    @EventHandler
    fun onJoin(event: PlayerJoinEvent) {
        freeze(event.player)
    }

    @EventHandler
    fun onQuit(event: PlayerQuitEvent) {
        frozen.remove(event.player.uniqueId)
    }

    /**
     * Freeze the player where they are (in the void world) and tell them their island is being set
     * up. Gravity is disabled and they are put into a stationary hover so they don't fall through
     * the void; head rotation is still allowed (see [onMove]). Call [unfreeze] once the island is
     * ready to release them.
     */
    private fun freeze(player: Player) {
        frozen.add(player.uniqueId)
        player.isInvulnerable = true
        player.setGravity(false)
        player.allowFlight = true
        player.isFlying = true
        player.walkSpeed = 0f
        player.flySpeed = 0f
        player.sendMessage(initMessage)
    }

    private fun unfreeze(player: Player) {
        frozen.remove(player.uniqueId)
        player.isInvulnerable = false
        player.setGravity(true)
        player.isFlying = false
        player.allowFlight = false
        player.walkSpeed = 0.2f
        player.flySpeed = 0.1f
    }

    // --- Enforce the lock ------------------------------------------------------------------------

    /** Cancel any positional movement while frozen, but keep head rotation responsive. */
    @EventHandler(priority = EventPriority.LOWEST)
    fun onMove(event: PlayerMoveEvent) {
        if (event.player.uniqueId !in frozen) return
        val from = event.from
        val to = event.to
        if (from.x != to.x || from.y != to.y || from.z != to.z) {
            event.to = from.clone().apply {
                yaw = to.yaw
                pitch = to.pitch
            }
        }
    }

    /** Block every command a frozen player tries to run. */
    @EventHandler(priority = EventPriority.LOWEST)
    fun onCommand(event: PlayerCommandPreprocessEvent) {
        if (event.player.uniqueId !in frozen) return
        event.isCancelled = true
        event.player.sendMessage(initMessage)
    }
}
