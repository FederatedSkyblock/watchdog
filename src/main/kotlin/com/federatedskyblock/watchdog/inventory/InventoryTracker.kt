package com.federatedskyblock.watchdog.inventory

import com.federatedskyblock.watchdog.Watchdog
import org.bukkit.block.Block
import org.bukkit.block.Container
import org.bukkit.entity.Item
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.block.BlockExplodeEvent
import org.bukkit.event.entity.EntityExplodeEvent
import org.bukkit.event.entity.EntityPickupItemEvent
import org.bukkit.event.entity.EntityRemoveEvent
import org.bukkit.event.entity.PlayerDeathEvent
import org.bukkit.event.inventory.InventoryAction
import org.bukkit.event.inventory.InventoryClickEvent
import org.bukkit.event.inventory.InventoryDragEvent
import org.bukkit.event.inventory.InventoryMoveItemEvent
import org.bukkit.event.player.PlayerDropItemEvent
import org.bukkit.inventory.ItemStack
import java.util.UUID

/**
 * Captures item movements from Bukkit events and turns each into a [Transfer] handed to the
 * [InventoryReporter]. v1 covers ground pickup/drop and chest <-> player moves.
 *
 * Each movement is computed *per event* from the event's action and slots, so central receives the
 * exact `from -> to` of every interaction (the future validator vets whether each was legitimate;
 * for now central just applies them). Handlers run at [EventPriority.MONITOR] with
 * `ignoreCancelled = true`: the action's cancellation state is final, while `currentItem`/`cursor`
 * still hold the pre-application values we need to read.
 *
 * Movements are reported *relative to the acting player*: their own inventory is [InventoryId.SELF]
 * (central resolves it to that player from the attached session token), so the server never names the
 * player. Each movement carries the actor's session JWT (looked up in [SessionRegistry]); system
 * movements with no player (explosions) carry none.
 *
 * The cursor (the stack "in hand" while an inventory is open) is treated as part of the player's
 * inventory. That collapses the messy click matrix to one rule: a movement only matters to the
 * ledger when it crosses the chest boundary, so chest-slot reads are `container -> self` and
 * cursor/hotbar writes into the chest are `self -> container`; everything purely within the player
 * area (including cursor shuffling) is a no-op.
 *
 * Known v1 approximations (the later reconcile pass is the backstop): reported amounts assume the
 * full intended move succeeds (a shift-click/place into a nearly-full destination may move less), and
 * `COLLECT_TO_CURSOR` (double-click gather) is logged but not attributed.
 */
