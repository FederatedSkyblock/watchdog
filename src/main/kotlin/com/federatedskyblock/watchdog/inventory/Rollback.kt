package com.federatedskyblock.watchdog.inventory

import com.federatedskyblock.watchdog.Watchdog
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import org.bukkit.block.Container
import org.bukkit.entity.Item
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack
import java.util.UUID

/**
 * Undoes the transfers central rejected. Central verifies every reported movement against its ledger;
 * a movement whose source didn't actually hold the items (a dupe / untracked stack) is **not** applied
 * and its index comes back in the response. Since the move already happened in-game, "rolling back"
 * means **destroying** the offending items where they landed and telling the player.
 *
 * Destruction edits live inventories / blocks and messages players, so it all runs on the **main
 * thread** ([applyRejections] hops there from the reporter's async flush). Best-effort: by the time
 * the verdict arrives the player may have moved the items, the chest may be gone, or the player may be
 * offline — each case is logged and skipped rather than chased.
 */
class Rollback(private val plugin: Watchdog) {

    /**
     * Schedules destruction of the rejected items, then notifies each affected player. Each
     * [Rejection] names a transfer by its index into [batch] (the exact list of [Transfer]s sent to
     * central, so the index maps straight back to its movement) and **how much** to destroy — which
     * may be less than the transfer's amount when only part of a stack was untracked. No-op when
     * nothing was rejected.
     */
    fun applyRejections(batch: List<Transfer>, rejected: List<Rejection>) {
        if (rejected.isEmpty()) return
        plugin.server.scheduler.runTask(plugin, Runnable { run(batch, rejected) })
    }

    private fun run(batch: List<Transfer>, rejected: List<Rejection>) {
        val perPlayer = HashMap<UUID, MutableList<RolledBack>>()
        for (rejection in rejected) {
            val transfer = batch.getOrNull(rejection.index) ?: continue
            if (rejection.amount <= 0) continue
            destroy(transfer, rejection.amount)
            transfer.actorId?.let {
                perPlayer.getOrPut(it) { mutableListOf() }.add(RolledBack(transfer.label, rejection.amount, rejection.reason))
            }
        }
        for ((playerId, items) in perPlayer) {
            val player = plugin.server.getPlayer(playerId) ?: continue
            notify(player, items)
        }
    }

    /** Destroys [amount] of [transfer]'s item at its destination (where the items physically ended up). */
    private fun destroy(transfer: Transfer, amount: Int) {
        val stack = ItemCodec.decodeIdentity(transfer.itemBytes)?.also { it.amount = amount }
        if (stack == null) {
            plugin.logger.warning("[inv] rollback: can't rebuild ${transfer.label} to destroy it")
            return
        }

        when (transfer.to.kind) {
            // Picked up / taken from a chest: the items are now in the player's inventory.
            InventoryKind.SELF -> {
                val player = transfer.actorId?.let { plugin.server.getPlayer(it) }
                if (player == null) {
                    plugin.logger.warning("[inv] rollback: actor offline; can't destroy ${amount}x ${transfer.label}")
                    return
                }
                report(transfer, amount, player.inventory.removeItem(stack).isEmpty())
            }

            // Placed into a container (chest, barrel, furnace, …): the items are now in it.
            InventoryKind.CONTAINER -> {
                val loc = InventoryId.parseContainer(transfer.to.locator)
                val world = loc?.let { plugin.server.getWorld(it.world) }
                val container = world?.getBlockAt(loc.x, loc.y, loc.z)?.state as? Container
                if (container == null) {
                    plugin.logger.warning("[inv] rollback: no container at ${transfer.to.locator}; can't destroy ${amount}x ${transfer.label}")
                    return
                }
                report(transfer, amount, InventoryId.contentsOf(container).removeItem(stack).isEmpty())
            }

            // A rejected drop / chest-break sent the items to the ground: destroy the loose item
            // entities holding them (best-effort across the island's worlds).
            InventoryKind.GROUND -> {
                val destroyed = destroyGroundItems(stack, amount)
                report(transfer, amount, destroyed >= amount)
            }
        }
    }

    /**
     * Destroys up to [amount] of items matching [template] from loose ground item entities across the
     * server's worlds (the ground pool is per-island, not per-world). Matches NBT-accurately via
     * [ItemStack.isSimilar]; shrinks a partially-consumed stack rather than over-deleting. Returns how
     * many it actually destroyed.
     */
    private fun destroyGroundItems(template: ItemStack, amount: Int): Int {
        var remaining = amount
        for (world in plugin.server.worlds) {
            if (remaining <= 0) break
            for (entity in world.getEntitiesByClass(Item::class.java)) {
                if (remaining <= 0) break
                val stack = entity.itemStack
                if (stack.type.isAir || !stack.isSimilar(template)) continue
                if (stack.amount <= remaining) {
                    remaining -= stack.amount
                    entity.remove()
                } else {
                    stack.amount -= remaining
                    entity.itemStack = stack
                    remaining = 0
                }
            }
        }
        return amount - remaining
    }

    private fun report(transfer: Transfer, amount: Int, fullyRemoved: Boolean) {
        if (fullyRemoved) {
            plugin.logger.info("[inv] rollback: destroyed ${amount}x ${transfer.label} at ${transfer.to}")
        } else {
            plugin.logger.warning("[inv] rollback: couldn't fully destroy ${amount}x ${transfer.label} at ${transfer.to} (items already moved?)")
        }
    }

    private fun notify(player: Player, items: List<RolledBack>) {
        var message: Component = Component.text("⚠ ", NamedTextColor.RED)
            .append(Component.text("${items.size} item movement(s) were rolled back:", NamedTextColor.RED))
        for (item in items) {
            message = message.append(Component.newline())
                .append(Component.text("  • ${item.amount}× ${item.label}", NamedTextColor.GRAY))
            if (item.reason.isNotEmpty()) {
                message = message
                    .append(Component.text(" — ", NamedTextColor.DARK_GRAY))
                    .append(Component.text(item.reason, NamedTextColor.DARK_GRAY))
            }
        }
        player.sendMessage(message)
    }

    /** An item amount destroyed for one player, for the summary message. */
    private data class RolledBack(val label: String, val amount: Int, val reason: String)
}

/** Central's verdict on one transfer: destroy [amount] of the item at index [index] in the sent batch,
 *  with a human-readable [reason] to surface to the player. */
data class Rejection(val index: Int, val amount: Int, val reason: String = "")
