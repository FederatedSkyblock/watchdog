package com.federatedskyblock.watchdog.inventory

import com.federatedskyblock.watchdog.Watchdog
import org.bukkit.Material
import org.bukkit.block.data.Ageable
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.block.BlockGrowEvent
import org.bukkit.event.block.LeavesDecayEvent
import org.bukkit.event.world.StructureGrowEvent

/**
 * Makes central the authority over **player-less** world changes — a crop ripening, leaves decaying,
 * and (as more families are added centrally) generators, fluids, sapling→tree. These have no player
 * actor, so they're reported under the island token via [EnvironmentReporter] (`POST /block/environment`)
 * rather than a session-authenticated proxy. Central validates each against vanilla rules using its own
 * map, records the accepted ones (so they persist and a later mine reads central's own state — closing
 * the crop-age trust hole), and mints any drops into the ground pool.
 *
 * Three transition families are handled today; each uses the world-interaction model that fits it:
 *
 *   * **Growth** ([onBlockGrow]) — *observe*: we let vanilla apply the growth and report it; if central
 *     rejects (a forged claim), the reporter reverts the block. We only intercept an **in-place crop
 *     age advance** (an [Ageable] block growing to a higher age of the *same* type); everything else
 *     `BlockGrowEvent` covers (melon/pumpkin fruit forming at another block, …) is left fully vanilla,
 *     since central doesn't model those yet — so this never regresses an unsupported case.
 *   * **Decay** ([onLeavesDecay]) — *cancel*: vanilla leaf decay drops its own **untracked** items
 *     (which the ledger would destroy on pickup), so we cancel the event to suppress that, and on
 *     central's accept remove the leaves ourselves and spawn central's **minted** (tracked) drops.
 *   * **Tree growth** ([onStructureGrow]) — *observe*: a sapling/mushroom/fungus growing into a tree is
 *     **multi-block**; we report every produced block so central can record them (making the grown
 *     logs/leaves minable — without this they aren't on central's map and yield no loot). No revert on
 *     reject (a forged tree just isn't recorded, so it's unminable — no value gained, like any untracked
 *     block); reverting a whole tree isn't worth it. Trees drop nothing as they grow.
 *
 * Toggle with `environment.track` (default on). Disabling restores fully-vanilla growth/decay (grown
 * crops/decayed-leaf drops then aren't tracked — minable crops keep the documented age trust).
 */
class EnvironmentTracker(
    private val plugin: Watchdog,
    private val reporter: EnvironmentReporter,
) : Listener {

    private val enabled: Boolean get() = plugin.config.getBoolean("environment.track", true)
    private val logEvents: Boolean get() = plugin.config.getBoolean("inventory.log-events", true)

    /**
     * A crop ripening in place. We observe (don't cancel) so growth stays at vanilla speed, and report
     * it; central reverts on reject. Only same-type age advances are our business — see the class doc.
     */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onBlockGrow(event: BlockGrowEvent) {
        if (!enabled) return
        val block = event.block
        val before = block.blockData
        val after = event.newState.blockData
        // In-place crop age advance only: same block type, both Ageable, age strictly increasing.
        if (before.material != after.material) return
        if (before !is Ageable || after !is Ageable) return
        if (after.age <= before.age) return

        val world = block.world.name
        val x = block.x; val y = block.y; val z = block.z
        val newData = after.getAsString(true)
        if (logEvents) plugin.logger.info("[env] grow ${block.type.key} age ${before.age}->${after.age} at $x,$y,$z")

        reporter.enqueue(
            PendingTransition(
                cause = "grow",
                world = world,
                x = x,
                y = y,
                z = z,
                toBlockData = newData,
                // Accepted: vanilla already applied the growth; nothing more to do (no drops).
                onAccept = {},
                // Rejected (forged growth): put the block back the way it was before vanilla grew it.
                onReject = { block.blockData = before },
            ),
        )
    }

    /**
     * Non-persistent leaves decaying. We cancel to suppress vanilla's untracked drops, then on central's
     * accept remove the leaves and spawn the minted, tracked drops it returned.
     */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onLeavesDecay(event: LeavesDecayEvent) {
        if (!enabled) return
        val block = event.block
        // Suppress vanilla removal + its untracked drops; central decides and we apply on accept.
        event.isCancelled = true

        val world = block.world
        val loc = block.location.toCenterLocation()
        val x = block.x; val y = block.y; val z = block.z
        if (logEvents) plugin.logger.info("[env] decay ${block.type.key} at $x,$y,$z")

        reporter.enqueue(
            PendingTransition(
                cause = "decay",
                world = world.name,
                x = x,
                y = y,
                z = z,
                toBlockData = null, // leaves become air
                onAccept = { drops ->
                    block.type = Material.AIR
                    for (drop in drops) {
                        val stack = ItemCodec.render(null, drop.id, drop.count) ?: continue
                        world.dropItemNaturally(loc, stack)
                    }
                },
                // Rejected (or unreachable): we cancelled the event, so the leaves simply remain.
                onReject = {},
            ),
        )
    }

    /**
     * A sapling/mushroom/fungus growing into a tree. Multi-block, so we report every produced block and
     * let central record them (so the grown logs/leaves become minable). We observe — vanilla applies
     * the tree — and don't revert on reject (a tree central won't record is simply unminable, no value).
     */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onStructureGrow(event: StructureGrowEvent) {
        if (!enabled) return
        val origin = event.location
        val blocks = event.blocks.map { state ->
            EnvironmentReporter.ProducedBlockWire(state.x, state.y, state.z, state.blockData.getAsString(true))
        }
        if (blocks.isEmpty()) return
        if (logEvents) plugin.logger.info("[env] tree grow at ${origin.blockX},${origin.blockY},${origin.blockZ} (${blocks.size} blocks)")

        reporter.enqueue(
            PendingTransition(
                cause = "tree",
                world = origin.world.name,
                x = origin.blockX,
                y = origin.blockY,
                z = origin.blockZ,
                toBlockData = null,
                blocks = blocks,
                // Accepted: vanilla already grew the tree and central recorded it — nothing more to do.
                onAccept = {},
                // Rejected: leave the (now unrecorded, unminable) tree as vanilla grew it.
                onReject = {},
            ),
        )
    }
}

/**
 * One observed environmental transition awaiting central's verdict. Carries the wire fields central
 * needs plus the main-thread [onAccept] / [onReject] callbacks the [EnvironmentReporter] runs once
 * central replies, so each transition family decides how to apply its own outcome in-world.
 */
class PendingTransition(
    val cause: String,
    val world: String,
    val x: Int,
    val y: Int,
    val z: Int,
    private val toBlockData: String?,
    val onAccept: (List<EnvironmentReporter.Drop>) -> Unit,
    val onReject: () -> Unit,
    /** Multi-block result (a tree's produced blocks); empty for single-block transitions. */
    private val blocks: List<EnvironmentReporter.ProducedBlockWire> = emptyList(),
) {
    fun toWire(): EnvironmentReporter.TransitionWire =
        EnvironmentReporter.TransitionWire(cause, world, x, y, z, toBlockData, blocks)

    fun render(): String =
        if (blocks.isEmpty()) "$cause @ $x,$y,$z -> ${toBlockData ?: "air"}"
        else "$cause @ $x,$y,$z -> ${blocks.size} block(s)"
}
