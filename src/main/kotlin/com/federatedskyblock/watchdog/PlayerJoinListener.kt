package com.federatedskyblock.watchdog

import com.federatedskyblock.watchdog.inventory.ItemCodec
import com.federatedskyblock.watchdog.inventory.SessionRegistry
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import net.kyori.adventure.text.format.TextDecoration
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.Listener
import org.bukkit.event.player.PlayerJoinEvent
import org.bukkit.event.player.PlayerQuitEvent

/**
 * Gates and routes players when they join. Two jobs:
 *
 *  1. **Session gate.** A player may only be here if the lobby transferred them with a valid
 *     island-session token (stashed in a transfer cookie). We read that cookie, have central verify
 *     it belongs to this island/owner and is unexpired & unrevoked, and **kick anyone without a valid
 *     session** — so the island can't be joined directly, bypassing the network. A verified token is
 *     stored in [SessionRegistry] so the inventory tracker can attribute the player's movements.
 *
 *  2. **Send them to their island.** The vanilla overworld here is an inert void world, so a valid
 *     player is run through BSkyBlock's own "island go" command (a command *label*, no leading slash)
 *     one tick later — deferring avoids the spawn-placement race that can override an immediate
 *     teleport during [PlayerJoinEvent].
 *
 * The cookie read and the verify call are both asynchronous, so the gate resolves a moment after
 * join; the player is teleported (or kicked) once it does.
 */
class PlayerJoinListener(
    private val plugin: Watchdog,
    private val sessions: SessionRegistry,
) : Listener {

    private val requireSession: Boolean get() = plugin.config.getBoolean("session.require", true)
    private val ledger = LedgerClient(plugin)

    @EventHandler
    fun onJoin(event: PlayerJoinEvent) {
        val player = event.player

        // retrieveCookie is a real round-trip to the client, so it resolves asynchronously.
        player.retrieveCookie(SessionCookie.KEY).whenComplete { bytes, error ->
            if (error != null) {
                plugin.logger.warning("[session] failed to read session cookie for ${player.name}: ${error.message}")
            }
            val token = bytes?.takeIf { it.isNotEmpty() }?.let { String(it, Charsets.UTF_8) }

            // Verify off the main thread (blocking HTTP), then act on the main thread.
            plugin.server.scheduler.runTaskAsynchronously(plugin, Runnable {
                val result = SessionValidator.validate(plugin, token)
                plugin.server.scheduler.runTask(plugin, Runnable { admit(player, token, result) })
            })
        }
    }

    /** Acts on the verify outcome on the main thread: store + teleport, or kick. */
    private fun admit(player: Player, token: String?, result: SessionValidator.Result) {
        if (!player.isOnline) return

        when (result) {
            SessionValidator.Result.VALID -> {
                sessions.put(player.uniqueId, token!!)
                plugin.logger.info("[session] ${player.name} joined with a valid session.")
                proceedToIsland(player)
            }

            SessionValidator.Result.INVALID -> {
                if (requireSession) {
                    plugin.logger.info("[session] kicking ${player.name}: no valid session token.")
                    player.kick(NO_SESSION_MESSAGE)
                } else {
                    plugin.logger.warning("[session] ${player.name} has no valid session, but session.require is off; allowing.")
                    token?.let { sessions.put(player.uniqueId, it) }
                    proceedToIsland(player)
                }
            }

            SessionValidator.Result.ERROR -> {
                if (requireSession) {
                    plugin.logger.warning("[session] kicking ${player.name}: could not verify session with central.")
                    player.kick(VERIFY_FAILED_MESSAGE)
                } else {
                    token?.let { sessions.put(player.uniqueId, it) }
                    proceedToIsland(player)
                }
            }
        }
    }

    /**
     * Rebuilds the player's inventory from central's ledger, then sends them to their island. Central
     * stores no playerdata, so the ledger is the authoritative record of the player's items; we fetch
     * it (off-thread) and overwrite the live inventory (main thread) before teleporting. Setting items
     * directly fires no inventory events, so the tracker doesn't mistake the restore for new movements.
     */
    private fun proceedToIsland(player: Player) {
        plugin.server.scheduler.runTaskAsynchronously(plugin, Runnable {
            val outcome = ledger.fetchPlayerInventory(player.uniqueId)
            plugin.server.scheduler.runTask(plugin, Runnable {
                if (!player.isOnline) return@Runnable
                restoreInventory(player, outcome)
                player.performCommand("island go")
            })
        })
    }

    /** Overwrites [player]'s inventory with the ledger contents (main thread). */
    private fun restoreInventory(player: Player, outcome: Outcome<PlayerInventoryResponse>) {
        when (outcome) {
            is Outcome.Err ->
                // Leave whatever the player has rather than wiping it on a transient central error.
                plugin.logger.warning("[inv] couldn't restore ${player.name}'s inventory: ${outcome.message}")
            is Outcome.Ok -> {
                val items = outcome.value.items
                val inv = player.inventory
                inv.clear()
                val size = inv.storageContents.size
                var total = 0
                for (item in items) {
                    val stack = ItemCodec.render(item.itemBytes, item.itemId, item.quantity) ?: continue
                    // Restore to the exact slot central recorded; out-of-range falls back to addItem.
                    if (item.slot in 0 until size) inv.setItem(item.slot, stack) else inv.addItem(stack)
                    total += item.quantity
                }
                plugin.logger.info("[inv] restored ${player.name}'s inventory from ledger (${items.size} stack(s), $total item(s)).")
            }
        }
    }

    @EventHandler
    fun onQuit(event: PlayerQuitEvent) {
        sessions.remove(event.player.uniqueId)
    }

    private companion object {
        // Built with `Component.text(...).append(...)` rather than the `Component.text()` *builder*:
        // the builder's `build()` return type differs between the Paper API we compile against and the
        // runtime's bundled Adventure, which throws NoSuchMethodError at class load. These factory +
        // append calls return `Component` and exist in both.

        /** Shown to a player who arrived without a valid session (i.e. not via the lobby). */
        val NO_SESSION_MESSAGE: Component =
            Component.text("FederatedSkyblock", NamedTextColor.AQUA, TextDecoration.BOLD)
                .append(Component.newline())
                .append(Component.newline())
                .append(Component.text("You can't join an island server directly.", NamedTextColor.RED))
                .append(Component.newline())
                .append(Component.text("Please connect through the main lobby", NamedTextColor.GRAY))
                .append(Component.newline())
                .append(Component.text("and use ", NamedTextColor.GRAY))
                .append(Component.text("/island", NamedTextColor.YELLOW))
                .append(Component.text(" to reach your island.", NamedTextColor.GRAY))

        /** Shown when central couldn't be reached to confirm the session (fail closed). */
        val VERIFY_FAILED_MESSAGE: Component =
            Component.text("FederatedSkyblock", NamedTextColor.AQUA, TextDecoration.BOLD)
                .append(Component.newline())
                .append(Component.newline())
                .append(Component.text("Couldn't verify your session right now.", NamedTextColor.RED))
                .append(Component.newline())
                .append(Component.text("Please rejoin from the lobby in a moment.", NamedTextColor.GRAY))
    }
}
