package com.federatedskyblock.watchdog.inventory

import com.federatedskyblock.watchdog.CraftGridItem
import com.federatedskyblock.watchdog.CraftRequest
import com.federatedskyblock.watchdog.CraftResponse
import com.federatedskyblock.watchdog.LedgerClient
import com.federatedskyblock.watchdog.Outcome
import com.federatedskyblock.watchdog.Watchdog
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import net.kyori.adventure.text.format.TextDecoration
import org.bukkit.Material
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.inventory.InventoryClickEvent
import org.bukkit.event.inventory.InventoryDragEvent
import org.bukkit.event.inventory.InventoryType
import org.bukkit.event.server.ServerLoadEvent
import org.bukkit.inventory.CraftingInventory
import org.bukkit.inventory.CraftingRecipe
import org.bukkit.inventory.ItemStack

/**
 * Makes central the **sole** crafting authority. The island server's own crafting recipes are removed
 * on load ([ServerLoadEvent]), so vanilla never computes a result or fires `CraftItemEvent`; the
 * watchdog drives the whole crafting UI by talking to central:
 *
 *   * **preview** — whenever the crafting grid changes, ask central (`commit=false`) what it makes and
 *     whether the player can afford it, and put that item in the result slot. Central returns a
 *     **barrier** when there's no recipe or the ingredients aren't tracked; we show that barrier but
 *     it can't be taken.
 *   * **take** — when the player clicks the result slot, cancel the vanilla pickup and ask central to
 *     actually apply the craft (`commit=true`): it burns the ingredients and mints the result in the
 *     ledger. Only then do we consume the grid and hand over the result.
 *
 * So the island never decides a craft: it can't fabricate a result (central derives it from its own
 * recipe), and it can't craft from items the player doesn't own (central checks the ledger).
 *
 * Scope/limits (first pass): vanilla shaped/shapeless crafting only. Crafting **remainders** (empty
 * buckets from cake, …) aren't credited back yet. The result is given into the inventory rather than
 * the cursor. Preview calls central on each grid change (only while the grid is non-empty).
 */
