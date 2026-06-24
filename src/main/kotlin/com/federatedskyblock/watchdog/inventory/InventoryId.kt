package com.federatedskyblock.watchdog.inventory

import org.bukkit.block.Block
import org.bukkit.event.inventory.InventoryType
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
         * The [InventoryId] for a chest [inventory], or null if it isn't a tracked block container.
         * v1 tracks chests only (single and double; a double chest normalises to one holder location).
         */
        fun ofContainer(inventory: Inventory): InventoryId? {
            if (inventory.type != InventoryType.CHEST) return null
            val location = inventory.location ?: return null
            return InventoryId(
                InventoryKind.CONTAINER,
                "${location.world.name}:${location.blockX}:${location.blockY}:${location.blockZ}",
            )
        }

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
