package com.federatedskyblock.watchdog.inventory

import org.bukkit.block.Block
import org.bukkit.block.Chest
import org.bukkit.block.Container
import org.bukkit.block.DoubleChest
import org.bukkit.block.ShulkerBox
import org.bukkit.inventory.Inventory

/**
 * The kinds of inventory central tracks. The `wire` value is what central reads as the `kind`
 * discriminator. Adding a new kind (barrel, furnace, ender chest, minecart, …) is a new entry here
 * plus a [InventoryId] factory and an event handler in [InventoryTracker] — the central pipeline is
 * agnostic to which kinds exist.
 */
enum class InventoryKind(val wire: String) {
    /**
     * The acting player's own inventory, referenced *relative* to whoever performed the movement.
     * The watchdog never names the player here — central resolves `self` to the player carried by the
     * transfer's session token, so the (untrusted) server can't claim a movement was someone else's.
     */
    SELF("self"),
    CONTAINER("container"),

    /** The world floor. Ephemeral and not stored: it's only ever the other side of a pickup/drop. */
    GROUND("ground"),
}

/**
 * Identity of a tracked inventory: a [kind] plus a [locator]. The locator is `world:x:y:z` for a
 * block [InventoryKind.CONTAINER] and empty for [InventoryKind.SELF]/[InventoryKind.GROUND]. Block
 * containers can't move in vanilla, so their coordinates are a stable lifetime identity.
 */
data class InventoryId(val kind: InventoryKind, val locator: String) {

    /** Compact human-readable form for logs, e.g. `container(bskyblock_world:0:125:1)` or `self`. */
    override fun toString(): String =
        if (locator.isEmpty()) kind.wire else "${kind.wire}($locator)"

    companion object {
        /** The acting player's own inventory (main inventory + hotbar; cursor treated as part of it). */
        val SELF = InventoryId(InventoryKind.SELF, "")

        /** The world floor — the source of pickups and the sink of drops. */
        val GROUND = InventoryId(InventoryKind.GROUND, "")

        /** A block container at [block]'s coordinates. */
        fun of(block: Block) =
            InventoryId(InventoryKind.CONTAINER, "${block.world.name}:${block.x}:${block.y}:${block.z}")

        /**
         * The [InventoryId] for a **block-backed container** [inventory] (chest, barrel, furnace,
         * hopper, dropper, dispenser, brewing stand, …), or null if it isn't one we track.
         *
         * Keyed by the holder block's coordinates — block containers can't move, so that's a stable
         * lifetime identity. Returns null for inventories without stable block coords: player /
         * crafting / anvil / merchant GUIs (no [Container] holder), and **entity** inventories like a
         * chest minecart (which moves). [ShulkerBox] blocks are excluded on purpose — a shulker keeps
         * the "one opaque item" model (its contents live in the item's NBT), so its placed-block form
         * is not tracked as a separate container.
         */
        fun ofContainer(inventory: Inventory): InventoryId? {
            val location = inventory.location ?: return null
            if (!isTrackedBlockContainer(inventory)) return null
            return InventoryId(
                InventoryKind.CONTAINER,
                "${location.world.name}:${location.blockX}:${location.blockY}:${location.blockZ}",
            )
        }

        /** Whether [inventory] is a block container we track (any [Container]/[DoubleChest] except a
         *  [ShulkerBox], which stays an opaque item). */
        fun isTrackedBlockContainer(inventory: Inventory): Boolean =
            when (inventory.holder) {
                is ShulkerBox -> false
                is Container -> true
                is DoubleChest -> true
                else -> false
            }

        /** Whether a block's state is a container we track (the break/explosion path). */
        fun isTrackedContainer(block: Block): Boolean =
            block.state.let { it !is ShulkerBox && it is Container }

        /** The block-local contents inventory of a tracked container [Chest]s expose just this half
         *  (`blockInventory`) to match how the world is keyed; other containers use their inventory. */
        fun contentsOf(container: Container): Inventory =
            (container as? Chest)?.blockInventory ?: container.inventory

        /**
         * Parses a container locator (`world:x:y:z`, as produced by [of]) into its parts, or null if
         * malformed. Tolerates ':' in the world name by taking the last three segments as coordinates.
         */
        fun parseContainer(locator: String): BlockLocator? {
            val segs = locator.split(":")
            if (segs.size < 4) return null
            val z = segs[segs.size - 1].toIntOrNull() ?: return null
            val y = segs[segs.size - 2].toIntOrNull() ?: return null
            val x = segs[segs.size - 3].toIntOrNull() ?: return null
            val world = segs.subList(0, segs.size - 3).joinToString(":")
            return BlockLocator(world, x, y, z)
        }
    }
}

/** A parsed `world:x:y:z` container locator. */
data class BlockLocator(val world: String, val x: Int, val y: Int, val z: Int)
