package com.federatedskyblock.watchdog.inventory

import com.federatedskyblock.watchdog.LedgerClient
import com.federatedskyblock.watchdog.MineRequest
import com.federatedskyblock.watchdog.Outcome
import com.federatedskyblock.watchdog.Watchdog
import org.bukkit.GameMode
import org.bukkit.Location
import org.bukkit.World
import org.bukkit.block.Block
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.block.BlockBreakEvent

/**
 * Makes central the **sole** loot authority for mining — the same proxy shape as crafting. When a
 * player breaks a block we cancel the block's natural drops and ask central what its canonical loot
 * table produces (`POST /block/mine`, player-authenticated): central evaluates the vanilla table
 * itself, mints the drops into the island's **ground pool**, and returns them; we spawn those item
 * entities in-world, so the player's pickup (`ground -> self`) is funded by the mint and accepted.
 *
 * So the island never decides loot: it can't fabricate drops (central derives them from its own
 * table), and a block mined with the wrong tool drops nothing (central gates on `correct_tool`). The
 * one thing central trusts us for is the *context* it can't see — the tool's enchantments and the
 * block's state — a bounded fidelity hole, the same class as the craft proxy trusting the grid.
 *
 * **Containers (chest, furnace, …):** central owns this end-to-end now. Because we cancel the vanilla
 * drop (which would otherwise spill the contents), central — which knows from its own ledger that a
 * container with contents is here — moves those contents to the ground pool and returns them as
 * `containerDrops`, which we spawn. This is robust to the island's live block being desynced from
 * central's map (e.g. a chest replaced via `/fill`): the contents are no longer read from the in-world
 * block, so they can't be silently lost.
 *
 * Scope/limits (first pass): only a survival/adventure player break is proxied (creative/spectator and
 * non-player breaks are left to vanilla). Item NBT components copied by the loot table
 * (`copy_components`/`copy_state` — shulker contents, signs, …) aren't reproduced; only id + count.
 * If central is unreachable the block simply drops nothing (best-effort, like the craft proxy).
 */
class MineTracker(
    private val plugin: Watchdog,
    private val client: LedgerClient,
    private val sessions: SessionRegistry,
) : Listener {

    private val logEvents: Boolean get() = plugin.config.getBoolean("inventory.log-events", true)
    private val trackMining: Boolean get() = plugin.config.getBoolean("inventory.track-mining", true)

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onBlockBreak(event: BlockBreakEvent) {
        if (!trackMining) return
        val player = event.player
        if (player.gameMode == GameMode.CREATIVE || player.gameMode == GameMode.SPECTATOR) return
        // No verified session ⇒ can't attribute/verify; leave vanilla drops alone (old behaviour).
        val token = sessions.tokenFor(player.uniqueId) ?: return

        val block = event.block
        val isContainer = InventoryId.isTrackedContainer(block)
        val held = player.inventory.itemInMainHand
        // Vanilla's "correct tool for drops" gate lives on the block, not the loot table — reuse it.
        val correctTool = block.getDrops(held, player).isNotEmpty()
        // The tool only matters for non-container loot (silk/fortune/tool-gate); containers break
        // regardless of tool, so don't subject them to the tracked-tool check (avoids a restore mess).
        val tool = if (isContainer) null else held.takeIf { !it.type.isAir }
        // Snapshot for a possible restore (a rejected mine). Container contents are no longer read here —
        // central moves them to the ground pool and returns them as containerDrops (see resolve).
        val savedData = block.blockData

        // Central is the block + loot authority: cancel the natural drops and proxy EVERY break (so the
        // break persists in central's map and is checked for legitimacy), even ones that drop nothing.
        event.isDropItems = false
        val world = block.world
        val loc = block.location.toCenterLocation()

        val request = MineRequest(
            world = world.name,
            x = block.x,
            y = block.y,
            z = block.z,
            toolBytes = tool?.let { ItemCodec.encodeIdentity(it) },
            blockStates = blockStates(block),
            correctTool = correctTool,
        )
        if (logEvents) plugin.logger.info("[mine] ${block.type.key} at ${block.x},${block.y},${block.z} by ${player.name}")

        plugin.server.scheduler.runTaskAsynchronously(plugin, Runnable {
            val outcome = client.mine(request, token)
            plugin.server.scheduler.runTask(plugin, Runnable { resolve(player, world, loc, block, savedData, outcome) })
        })
    }

    /** Applies central's verdict: restore the block (a rejected mine of a legit block with an untracked
     *  tool), spawn the minted drops, or — if central was unreachable — leave the block broken/empty. */
    private fun resolve(
        player: org.bukkit.entity.Player,
        world: World,
        loc: Location,
        block: Block,
        savedData: org.bukkit.block.data.BlockData,
        outcome: Outcome<com.federatedskyblock.watchdog.MineResponse>,
    ) {
        when (outcome) {
            is Outcome.Err ->
                plugin.logger.warning("[mine] central unreachable; ${block.type.key} dropped nothing (${outcome.message})")
            is Outcome.Ok -> {
                if (outcome.value.restoreBlock) {
                    block.blockData = savedData
                    val reason = outcome.value.reason ?: "your tool isn't in your tracked inventory"
                    player.sendMessage(
                        net.kyori.adventure.text.Component.text("⚠ Mine rolled back — ", net.kyori.adventure.text.format.NamedTextColor.RED)
                            .append(net.kyori.adventure.text.Component.text(reason, net.kyori.adventure.text.format.NamedTextColor.GRAY)),
                    )
                    if (logEvents) plugin.logger.info("[mine] restored ${block.type.key} for ${player.name}: $reason")
                    return
                }
                for (drop in outcome.value.drops) {
                    val stack = ItemCodec.render(null, drop.id, drop.count) ?: continue
                    world.dropItemNaturally(loc, stack)
                }
                // A mined container's contents, which central moved to the ground pool for us to spawn.
                // Rendered from full bytes (enchants/name/components), id as the fallback.
                for (drop in outcome.value.containerDrops) {
                    val stack = ItemCodec.render(drop.itemBytes, drop.itemId, drop.count) ?: continue
                    world.dropItemNaturally(loc, stack)
                }
                val spawned = outcome.value.drops.size + outcome.value.containerDrops.size
                if (logEvents && spawned > 0) {
                    plugin.logger.info("[mine] spawned $spawned drop stack(s) at $loc")
                }
            }
        }
    }

    /** Parses a block's state properties out of its data string (`minecraft:wheat[age=7,...]`). */
    private fun blockStates(block: Block): Map<String, String> {
        val data = block.blockData.asString
        val open = data.indexOf('[')
        if (open < 0 || !data.endsWith("]")) return emptyMap()
        return data.substring(open + 1, data.length - 1)
            .split(',')
            .mapNotNull { part ->
                val eq = part.indexOf('=')
                if (eq < 0) null else part.substring(0, eq).trim() to part.substring(eq + 1).trim()
            }
            .toMap()
    }
}