class InventoryTracker(
    private val plugin: Watchdog,
    private val reporter: InventoryReporter,
    private val sessions: SessionRegistry,
) : Listener {

    private val logEvents: Boolean get() = plugin.config.getBoolean("inventory.log-events", true)
    private val reportRemovals: Boolean get() = plugin.config.getBoolean("inventory.report-removals", true)

    /** Track hopper/dropper/dispenser auto-moves. High-frequency (a hopper can move every tick), so it
     *  can flood central on busy redstone farms — toggle off if that becomes a problem. */
    private val trackAutomation: Boolean get() = plugin.config.getBoolean("inventory.track-automation", true)

    /**
     * Per-player server tick at which we recorded a drop from an inventory click. A GUI drop (Q on a
     * slot, or click-outside with an item on the cursor) fires *both* [InventoryClickEvent] and a
     * follow-up [PlayerDropItemEvent] in the same tick for the same item. We record the click (which
     * knows the true source — a chest slot or the player) and use this to suppress the duplicate
     * [PlayerDropItemEvent]. A plain hotbar Q-drop in the world fires only the latter, so it is not
     * suppressed.
     */
    private val clickDropTick = HashMap<UUID, Int>()

    // --- Ground <-> player -------------------------------------------------

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onPickup(event: EntityPickupItemEvent) {
        val player = event.entity as? Player ?: return
        val stack = event.item.itemStack
        capture("PICKUP", stack, stack.amount, InventoryId.GROUND, InventoryId.SELF, player)
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onDrop(event: PlayerDropItemEvent) {
        // Skip the drop the inventory-click handler already recorded this tick (see clickDropTick).
        if (clickDropTick[event.player.uniqueId] == plugin.server.currentTick) return
        val stack = event.itemDrop.itemStack
        // A world drop (Q) ejects the held item, so its source is the held hotbar slot.
        capture("DROP", stack, stack.amount, InventoryId.SELF, InventoryId.GROUND, event.player,
            fromSlot = event.player.inventory.heldItemSlot)
    }

    // --- Item destruction (leaves a tracked inventory for good) -----------

    /**
     * A player dies: the items that drop leave their inventory. We debit those (player -> ground); if
     * they're later picked up, the pickup re-credits, and if they despawn the debit already stands.
     * `keepInventory` yields no drops, so nothing is debited (the items stay). Death drops do not fire
     * [PlayerDropItemEvent], so there's no double count.
     */
    @EventHandler(priority = EventPriority.MONITOR)
    fun onDeath(event: PlayerDeathEvent) {
        val player = event.entity
        for (stack in event.drops) {
            capture("DEATH", stack, stack.amount, InventoryId.SELF, InventoryId.GROUND, player)
        }
    }

    // A container broken by a **player** is handled by the mine proxy now: the watchdog cancels the
    // vanilla drop and central (which knows the container's contents from its own ledger) moves them to
    // the ground pool and returns them to spawn (see MineTracker / `/block/mine`). So there is no
    // `onBlockBreak` container debit here — that would double-count with central. Explosions have no
    // mine proxy, so they keep debiting their contents below.

    /** Containers destroyed by an entity explosion (creeper, TNT, …): debit each chest's contents. */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onEntityExplode(event: EntityExplodeEvent) {
        for (block in event.blockList()) debitContainerBlock(block, "EXPLODE", actor = null)
    }

    /** Containers destroyed by a block explosion (e.g. a bed/respawn anchor): debit their contents. */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onBlockExplode(event: BlockExplodeEvent) {
        for (block in event.blockList()) debitContainerBlock(block, "EXPLODE", actor = null)
    }

    /**
     * A ground item entity is removed for good (despawn timer, fell into the void, cleared by a
     * plugin like clearlag, destroyed by an explosion/fire, …). These are *ground* items with no
     * tracked source, so this changes no inventory total; it's reported to central as a removal event
     * carrying the cause, purely for the audit stream. Causes that aren't destruction — `PICKUP`
     * (handled as a transfer), `MERGE` (still exists), `UNLOAD` (persists on disk) — are ignored.
     */
    @EventHandler(priority = EventPriority.MONITOR)
    fun onEntityRemove(event: EntityRemoveEvent) {
        if (!reportRemovals) return
        val item = event.entity as? Item ?: return
        if (event.cause !in DESTRUCTION_CAUSES) return
        val stack = item.itemStack
        if (stack.type.isAir || stack.amount <= 0) return

        val removal = Removal(
            itemBytes = ItemCodec.encodeIdentity(stack),
            amount = stack.amount,
            cause = event.cause.name,
            maxStackSize = stack.maxStackSize,
            label = ItemCodec.describe(stack),
        )
        if (logEvents) plugin.logger.info("[inv] REMOVE  ${removal.render()}")
        reporter.enqueue(removal)
    }

    // --- Chest <-> player (clicks) ----------------------------------------

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onClick(event: InventoryClickEvent) {
        val player = event.whoClicked as? Player ?: return
        val containerId = InventoryId.ofContainer(event.view.topInventory)
        val topSize = event.view.topInventory.size
        val inTop = event.rawSlot in 0 until topSize

        when (event.action) {
            InventoryAction.NOTHING, InventoryAction.UNKNOWN -> return

            // Dropping through the inventory UI (Q on a slot, or click outside the window). This also
            // fires a follow-up PlayerDropItemEvent in the same tick; we record it here (knowing the
            // true source) and mark the tick so onDrop suppresses the duplicate.
            InventoryAction.DROP_ALL_CURSOR, InventoryAction.DROP_ONE_CURSOR -> {
                val cursor = event.cursor
                val amount = if (event.action == InventoryAction.DROP_ONE_CURSOR) 1 else cursor.amount
                clickDropTick[player.uniqueId] = plugin.server.currentTick
                capture("DROP_CURSOR", cursor, amount, InventoryId.SELF, InventoryId.GROUND, player)
            }
            InventoryAction.DROP_ALL_SLOT, InventoryAction.DROP_ONE_SLOT -> {
                val current = event.currentItem ?: return
                val amount = if (event.action == InventoryAction.DROP_ONE_SLOT) 1 else current.amount
                val from = if (containerId != null && inTop) containerId else InventoryId.SELF
                clickDropTick[player.uniqueId] = plugin.server.currentTick
                // event.slot is the converted slot within the clicked inventory (chest or player).
                capture("DROP_SLOT", current, amount, from, InventoryId.GROUND, player, fromSlot = event.slot)
            }

            // Everything else only matters when a tracked container is open and items cross into it.
            else -> {
                if (containerId == null) return
                handleContainerClick(event, player, containerId, inTop)
            }
        }
    }

    @Suppress("DEPRECATION") // HOTBAR_MOVE_AND_READD is deprecated but still fires; we handle it.
    private fun handleContainerClick(
        event: InventoryClickEvent,
        player: Player,
        containerId: InventoryId,
        inTop: Boolean,
    ) {
        // Paper returns AIR (never null) for an empty slot/cursor; `capture` ignores AIR / zero counts.
        val current = event.currentItem ?: ItemStack.empty()
        val cursor = event.cursor
        val self = InventoryId.SELF
        // event.slot is the converted slot in the clicked inventory: the chest slot for an inTop click,
        // the player-inventory slot otherwise (matching player.inventory.getItem / storageContents).
        val slot = event.slot

        when (event.action) {
            // Shift-click moves the clicked stack to the other inventory (destination slot unknown:
            // auto-distributed, so the other side's slot is null → central merges/appends).
            InventoryAction.MOVE_TO_OTHER_INVENTORY -> {
                if (inTop) capture("SHIFT", current, current.amount, containerId, self, player, fromSlot = slot)
                else capture("SHIFT", current, current.amount, self, containerId, player, fromSlot = slot)
            }

            // Reading a chest slot onto the cursor: container[slot] -> self (cursor, null slot).
            InventoryAction.PICKUP_ALL,
            InventoryAction.PICKUP_HALF,
            InventoryAction.PICKUP_ONE,
            InventoryAction.PICKUP_SOME -> {
                if (!inTop) return
                val amount = when (event.action) {
                    InventoryAction.PICKUP_HALF -> (current.amount + 1) / 2
                    InventoryAction.PICKUP_ONE -> 1
                    InventoryAction.PICKUP_SOME ->
                        minOf(current.amount, (current.maxStackSize - cursor.amount).coerceAtLeast(0))
                    else -> current.amount
                }
                capture("PICKUP", current, amount, containerId, self, player, fromSlot = slot)
            }

            // Writing the cursor into a chest slot: self (cursor) -> container[slot].
            InventoryAction.PLACE_ALL,
            InventoryAction.PLACE_ONE,
            InventoryAction.PLACE_SOME -> {
                if (!inTop) return
                val amount = when (event.action) {
                    InventoryAction.PLACE_ONE -> 1
                    InventoryAction.PLACE_SOME ->
                        minOf(cursor.amount, (cursor.maxStackSize - current.amount).coerceAtLeast(0))
                    else -> cursor.amount
                }
                capture("PLACE", cursor, amount, self, containerId, player, toSlot = slot)
            }

            // Cursor and chest slot exchange: cursor in, slot out.
            InventoryAction.SWAP_WITH_CURSOR -> {
                if (!inTop) return
                capture("SWAP", cursor, cursor.amount, self, containerId, player, toSlot = slot)
                capture("SWAP", current, current.amount, containerId, self, player, fromSlot = slot)
            }

            // Number-key / F swap between a chest slot and a hotbar slot.
            InventoryAction.HOTBAR_SWAP, InventoryAction.HOTBAR_MOVE_AND_READD -> {
                if (!inTop) return
                val button = event.hotbarButton
                val hotbarSlot = button.takeIf { it in 0..8 }
                capture("HOTBAR", current, current.amount, containerId, self, player,
                    fromSlot = slot, toSlot = hotbarSlot)
                if (hotbarSlot != null) {
                    val hotbar = player.inventory.getItem(hotbarSlot)
                    if (hotbar != null) {
                        capture("HOTBAR", hotbar, hotbar.amount, self, containerId, player,
                            fromSlot = hotbarSlot, toSlot = slot)
                    }
                }
            }

            InventoryAction.COLLECT_TO_CURSOR ->
                plugin.logger.warning("[inv] unhandled COLLECT_TO_CURSOR on $containerId; not reported")

            else ->
                plugin.logger.warning("[inv] unhandled action ${event.action} on $containerId; not reported")
        }
    }

    // --- Chest <-> player (drags) -----------------------------------------

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onDrag(event: InventoryDragEvent) {
        val player = event.whoClicked as? Player ?: return
        val containerId = InventoryId.ofContainer(event.view.topInventory) ?: return
        val top = event.view.topInventory
        val topSize = top.size

        // newItems maps each painted raw slot to its resulting stack; the added items come from the
        // cursor (self). For the top inventory the raw slot is the chest slot, so use it directly.
        for ((rawSlot, newStack) in event.newItems) {
            if (rawSlot >= topSize) continue
            val before = top.getItem(rawSlot)?.amount ?: 0
            val added = newStack.amount - before
            if (added > 0) capture("DRAG", newStack, added, InventoryId.SELF, containerId, player, toSlot = rawSlot)
        }
    }

    // --- Shared --------------------------------------------------------------

    /**
     * Debits every stack in a tracked container [block] out to the ground, removing that container's
     * contents from the ledger. Works for any block container (chest, barrel, furnace, hopper, …); a
     * [org.bukkit.block.ShulkerBox] is skipped (its contents go back into the dropped item, not the
     * ground). For a double chest we read just this half's slots and key by the broken block's
     * coordinates, matching how the world is seeded.
     */
    private fun debitContainerBlock(block: Block, context: String, actor: Player?) {
        if (!InventoryId.isTrackedContainer(block)) return
        val container = block.state as? Container ?: return
        val containerId = InventoryId.of(block)
        val contents = InventoryId.contentsOf(container).contents
        for ((slot, stack) in contents.withIndex()) {
            if (stack != null) {
                capture(context, stack, stack.amount, containerId, InventoryId.GROUND, actor, fromSlot = slot)
            }
        }
    }

    // --- Automated transfers (hopper / dropper / dispenser) ----------------

    /**
     * A hopper/dropper/dispenser moves an item between two inventories with no player involved. When
     * **both** sides are tracked block containers we record it as a system movement (no actor), so the
     * ledger follows automation just like manual moves. If either side isn't a tracked block container
     * (e.g. a chest minecart, or the destination's a non-container), we skip it — there's no untracked
     * "container" sink, and these exotic cases would only cause minor drift (revisit if needed).
     */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onInventoryMoveItem(event: InventoryMoveItemEvent) {
        if (!trackAutomation) return
        val from = InventoryId.ofContainer(event.source) ?: return
        val to = InventoryId.ofContainer(event.destination) ?: return
        if (from == to) return
        val stack = event.item
        capture("AUTO", stack, stack.amount, from, to, actor = null)
    }

    /**
     * Encodes a movement, attaches the acting player's session token (looked up in [sessions]), logs
     * it (when enabled), and queues it for central. [actor] is null for system events (explosions);
     * such a movement may not reference [InventoryId.SELF].
     */
    private fun capture(
        context: String,
        stack: ItemStack,
        amount: Int,
        from: InventoryId,
        to: InventoryId,
        actor: Player?,
        fromSlot: Int? = null,
        toSlot: Int? = null,
    ) {
        if (amount <= 0 || stack.type.isAir) return

        val actorToken = actor?.let { sessions.tokenFor(it.uniqueId) }
        if (actorToken == null && (from.kind == InventoryKind.SELF || to.kind == InventoryKind.SELF)) {
            // A `self` movement central can't attribute (no session token yet, e.g. cookie not read).
            plugin.logger.warning("[inv] $context dropped: no session token for ${actor?.name ?: "?"} on a self-movement")
            return
        }

        val transfer = Transfer(
            itemBytes = ItemCodec.encodeIdentity(stack),
            amount = amount,
            from = from,
            to = to,
            fromSlot = fromSlot,
            toSlot = toSlot,
            actorToken = actorToken,
            actorId = actor?.uniqueId,
            maxStackSize = stack.maxStackSize,
            label = ItemCodec.describe(stack),
        )
        if (logEvents) plugin.logger.info("[inv] $context  ${transfer.render()}")
        reporter.enqueue(transfer)
    }

    private companion object {
        /**
         * `EntityRemoveEvent` causes that mean an item ceased to exist. Excludes `PICKUP` (already a
         * transfer), `MERGE` (still exists in the merged stack) and `UNLOAD` (persisted, returns).
         */
        val DESTRUCTION_CAUSES = setOf(
            EntityRemoveEvent.Cause.DESPAWN,
            EntityRemoveEvent.Cause.OUT_OF_WORLD,
            EntityRemoveEvent.Cause.EXPLODE,
            EntityRemoveEvent.Cause.HIT,
            EntityRemoveEvent.Cause.DISCARD,
            EntityRemoveEvent.Cause.PLUGIN,
        )
    }
}