class CraftTracker(
    private val plugin: Watchdog,
    private val client: LedgerClient,
    private val sessions: SessionRegistry,
    private val reporter: InventoryReporter,
) : Listener {

    private val logEvents: Boolean get() = plugin.config.getBoolean("inventory.log-events", true)
    private val clearRecipes: Boolean get() = plugin.config.getBoolean("inventory.clear-recipes", true)

    /**
     * Remove the server's **crafting** recipes once everything has loaded, so central is the only
     * crafting authority (vanilla no longer computes a result or fires `CraftItemEvent`). Only
     * shaped/shapeless crafting is removed — smelting, smithing, stonecutting, … stay vanilla until
     * they're proxied too, so those stations keep working.
     */
    @EventHandler
    fun onServerLoad(event: ServerLoadEvent) {
        if (!clearRecipes) return
        val toRemove = ArrayList<org.bukkit.NamespacedKey>()
        val it = plugin.server.recipeIterator()
        while (it.hasNext()) {
            val recipe = it.next()
            if (recipe is CraftingRecipe) toRemove.add(recipe.key)
        }
        toRemove.forEach { plugin.server.removeRecipe(it) }
        plugin.logger.info("[craft] removed ${toRemove.size} crafting recipe(s); crafting is fully proxied by central")
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onClick(event: InventoryClickEvent) {
        val inv = event.view.topInventory as? CraftingInventory ?: return
        val player = event.whoClicked as? Player ?: return

        if (event.slotType == InventoryType.SlotType.RESULT) {
            // Taking the result: we control granting it (central must authorize first).
            event.isCancelled = true
            handleTake(player, inv, event.isShiftClick)
            return
        }
        // A grid edit: re-preview the result a tick later, once the grid reflects the change.
        schedulePreview(player, inv)
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onDrag(event: InventoryDragEvent) {
        val inv = event.view.topInventory as? CraftingInventory ?: return
        val player = event.whoClicked as? Player ?: return
        // Never let the preview/result slot (raw 0) be dragged onto.
        if (0 in event.rawSlots) {
            event.isCancelled = true
            return
        }
        schedulePreview(player, inv)
    }

    private fun schedulePreview(player: Player, inv: CraftingInventory) {
        plugin.server.scheduler.runTaskLater(plugin, Runnable { preview(player, inv) }, 1L)
    }

    /** Asks central what the current grid makes and shows it (or a barrier) in the result slot. */
    private fun preview(player: Player, inv: CraftingInventory) {
        if (player.openInventory.topInventory !== inv) return
        val grid = gridItems(inv)
        if (grid.isEmpty()) {
            inv.result = null
            return
        }
        val token = sessions.tokenFor(player.uniqueId)
        if (token == null) {
            inv.result = barrier("Couldn't verify your session")
            return
        }
        val shape = gridShape(inv)
        val request = CraftRequest(shape.width, shape.height, shape.cells, 1, false)
        plugin.server.scheduler.runTaskAsynchronously(plugin, Runnable {
            val outcome = client.craft(request, token)
            plugin.server.scheduler.runTask(plugin, Runnable {
                if (player.openInventory.topInventory !== inv) return@Runnable
                if (gridItems(inv).isEmpty()) { inv.result = null; return@Runnable }
                inv.result = previewItem(outcome)
                player.updateInventory()
            })
        })
    }

    /**
     * The result-slot item to display for a preview outcome, or `null` to leave the slot empty. Central
     * distinguishes three cases: the real result (a recipe matched and the player can afford it); a
     * **barrier** (a recipe matched but the player is missing tracked ingredients); and **air** (the
     * grid forms no recipe at all) — air shows nothing, not a barrier.
     */
    private fun previewItem(outcome: Outcome<CraftResponse>): ItemStack? = when (outcome) {
        is Outcome.Err -> barrier("Server unreachable")
        is Outcome.Ok -> {
            val r = outcome.value
            when {
                r.resultId == AIR_ID -> null // no recipe — empty slot, not a barrier
                r.authorizedCrafts > 0 && r.resultId != BARRIER_ID ->
                    ItemCodec.render(null, r.resultId, r.resultCount) ?: barrier("Unknown result")
                else -> barrier("Missing tracked ingredients")
            }
        }
    }

    /** Handles a click on the result slot: ask central to apply the craft, then grant it. */
    private fun handleTake(player: Player, inv: CraftingInventory, shift: Boolean) {
        val shown = inv.result
        if (shown == null || shown.type.isAir || shown.type == Material.BARRIER) return // nothing to take
        val grid = gridItems(inv)
        if (grid.isEmpty()) return
        val token = sessions.tokenFor(player.uniqueId) ?: return

        val requested = if (shift) grid.minOf { it.amount } else 1
        val shape = gridShape(inv)
        val request = CraftRequest(shape.width, shape.height, shape.cells, requested, true)
        if (logEvents) plugin.logger.info("[craft] take: proxying ${requested}x for ${player.name}")
        plugin.server.scheduler.runTaskAsynchronously(plugin, Runnable {
            val outcome = client.craft(request, token)
            plugin.server.scheduler.runTask(plugin, Runnable { grant(player, inv, token, outcome) })
        })
    }

    private fun grant(player: Player, inv: CraftingInventory, actorToken: String, outcome: Outcome<CraftResponse>) {
        if (player.openInventory.topInventory !== inv) {
            plugin.logger.info("[craft] grid closed before authorization; nothing crafted")
            return
        }
        when (outcome) {
            is Outcome.Err -> player.sendMessage(Component.text("Couldn't reach the server to craft; try again.", NamedTextColor.RED))
            is Outcome.Ok -> {
                val r = outcome.value
                if (r.resultId == AIR_ID) return // no recipe — nothing to craft, no message
                if (r.authorizedCrafts <= 0 || r.resultId == BARRIER_ID) {
                    player.sendMessage(Component.text("Craft denied: those ingredients aren't tracked.", NamedTextColor.RED))
                    return
                }
                val result = ItemCodec.render(null, r.resultId, r.resultCount)
                if (result == null) {
                    plugin.logger.warning("[craft] central returned unrenderable result ${r.resultId}")
                    return
                }
                consumeGrid(inv, r.authorizedCrafts)
                giveResult(player, result, r.authorizedCrafts * r.resultCount, actorToken)
                preview(player, inv) // refresh the result slot for the now-reduced grid
                player.updateInventory()
                if (logEvents) plugin.logger.info("[craft] granted ${r.authorizedCrafts}x ${r.resultId} to ${player.name}")
            }
        }
    }

    /** The non-empty stacks in the crafting matrix. */
    private fun gridItems(inv: CraftingInventory): List<ItemStack> =
        inv.matrix.filterNotNull().filter { !it.type.isAir && it.amount > 0 }

    /** A row-major, position-preserving snapshot of the crafting matrix for central. The matrix is a
     *  2×2 (inventory) or 3×3 (table) square; empty slots become `null` so central sees the shape. */
    private data class GridShape(val width: Int, val height: Int, val cells: List<CraftGridItem?>)

    private fun gridShape(inv: CraftingInventory): GridShape {
        val matrix = inv.matrix
        val side = if (matrix.size == 4) 2 else 3
        val cells = matrix.map { stack ->
            if (stack == null || stack.type.isAir || stack.amount <= 0) null
            else CraftGridItem(ItemCodec.encodeIdentity(stack))
        }
        return GridShape(side, side, cells)
    }

    /** Removes [crafts] from each occupied grid slot (one per craft), as vanilla crafting would. */
    private fun consumeGrid(inv: CraftingInventory, crafts: Int) {
        val matrix = inv.matrix
        for (i in matrix.indices) {
            val stack = matrix[i] ?: continue
            if (stack.type.isAir) continue
            val remaining = stack.amount - crafts
            matrix[i] = if (remaining <= 0) null else stack.clone().also { it.amount = remaining }
        }
        inv.matrix = matrix
    }

    /**
     * Gives [total] of the result to the player. Central already credited all [total] to the player's
     * ledger inventory, so anything that doesn't fit and is dropped is reported back as a `self ->
     * ground` move — otherwise a later pickup of the dropped stack would be rejected and destroyed.
     */
    private fun giveResult(player: Player, result: ItemStack, total: Int, actorToken: String) {
        if (total <= 0) return
        val stack = result.clone().also { it.amount = total }
        val leftover = player.inventory.addItem(stack)
        for (drop in leftover.values) {
            player.world.dropItem(player.location, drop)
            reporter.enqueue(
                Transfer(
                    itemBytes = ItemCodec.encodeIdentity(drop),
                    amount = drop.amount,
                    from = InventoryId.SELF,
                    to = InventoryId.GROUND,
                    fromSlot = null,
                    toSlot = null,
                    actorToken = actorToken,
                    actorId = player.uniqueId,
                    maxStackSize = drop.maxStackSize,
                    label = ItemCodec.describe(drop),
                ),
            )
        }
    }

    /** A barrier item shown in the result slot to mean "can't craft this", with a reason. */
    private fun barrier(reason: String): ItemStack {
        val stack = ItemStack(Material.BARRIER)
        stack.editMeta { meta ->
            meta.displayName(
                Component.text("✗ $reason", NamedTextColor.RED).decoration(TextDecoration.ITALIC, false),
            )
        }
        return stack
    }

    private companion object {
        const val BARRIER_ID = "minecraft:barrier"
        const val AIR_ID = "minecraft:air"
    }
}
