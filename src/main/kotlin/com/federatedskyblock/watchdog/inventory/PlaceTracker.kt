package com.federatedskyblock.watchdog.inventory

import com.federatedskyblock.watchdog.LedgerClient
import com.federatedskyblock.watchdog.Outcome
import com.federatedskyblock.watchdog.PlaceRequest
import com.federatedskyblock.watchdog.Watchdog
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import org.bukkit.GameMode
import org.bukkit.Material
import org.bukkit.block.Block
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.block.BlockPlaceEvent
import org.bukkit.inventory.ItemStack

/**
 * Verifies every block a player places against their tracked ledger. Placing a block removes the item
 * from the player's inventory and turns it into world geometry no inventory holds, so it's a **verified
 * pure debit**: we ask central (`POST /block/place`, player-authenticated) whether the player actually
 * owns the block. If yes, central debits one from their ledger (a later mine mints it back fresh from
 * the loot table — no dupe). If no — an untracked / duped block — central rejects and we **roll the
 * placement back**: un-place the block (set it to air, no drop) and remove the placed block from the
 * player's inventory, destroying the offending item exactly like a rejected transfer.
 *
 * Optimistic, like the transfer path: the placement happens in-game immediately and the verdict comes
 * back a moment later (off-thread HTTP, rollback on the main thread). Best-effort: if central is
 * unreachable we *don't* roll back (fail open — the block stays, like a dropped transfer batch).
 *
 * Scope/limits (first pass): only a survival player place is verified (creative places cost nothing).
 * Multi-block placements (beds, doors) fire `BlockMultiPlaceEvent` and aren't covered yet; bucket /
 * fluid placement isn't a `BlockPlaceEvent` and is out of scope.
 */
class PlaceTracker(
    private val plugin: Watchdog,
    private val client: LedgerClient,
    private val sessions: SessionRegistry,
) : Listener {

    private val logEvents: Boolean get() = plugin.config.getBoolean("inventory.log-events", true)
    private val trackPlacing: Boolean get() = plugin.config.getBoolean("inventory.track-placing", true)

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onBlockPlace(event: BlockPlaceEvent) {
        if (!trackPlacing) return
        val player = event.player
        if (player.gameMode == GameMode.CREATIVE) return
        val item = event.itemInHand
        if (item.type.isAir) return
        val token = sessions.tokenFor(player.uniqueId) ?: return

        val block = event.blockPlaced
        val request = PlaceRequest(
            itemBytes = ItemCodec.encodeIdentity(item),
            maxStackSize = item.maxStackSize,
            world = block.world.name,
            x = block.x,
            y = block.y,
            z = block.z,
            blockData = block.blockData.asString,
        )
        val label = ItemCodec.describe(item)
        if (logEvents) plugin.logger.info("[place] ${item.type.key} by ${player.name}")

        plugin.server.scheduler.runTaskAsynchronously(plugin, Runnable {
            val outcome = client.place(request, token)
            plugin.server.scheduler.runTask(plugin, Runnable {
                when (outcome) {
                    is Outcome.Err ->
                        plugin.logger.warning("[place] central unreachable; not verified, block kept (${outcome.message})")
                    is Outcome.Ok ->
                        if (!outcome.value.accepted) rollback(player, block, item, label, outcome.value.reason)
                }
            })
        })
    }

    /**
     * Undoes a rejected placement: un-places the block (set to air, which drops nothing) and removes
     * the placed block from the player's inventory — purging the untracked item from the game, the same
     * "rollback = destroy" rule as a rejected transfer.
     */
    private fun rollback(player: Player, block: Block, item: ItemStack, label: String, reason: String?) {
        if (!block.type.isAir) block.type = Material.AIR
        val one = item.clone().also { it.amount = 1 }
        player.inventory.removeItem(one)
        val why = reason ?: "this block isn't in your tracked inventory"
        if (logEvents) plugin.logger.info("[place] rolled back $label for ${player.name}: $why")
        player.sendMessage(
            Component.text("⚠ Placement rolled back — ", NamedTextColor.RED)
                .append(Component.text(why, NamedTextColor.GRAY)),
        )
    }
}
