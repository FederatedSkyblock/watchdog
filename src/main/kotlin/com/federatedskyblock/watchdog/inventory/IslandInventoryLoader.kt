package com.federatedskyblock.watchdog.inventory

import com.federatedskyblock.watchdog.ContainersResponse
import com.federatedskyblock.watchdog.LedgerClient
import com.federatedskyblock.watchdog.Outcome
import com.federatedskyblock.watchdog.Watchdog
import org.bukkit.World
import org.bukkit.block.Container

/**
 * Renders the island's containers from central's ledger on boot. The island server keeps no
 * authoritative inventory state — central is the source of truth and just *sends* the contents; the
 * watchdog applies them (clear + fill each container: chest, barrel, furnace, …). Central seeds its
 * own ledger from its stored world, so the watchdog never has to report initial contents.
 *
 * Runs a short while after enable so BentoBox has loaded the island world and its spawn chunks (which
 * hold the containers) are present.
 */
class IslandInventoryLoader(
    private val plugin: Watchdog,
    private val client: LedgerClient,
) {

    private val worldName: String
        get() = plugin.config.getString("island.world-name")?.trim()?.takeIf { it.isNotEmpty() }
            ?: "bskyblock_world"

    /** Schedules the render a couple of seconds after enable, once worlds are up. */
    fun scheduleOnBoot() {
        plugin.server.scheduler.runTaskLater(plugin, Runnable { run() }, 40L)
    }

    private fun run() {
        val world = plugin.server.getWorld(worldName)
        if (world == null) {
            plugin.logger.warning("[inv] island world '$worldName' not loaded; skipping chest render")
            return
        }
        plugin.server.scheduler.runTaskAsynchronously(plugin, Runnable {
            val containers = client.fetchContainers()
            plugin.server.scheduler.runTask(plugin, Runnable { render(world, containers) })
        })
    }

    /** Overwrites each tracked chest in [world] to match central's ledger (main thread). */
    private fun render(world: World, containers: Outcome<ContainersResponse>) {
        when (containers) {
            is Outcome.Err -> plugin.logger.warning("[inv] couldn't fetch containers to render: ${containers.message}")
            is Outcome.Ok -> {
                var rendered = 0
                for (c in containers.value.containers) {
                    val loc = InventoryId.parseContainer(c.locator) ?: continue
                    if (loc.world != world.name) continue
                    world.getChunkAt(loc.x shr 4, loc.z shr 4) // ensure loaded
                    // getState(false) = the LIVE block state (not a snapshot), so inventory edits hit
                    // the real container immediately. Do NOT call update(): on a snapshot it would
                    // write the captured (default) inventory back, reverting our changes.
                    val container = world.getBlockAt(loc.x, loc.y, loc.z).getState(false) as? Container
                    if (container == null) {
                        plugin.logger.warning("[inv] ledger container ${c.locator} is not a container in-world; skipped")
                        continue
                    }
                    val inv = InventoryId.contentsOf(container)
                    inv.clear()
                    for (item in c.items) {
                        val stack = ItemCodec.render(item.itemBytes, item.itemId, item.quantity) ?: continue
                        if (item.slot in 0 until inv.size) inv.setItem(item.slot, stack) else inv.addItem(stack)
                    }
                    rendered++
                }
                if (plugin.config.getBoolean("inventory.log-events", true)) {
                    plugin.logger.info("[inv] rendered $rendered container(s) from central's ledger")
                }
            }
        }
    }
}
